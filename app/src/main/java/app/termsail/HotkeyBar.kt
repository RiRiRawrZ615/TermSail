package app.termsail

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.inputmethod.InputMethodManager
import com.termux.terminal.SshTermHost
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView

/** Shared Ctrl-armed state between the hotkey bar and the view's codepoint hook. */
object TermCtrl {
    @Volatile
    var armed = false
        private set
    private val listeners = ArrayList<(Boolean) -> Unit>()

    fun addListener(l: (Boolean) -> Unit) = synchronized(listeners) { listeners.add(l) }

    fun set(on: Boolean) {
        armed = on
        synchronized(listeners) { listeners.toList() }.forEach { it(on) }
    }

    /** Control character for a letter, or -1 when the code point has no Ctrl form. */
    fun controlChar(codePoint: Int): Int = when (codePoint) {
        in 0x61..0x7A -> codePoint - 0x60 // a-z
        in 0x41..0x5A -> codePoint - 0x40 // A-Z
        else -> -1
    }
}

/** Applies TermSail palettes, font size and typeface onto a live Termux terminal view. */
object TermPalette {

    fun typefaceFor(font: String, ctx: android.content.Context): Typeface {
        val fid = ctx.resources.getIdentifier("source_code_pro", "font", ctx.packageName)
        return if (font == "source" && fid != 0) ctx.resources.getFont(fid) else Typeface.MONOSPACE
    }

    fun apply(view: TerminalView) {
        // Font style FIRST: Termux's TerminalView only creates its renderer inside
        // setTextSize/setTypeface, and updateSize() (first layout) dereferences it.
        // Skipping this before the emulator exists crashes with an NPE on mFontWidth.
        // setTextSize takes PIXELS, prefs store sp: convert or the font renders at
        // microscopic size on high-density screens.
        // Single font writer: when auto-fit is on, the fit result stored on the view
        // (tag written by SessionFragment.autoFitColumns on width changes) wins over
        // the preference baseline. Every style pass writes that one deterministic
        // size, so passes and resizes converge instead of ping-ponging (0.10.7 ANR).
        val dm = view.resources.displayMetrics
        val baselinePx = (Prefs.fontSize.coerceIn(6, 40) * dm.density *
                view.resources.configuration.fontScale).toInt().coerceAtLeast(8)
        val fit = if (Prefs.autofitCols > 0) {
            view.getTag(R.id.termsail_fit_px) as? Int ?: 0
        } else {
            if (view.getTag(R.id.termsail_fit_px) != null) view.setTag(R.id.termsail_fit_px, 0)
            0
        }
        view.setTextSize(if (fit > 0) fit else baselinePx)
        view.setTypeface(typefaceFor(Prefs.font, view.context))
        val em = view.mEmulator ?: return
        val scheme = ColorSchemes.forName(Prefs.palette)
        view.setBackgroundColor(scheme.defaultBg)
        val colors = em.mColors.mCurrentColors
        for (i in 0 until 16) colors[i] = scheme.palette[i]
        colors[TextStyle.COLOR_INDEX_FOREGROUND] = scheme.defaultFg
        colors[TextStyle.COLOR_INDEX_BACKGROUND] = scheme.defaultBg
        colors[TextStyle.COLOR_INDEX_CURSOR] = scheme.defaultFg
        // TermSail: also overwrite the static theme defaults, so any TerminalColors.reset()
        // (emulator reset, OSC 104/110-112 from the shell) restores the TermSail palette
        // instead of the vendored xterm-theme defaults.
        val theme = TerminalColors.COLOR_SCHEME.mDefaultColors
        System.arraycopy(scheme.palette, 0, theme, 0, 256)
        theme[TextStyle.COLOR_INDEX_FOREGROUND] = scheme.defaultFg
        theme[TextStyle.COLOR_INDEX_BACKGROUND] = scheme.defaultBg
        theme[TextStyle.COLOR_INDEX_CURSOR] = scheme.defaultFg
        android.util.Log.i("TermSailDiag", "palette applied fg=" + Integer.toHexString(scheme.defaultFg)
            + " pal256=" + Integer.toHexString(colors[TextStyle.COLOR_INDEX_FOREGROUND]))
        view.onScreenUpdated()
    }
}

