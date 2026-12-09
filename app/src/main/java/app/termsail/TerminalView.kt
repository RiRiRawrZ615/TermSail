package app.termsail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class TerminalView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bgPaint = Paint()
    private var scheme = ColorSchemes.forName(Prefs.palette)

    private var cellW = 8f
    private var cellH = 16f
    private var ascentF = 12f

    private var ctrlArmed = false
    private var scrollOffset = 0

    /** Mirrors real IME visibility (kept in sync by the insets listener below).
     *  The old code set this optimistically and never cleared it, so once the keyboard
     *  was dismissed by gesture/back the view believed it was still up and taps
     *  stopped re-showing it. */
    private var keyboardShown = false

    private var styleKey = ""

    private var blinkOn = true
    private val blinkHandler = Handler(Looper.getMainLooper())
    private val blinkRunnable = object : Runnable {
        override fun run() {
            blinkOn = !blinkOn
            if (hasFocus()) invalidate()
            blinkHandler.postDelayed(this, 530)
        }
    }

    var session: SshSession? = null
        private set
    var onCtrlToggled: ((Boolean) -> Unit)? = null

    private var downX = 0f
    private var downY = 0f
    private var startOffset = 0
    private var dragging = false

    init {
        setFocusable(true)
        setFocusableInTouchMode(true)
        isClickable = true
        keepScreenOn = true
        refreshStyle()
        styleKey = currentStyleKey()
        if (Build.VERSION.SDK_INT >= 30) {
            // Accurate keyboardShown tracking: the platform reports IME insets, so the
            // flag follows the real keyboard state instead of going stale.
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                keyboardShown = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom > 0
                insets
            }
        }
    }

    private val buffer get() = session?.buffer

    private fun currentStyleKey() =
        Prefs.palette + "|" + Prefs.font + "|" + Prefs.fontSize

    /** Re-applies font/palette settings if they changed since the last draw. */
    fun refreshStyleIfStale() {
        val k = currentStyleKey()
        if (k != styleKey) {
            styleKey = k
            refreshStyle()
        }
    }

    fun refreshStyle() {
        scheme = ColorSchemes.forName(Prefs.palette)
        val sizeSp = Prefs.fontSize.coerceIn(6, 40)
        // scaledDensity is deprecated; density x fontScale is the same value.
        paint.textSize = sizeSp * resources.displayMetrics.density * resources.configuration.fontScale
        val fid = resources.getIdentifier("source_code_pro", "font", context.packageName)
        paint.typeface = if (Prefs.font == "source" && fid != 0) resources.getFont(fid)
        else Typeface.MONOSPACE
        val fm = paint.fontMetricsInt
        cellH = (fm.bottom - fm.top + fm.leading).toFloat().coerceAtLeast(10f)
        val m = paint.measureText("M")
        cellW = if (m > 0.5f) m else 8f
        ascentF = (-fm.ascent).toFloat()
        if (width > 0 && height > 0) reflow()
        postInvalidateOnAnimation()
    }

    private var loggedNullBuffer = false

    fun bindSession(s: SshSession) {
        session = s
        s.attachView(this)
        Log.i("TermSailUI", "bindSession id=${s.id} lines=${s.buffer.totalLines} size=${width}x$height")
        if (width > 0 && height > 0) reflow()
        requestFocus()
    }

    private fun reflow() {
        val b = buffer ?: return
        val c = (width / cellW).toInt().coerceAtLeast(10)
        val r = (height / cellH).toInt().coerceAtLeast(3)
        b.resize(c, r)
        session?.onTerminalSize(b.cols, b.rows)
    }

    /**
     * Reflow is debounced: layout passes during IME show/hide and fragment transitions
     * report transient sizes, and resizing the buffer on those made the screen content
     * jump around ("text shoved up with the keyboard"). One stable size per settle wins.
     */
    private val reflowRunnable = Runnable { if (width > 0 && height > 0) reflow() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        removeCallbacks(reflowRunnable)
        if (w > 0 && h > 0) postDelayed(reflowRunnable, 120)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        blinkHandler.postDelayed(blinkRunnable, 530)
        // Kick the insets pipeline so keyboardShown starts truthful.
        if (Build.VERSION.SDK_INT >= 30) ViewCompat.requestApplyInsets(this)
        // The view must be a passive renderer that survives re-attachment: if the system
        // re-creates it (rotation, fragment re-add), re-sync size and repaint from the
        // session buffer instead of showing a stale or empty screen.
        if (session != null) {
            post {
                if (width > 0 && height > 0) reflow()
                invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        blinkHandler.removeCallbacks(blinkRunnable)
        removeCallbacks(reflowRunnable)
        super.onDetachedFromWindow()
    }

    fun onOutputAvailable() {
        refreshStyleIfStale()
        if (scrollOffset != 0 && !dragging) scrollOffset = 0
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ draw

    private fun defaultFg(b: TerminalBuffer): Int =
        b.fgOverride ?: (if (b.screenReverse) scheme.defaultBg else scheme.defaultFg)

    private fun defaultBg(b: TerminalBuffer): Int =
        b.bgOverride ?: (if (b.screenReverse) scheme.defaultFg else scheme.defaultBg)

    private fun colorOf(raw: Int, bold: Boolean, isFg: Boolean, b: TerminalBuffer,
                        defFg: Int, defBg: Int): Int {
        if (raw == TerminalBuffer.FG_DEFAULT) return if (isFg) defFg else defBg
        if (raw == TerminalBuffer.BG_DEFAULT) return if (isFg) defBg else defFg
        if (raw and TerminalBuffer.RGB_FLAG != 0) return raw or 0xFF000000.toInt()
        var idx = raw and 0xFF
        if (idx < 8 && bold) idx += 8
        val ov = if (idx < 256) b.paletteOverride[idx] else -1
        return if (ov >= 0) ov else scheme.palette[idx]
    }

    override fun onDraw(canvas: Canvas) {
        val b = buffer
        if (b == null) {
            if (!loggedNullBuffer) {
                loggedNullBuffer = true
                Log.w("TermSailUI", "onDraw with NULL buffer, view=${hashCode()}")
            }
            canvas.drawColor(if (isInEditMode) 0xFF12141C.toInt() else ColorSchemes.forName(Prefs.palette).defaultBg)
            return
        }
        synchronized(b) {
            val defFg = defaultFg(b)
            val defBg = defaultBg(b)
            canvas.drawColor(defBg)
            val start = (b.totalLines - b.rows - scrollOffset).coerceAtLeast(0)
            val cursorVirtual = b.backSize + b.cursorRow
            for (rowIdx in 0 until b.rows) {
                val v = start + rowIdx
                val line = b.lineAt(v) ?: break
                drawLine(b, canvas, line, rowIdx, defFg, defBg)
                if (scrollOffset == 0 && v == cursorVirtual && b.cursorVisible && !(hasFocus() && !blinkOn)) {
                    drawCursor(b, canvas, line, rowIdx, defFg, defBg)
                }
            }
        }
    }

    private fun drawLine(
        b: TerminalBuffer, canvas: Canvas, line: TerminalBuffer.LineData,
        rowIdx: Int, defFg: Int, defBg: Int
    ) {
        val n = line.cols
        val yTop = rowIdx * cellH
        var i = 0
        while (i < n) {
            val fg0 = line.fg[i]
            val bg0 = line.bg[i]
            val at0 = line.attr[i]
            var j = i + 1
            while (j < n && line.fg[j] == fg0 && line.bg[j] == bg0 && line.attr[j] == at0) j++

            val bold = at0 and TerminalBuffer.A_BOLD != 0
            val inverse = at0 and TerminalBuffer.A_INVERSE != 0
            val hidden = at0 and TerminalBuffer.A_HIDDEN != 0
            val faint = at0 and TerminalBuffer.A_FAINT != 0

            var fg = colorOf(fg0, bold, true, b, defFg, defBg)
            var bg = colorOf(bg0, false, false, b, defFg, defBg)
            if (inverse) { val t = fg; fg = bg; bg = t }
            if (hidden) fg = bg

            if (bg != defBg) {
                bgPaint.color = bg
                canvas.drawRect(i * cellW, yTop, j * cellW, yTop + cellH, bgPaint)
            }

            if (at0 and TerminalBuffer.A_UNDERLINE == 0 || hasVisibleGlyph(line, i, j)) {
                val sb = StringBuilder(j - i)
                var visible = false
                for (k in i until j) {
                    val c = line.codes[k]
                    sb.appendCodePoint(if (c == 0) TerminalBuffer.SPACE else c)
                    if (c != TerminalBuffer.SPACE && c != 0) visible = true
                }
                if (visible) {
                    paint.color = fg
                    paint.alpha = if (faint) 150 else 255
                    paint.isFakeBoldText = bold
                    paint.textSkewX = if (at0 and TerminalBuffer.A_ITALIC != 0) -0.25f else 0f
                    paint.isUnderlineText = at0 and TerminalBuffer.A_UNDERLINE != 0
                    canvas.drawText(sb.toString(), i * cellW, yTop + ascentF, paint)
                }
            }
            i = j
        }
    }

    private fun hasVisibleGlyph(line: TerminalBuffer.LineData, from: Int, to: Int): Boolean {
        for (k in from until to) {
            val c = line.codes[k]
            if (c != TerminalBuffer.SPACE && c != 0) return true
        }
        return false
    }

    private fun drawCursor(
        b: TerminalBuffer, canvas: Canvas, line: TerminalBuffer.LineData,
        rowIdx: Int, defFg: Int, defBg: Int
    ) {
        val col = b.cursorCol.coerceAtMost(line.cols - 1)
        val x = col * cellW
        val yTop = rowIdx * cellH
        val at = line.attr[col]
        val bold = at and TerminalBuffer.A_BOLD != 0
        var fg = colorOf(line.fg[col], bold, true, b, defFg, defBg)
        var bg = colorOf(line.bg[col], false, false, b, defFg, defBg)
        if (at and TerminalBuffer.A_INVERSE != 0) { val t = fg; fg = bg; bg = t }

        if (hasFocus()) {
            bgPaint.color = fg
            canvas.drawRect(x, yTop, x + cellW, yTop + cellH, bgPaint)
            val c = line.codes[col]
            if (c != TerminalBuffer.SPACE && c != 0) {
                paint.color = bg
                paint.alpha = 255
                paint.isFakeBoldText = bold
                paint.isUnderlineText = false
                canvas.drawText(String(Character.toChars(c)), x, yTop + ascentF, paint)
            }
        } else {
            bgPaint.color = fg
            bgPaint.style = Paint.Style.STROKE
            bgPaint.strokeWidth = 2f
            canvas.drawRect(x + 1f, yTop + 1f, x + cellW - 1f, yTop + cellH - 1f, bgPaint)
            bgPaint.style = Paint.Style.FILL
        }
    }

    // ------------------------------------------------------------------ input

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newline: Int): Boolean {
                sendTypedText(text)
                return true
            }
            override fun sendKeyEvent(e: KeyEvent): Boolean {
                if (e.action == KeyEvent.ACTION_DOWN) handleKeyCode(e.keyCode, e)
                return true
            }
            override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                // Send one backspace per character; the old code emitted a single DEL
                // no matter how many chars the IME asked to remove.
                repeat(before.coerceIn(0, 64)) { session?.write(byteArrayOf(0x7F)) }
                repeat(after.coerceIn(0, 64)) { session?.writeUtf8("\u001b[3~") }
                return true
            }
            override fun setComposingText(text: CharSequence, newline: Int): Boolean = true
            override fun finishComposingText(): Boolean = true
        }
    }

    fun sendTypedText(s: CharSequence) {
        val ses = session ?: return
        if (ctrlArmed) {
            for (ch in s) sendCtrlChar(ch)
            setCtrlArmed(false)
            return
        }
        if (buffer?.bracketedPaste == true && s.length > 1) {
            ses.writeUtf8("\u001b[200~")
            ses.writeUtf8(s.toString())
            ses.writeUtf8("\u001b[201~")
        } else {
            ses.writeUtf8(s.toString())
        }
        if (scrollOffset != 0) scrollOffset = 0
    }

    private fun sendCtrlChar(ch: Char) {
        val b = when (ch) {
            in 'a'..'z' -> ch.code - 96
            in 'A'..'Z' -> ch.code - 64
            '[' -> 0x1b
            '\\' -> 0x1c
            ']' -> 0x1d
            '^' -> 0x1e
            '_' -> 0x1f
            ' ' -> 0
            else -> ch.code and 0xFF
        }
        session?.write(byteArrayOf(b.toByte()))
    }

    fun setCtrlArmed(on: Boolean) {
        ctrlArmed = on
        onCtrlToggled?.invoke(on)
    }

    fun hotkey(token: String) {
        val ses = session ?: return
        when (token) {
            "esc" -> ses.writeUtf8("\u001b")
            "tab" -> ses.writeUtf8("\t")
            "ctrl" -> setCtrlArmed(!ctrlArmed)
            "copy" -> copyToClipboard()
            "paste" -> pasteFromClipboard()
            "ctrlc" -> ses.write(byteArrayOf(3))
            "ctrld" -> ses.write(byteArrayOf(4))
            "tilde" -> ses.writeUtf8("~")
            "pipe" -> ses.writeUtf8("|")
            "left", "right", "up", "down" -> sendArrow(token, false)
            "kbd" -> toggleKeyboard()
        }
    }

    private fun sendArrow(dir: String, ctrl: Boolean) {
        val ses = session ?: return
        val code = when (dir) {
            "left" -> "D"
            "right" -> "C"
            "up" -> "A"
            else -> "B"
        }
        val seq = if (ctrl) "\u001b[1;5$code"
        else if (buffer?.appCursorKeys == true) "\u001bO$code"
        else "\u001b[$code"
        ses.writeUtf8(seq)
        if (ctrlArmed) setCtrlArmed(false)
    }

    fun copyToClipboard() {
        val b = buffer ?: return
        val text = b.copyVisibleText()
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("TermSail", text))
    }

    private fun pasteFromClipboard() {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context).toString()
        if (text.isNotEmpty()) sendTypedText(text)
    }

    fun setClipboardText(text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("TermSail", text))
    }

    fun toggleKeyboard() {
        requestFocus()
        val imm = context.getSystemService(InputMethodManager::class.java) ?: return
        if (keyboardShown) {
            imm.hideSoftInputFromWindow(windowToken, 0)
            keyboardShown = false
        } else {
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            keyboardShown = true
        }
    }

    private fun handleKeyCode(keyCode: Int, e: KeyEvent): Boolean {
        val ses = session ?: return false
        if (ctrlArmed && !e.isCtrlPressed && e.isShiftPressed && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            // ignore weird combos
        }
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> ses.writeUtf8("\r")
            KeyEvent.KEYCODE_DEL -> ses.writeUtf8("\u007f")
            KeyEvent.KEYCODE_ESCAPE -> ses.writeUtf8("\u001b")
            KeyEvent.KEYCODE_TAB -> ses.writeUtf8("\t")
            KeyEvent.KEYCODE_DPAD_LEFT -> sendArrow("left", e.isCtrlPressed)
            KeyEvent.KEYCODE_DPAD_RIGHT -> sendArrow("right", e.isCtrlPressed)
            KeyEvent.KEYCODE_DPAD_UP -> sendArrow("up", e.isCtrlPressed)
            KeyEvent.KEYCODE_DPAD_DOWN -> sendArrow("down", e.isCtrlPressed)
            else -> {
                if (e.isCtrlPressed) {
                    val b = when (keyCode) {
                        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> keyCode - KeyEvent.KEYCODE_A + 1
                        KeyEvent.KEYCODE_SPACE -> 0
                        KeyEvent.KEYCODE_COMMA -> 0x1d
                        KeyEvent.KEYCODE_PERIOD -> 0x1e
                        else -> -1
                    }
                    if (b >= 0) ses.write(byteArrayOf(b.toByte())) else return false
                } else {
                    val ch = e.getUnicodeChar(e.metaState and KeyEvent.META_ALT_ON.inv())
                    if (ch == 0) return false
                    if (ctrlArmed) {
                        sendCtrlChar(ch.toChar())
                        setCtrlArmed(false)
                    } else {
                        sendTypedText(String(Character.toChars(ch)))
                    }
                }
            }
        }
        if (scrollOffset != 0) scrollOffset = 0
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (session != null && keyCode != KeyEvent.KEYCODE_BACK) {
            if (handleKeyCode(keyCode, event)) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ scroll

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val b = buffer ?: return super.onTouchEvent(event)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                startOffset = scrollOffset
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - downY
                val dx = event.x - downX
                if (kotlin.math.abs(dy) > cellH || kotlin.math.abs(dx) > cellW) dragging = true
                if (dragging) {
                    val max = (b.totalLines - b.rows).coerceAtLeast(0)
                    scrollOffset = (startOffset + (dy / cellH).toInt()).coerceIn(0, max)
                    postInvalidateOnAnimation()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    requestFocus()
                    // Always ask for the keyboard: showSoftInput is a no-op when it is
                    // already up, so a stale flag can never wedge the tap-to-type path.
                    val imm = context.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                    keyboardShown = true
                }
                dragging = false
            }
        }
        return true
    }
}