/**
 * Hotkey bar wired to the Termux-derived host: every token writes real bytes through
 * SshTermHost (the same path the on-screen keyboard uses), so behaviour matches what
 * the remote shell expects from a real terminal.
 */
class HotkeyBar {
    companion object {
        fun wire(strip: android.widget.LinearLayout, view: TerminalView, host: SshTermHost, tokens: String) {
            strip.removeAllViews()
            val density = strip.context.resources.displayMetrics.density
            for (token in tokens.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                val chip = android.widget.TextView(strip.context)
                chip.text = label(token)
                chip.textSize = 12f
                chip.setTextColor(0xFFE7EAF3.toInt())
                chip.setBackgroundResource(R.drawable.bg_chip)
                chip.setPadding(
                    (12 * density).toInt(), (7 * density).toInt(),
                    (12 * density).toInt(), (7 * density).toInt()
                )
                chip.gravity = android.view.Gravity.CENTER
                chip.isClickable = true
                chip.isFocusable = false
                chip.setOnClickListener { fire(view, host, token) }
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins((3 * density).toInt(), 0, (3 * density).toInt(), 0)
                strip.addView(chip, lp)
                if (token == "ctrl") {
                    TermCtrl.addListener { on -> chip.isSelected = on }
                    chip.isSelected = TermCtrl.armed
                }
            }
        }

        private fun label(token: String): String = when (token) {
            "ctrl" -> "Ctrl"; "esc" -> "Esc"; "tab" -> "Tab"
            "copy" -> "Copy"; "paste" -> "Paste"
            "ctrlc" -> "^C"; "ctrld" -> "^D"
            "tilde" -> "~"; "pipe" -> "|"
            "left" -> "←"; "right" -> "→"; "up" -> "↑"; "down" -> "↓"
            "kbd" -> "Abc"
            else -> token
        }

        private fun fire(view: TerminalView, host: SshTermHost, token: String) {
            val ctx: Context = view.context
            when (token) {
                "esc" -> host.writeCodePoint(false, 0x1B)
                "tab" -> host.writeCodePoint(false, 0x09)
                "ctrl" -> TermCtrl.set(!TermCtrl.armed)
                "ctrlc" -> host.writeCodePoint(false, 0x03)
                "ctrld" -> host.writeCodePoint(false, 0x04)
                "tilde" -> host.writeCodePoint(false, '~'.code)
                "pipe" -> host.writeCodePoint(false, '|'.code)
                "left", "right", "up", "down" -> { /* arrows fall through to the sequence writer below */ }
                "copy" -> copyVisible(view, host)
                "paste" -> {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    if (!text.isNullOrEmpty()) writeString(host, text)
                }
                "kbd" -> {
                    view.requestFocus()
                    val imm = ctx.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            if (token == "left" || token == "right" || token == "up" || token == "down") {
                val code = when (token) { "left" -> 'D'; "right" -> 'C'; "up" -> 'A'; else -> 'B' }
                host.writeCodePoint(false, 0x1B)
                host.writeCodePoint(false, '['.code)
                host.writeCodePoint(false, code.code)
            }
        }

        private fun writeString(host: SshTermHost, s: String) {
            for (ch in s) host.writeCodePoint(false, ch.code)
        }

        /** Copy the visible rectangle from the emulator buffer to the clipboard. */
        private fun copyVisible(view: TerminalView, host: SshTermHost) {
            val em: TerminalEmulator = host.mEmulator ?: return
            val buf = em.getScreen() ?: return
            val text = runCatching {
                buf.getSelectedText(0, 0, em.mColumns, em.getRows())
            }.getOrNull().orEmpty()
            if (text.isBlank()) return
            val cm = view.context.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("TermSail", text))
        }
    }
}