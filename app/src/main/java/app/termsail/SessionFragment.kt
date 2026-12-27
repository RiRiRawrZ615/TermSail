package app.termsail

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import app.termsail.databinding.FragmentSessionBinding
import app.termsail.databinding.ItemConnTabBinding
import com.termux.view.TerminalView

/**
 * Full-screen session view, modelled on Termius: the terminal fills the screen and the
 * session tab bar plus hotkey row form a stack that sits directly above the keyboard
 * (MainActivity pads this view's bottom by the IME inset), instead of the terminal being
 * squeezed between fixed bars like before.
 *
 * Rendering is the vendored Termux TerminalView; each session brings its own
 * SshTermHost (Termux-derived emulation over an SSH channel).
 */
class SessionFragment : Fragment() {

    private var _binding: FragmentSessionBinding? = null
    private val binding get() = _binding!!

    private val termViews = LinkedHashMap<Long, TerminalView>()
    private var selectedId = -1L
    private var lastSignature = ""
    private var lastStructSig = ""
    private var lastTitleSig = ""

    /** Auto-leave is only allowed once we actually had sessions; a fresh fragment
     *  starting with an empty list (host opened in the same tick) must not bounce. */
    private var hadSessions = false

    private val managerListener = object : SessionManager.Listener {
        override fun onSessionsChanged() {
            if (_binding != null) rebuild()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSessionBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnNewConn.setOnClickListener {
            (activity as? MainActivity)?.leaveSessionToLanding()
        }
        applyHotkeysVisibility()
    }

    override fun onStart() {
        super.onStart()
        Log.i(TAG, "session fragment onStart, sessions=${SessionManager.all().size}")
        SessionManager.addListener(managerListener)
        rebuild()
    }

    override fun onStop() {
        SessionManager.removeListener(managerListener)
        super.onStop()
    }

    override fun onDestroyView() {
        for ((id, v) in termViews) {
            binding.termFrame.removeView(v)
            SessionManager.all().find { it.id == id }?.let {
                it.attachView(null)
                it.altListener = null
            }
        }
        termViews.clear()
        _binding = null
        super.onDestroyView()
    }

    fun openHost(h: HostConfig, forceNew: Boolean = false) {
        if (!forceNew) {
            // Tapping a vault host that already has a live session returns to that tab
            // instead of stacking a duplicate on top of it (RiRi 2026-12-21: opening
            // the app and tapping a host "always open[ed] a new one"). The long-press
            // menu's Connect now passes forceNew when a genuinely second shell is
            // wanted. Quick-connect configs carry a fresh UUID every time, so they
            // never match and always open new, which is what an explicit quick
            // connection means.
            val existing = SessionManager.all().firstOrNull {
                it.host.id == h.id &&
                    (it.state == SessionState.CONNECTING || it.state == SessionState.CONNECTED)
            }
            if (existing != null) {
                Log.i(TAG, "openHost: reusing session ${existing.id} for ${h.label()}")
                selectSession(existing.id)
                return
            }
        }
        val s = SessionManager.openHost(h)
        selectSession(s.id)
    }

    /** Open (or reuse) the on-device local shell, then show it. */
    fun openLocal() {
        val s = SessionManager.openLocal()
        selectSession(s.id)
    }

    fun selectSession(id: Long) {
        selectedId = id
        val b = _binding ?: return
        if (termViews.containsKey(id)) applySelection() else { lastSignature = ""; rebuild() }
    }

    fun applyHotkeysVisibility() {
        val b = _binding ?: return
        b.hotkeysScroll.visibility = if (Prefs.hotkeysEnabled) View.VISIBLE else View.GONE
    }

    private fun showKeyboardFor(v: TerminalView) {
        val imm = requireContext().getSystemService(android.view.inputmethod.InputMethodManager::class.java) ?: return
        v.requestFocus()
        if (!imm.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT))
            imm.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
    }

    /** Smallest font px (from the preference baseline down) that reaches [target]
     *  columns at this view's current width; returns the baseline when even the
     *  minimum cannot reach the target. */
    private fun computeFitPx(v: TerminalView, target: Int): Int {
        val dm = resources.displayMetrics
        val minPx = (6f * dm.density * resources.configuration.fontScale).coerceAtLeast(6f)
        // TerminalView extends View, so no textSize/typeface getters: derive the current
        // pixel size the same way TermPalette does, from the stored sp preference.
        val startPx = (Prefs.fontSize.coerceIn(6, 40) * dm.density *
                resources.configuration.fontScale).toInt().coerceAtLeast(8).toFloat()
        val paint = android.text.TextPaint()
        paint.typeface = TermPalette.typefaceFor(Prefs.font, requireContext())
        var px = startPx
        var cols = colsFor(v, px, paint)
        while (cols < target && px > minPx) {
            px -= 1f
            cols = colsFor(v, px, paint)
        }
        return if (cols >= target) px.toInt() else startPx.toInt()
    }

    /**
     * Dynamic auto-fit (RiRi 2026-12-21, option 1): the comfortable preference font
     * is the resting state; while a TUI app (btop/htop/vim/less...) holds the
     * alternate screen, shrink just enough to reach Prefs.autofitCols columns, and
     * restore the baseline when it exits. Static shrinking made the font tiny all
     * the time (80 portrait columns physically require ~8sp on a phone); this way
     * the shrink only happens "when something like btop is opened".
     *
     * Single-writer invariant kept from 0.10.8: the fit result lives on the view
     * tag, TermPalette.apply is the only font writer and reads it, so every mode
     * switch is a deterministic fixed point and cannot ping-pong.
     */
    private fun applyFitMode(v: TerminalView, shrink: Boolean) {
        val target = Prefs.autofitCols
        val cur = v.getTag(R.id.termsail_fit_px) as? Int ?: 0
        if (shrink && target > 0 && v.width > 0) {
            val chosen = computeFitPx(v, target)
            v.setTag(R.id.termsail_fit_px, chosen)
            if (chosen != cur) v.setTextSize(chosen)
            android.util.Log.i(
                "TermSail", "autofit tui-on target=$target chosenPx=$chosen width=${v.width}"
            )
        } else if (cur != 0) {
            v.setTag(R.id.termsail_fit_px, 0)
            TermPalette.apply(v) // tag cleared -> apply writes the comfortable baseline
            android.util.Log.i("TermSail", "autofit tui-off restored baseline font")
        }
    }

    private fun colsFor(v: TerminalView, px: Float, paint: android.text.TextPaint): Int {
        paint.textSize = px
        val cell = paint.measureText("X").coerceAtLeast(1f)
        return kotlin.math.floor(v.width / cell).toInt()
    }

    private fun addSnippetChip(strip: android.widget.LinearLayout, s: TermSession) {
        val density = strip.context.resources.displayMetrics.density
        val chip = android.widget.TextView(strip.context)
        chip.text = "Snip"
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
        chip.setOnClickListener { SnippetDialog.insert(this, s) }
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins((3 * density).toInt(), 0, (3 * density).toInt(), 0)
        strip.addView(chip, lp)
    }

    private fun newTerminalView(s: TermSession): TerminalView {

        val v = TerminalView(requireContext(), null)
        v.setIsTerminalViewKeyLoggingEnabled(true)
        val client = TermSailViewClient({
            // Style pass ONLY: no second font writer here. 0.10.7 added an
            // autoFitColumns call to this hook and it ping-ponged the terminal
            // dimensions forever (apply wrote the baseline size, the fit wrote the
            // shrink size, each change re-fired onEmulatorSet: 4424 pty resizes and
            // an input-dispatch ANR in 14s, verified on-device 2026-12-21). The fit
            // result now lives on the view as a tag that TermPalette.apply reads, so
            // apply is the single deterministic font writer and converges.
            TermPalette.apply(v)
            Log.i(TAG, "emulator set for session ${s.id}")
        })
        client.onTap = {
            val focused = v.requestFocus() || v.requestFocusFromTouch()
            val imm = requireContext().getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            val shown = imm?.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) ?: false
            Log.i(TAG, "tap: focus=$focused hasFocus=${v.hasFocus()} shown=$shown")
            if (!shown) imm?.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
        }
        v.setTerminalViewClient(client)
        v.attachSession(s.termHost)
        s.attachView(v)
        // TUI alt-screen transitions drive the dynamic fit (fires on the main thread
        // from the drain loop): shrink while a wide TUI is up, restore on exit.
        // Whiptail-pinned sessions skip the restore: their static dialogs need the
        // fitted geometry to stay put for every dialog in the session.
        s.altListener = { active ->
            if (_binding != null) termViews[s.id]?.let { applyFitMode(it, active || s.tuiFontPinned) }
        }
        TermPalette.apply(v)
        // TermSail: keyboard comes up with the terminal, not on a blind tap.
        v.post { showKeyboardFor(v) }
        // Real layout passes: a single post runs before layout and v.width is still 0
        // there. Stay attached; on WIDTH changes (first layout, rotation) re-apply the
        // current fit mode: refit the shrink if a TUI is active, otherwise clear any
        // stale fit tag. Height-only changes (keyboard show/hide) do nothing.
        v.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: android.view.View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                if (view.width > 0 && (right - left) != (oldRight - oldLeft)) {
                    v.post { applyFitMode(v, s.altScreenActive || s.tuiFontPinned) }
                }
            }
        })
        return v
    }

    private fun stateSuffix(s: TermSession) = when (s.state) {
        SessionState.FAILED -> "  ✕"
        SessionState.CLOSED -> "  –"
        else -> ""
    }

    private fun rebuild() {
        val b = _binding ?: return
        val sessions = SessionManager.all()

        // Font/palette/size changes in Settings only fire notifyChanged; push the new
        // style into every live view even when the session signature is unchanged.
        for (v in termViews.values) TermPalette.apply(v)

        // Skip no-op rebuilds. Structure (ids + states) and titles are tracked
        // separately: btop & friends churn OSC titles constantly, and a full strip
        // rebuild per change ate taps mid-gesture and made tabbing feel weird.
        val structSig = buildString {
            for (s in sessions) append(s.id).append(':').append(s.state).append(';')
        }
        val titleSig = sessions.joinToString(";") { it.title }
        val sig = structSig + '#' + titleSig + '#' + termViews.size
        if (sig == lastSignature && termViews.size == sessions.size) {
            return
        }
        if (structSig == lastStructSig && titleSig != lastTitleSig &&
            termViews.size == sessions.size && b.tabsStrip.childCount == sessions.size
        ) {
            Log.i(TAG, "rebuild: titles-only, relabel ${sessions.size} tabs in place")
            lastSignature = sig
            lastTitleSig = titleSig
            for (i in sessions.indices) {
                b.tabsStrip.getChildAt(i)
                    .findViewById<android.widget.TextView>(R.id.tabTitle)
                    .text = sessions[i].title + stateSuffix(sessions[i])
            }
            return
        }
        Log.i(TAG, "rebuild sessions=${sessions.size} views=${termViews.size} sel=$selectedId")
        lastSignature = sig
        lastStructSig = structSig
        lastTitleSig = titleSig

        b.tabsStrip.removeAllViews()
        for (s in sessions) {
            val tab = ItemConnTabBinding.inflate(layoutInflater, b.tabsStrip, false)
            tab.tabTitle.text = s.title + stateSuffix(s)
            tab.tabRoot.isSelected = (s.id == selectedId)
            tab.tabRoot.setOnClickListener { selectSession(s.id) }
            tab.tabClose.setOnClickListener { SessionManager.close(s) }
            b.tabsStrip.addView(tab.root)
        }

        val live = sessions.map { it.id }.toSet()
        for (s in sessions) {
            if (!termViews.containsKey(s.id)) {
                val tv = newTerminalView(s)
                b.termFrame.addView(tv, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
                termViews[s.id] = tv
            }
        }
        val stale = termViews.keys.filter { it !in live }
        for (id in stale) {
            termViews[id]?.let { b.termFrame.removeView(it) }
            termViews.remove(id)
        }

        applySelection()

        if (sessions.isEmpty()) {
            if (hadSessions) (activity as? MainActivity)?.leaveSessionToLanding()
        } else {
            hadSessions = true
        }
    }

    /**
     * Selection-only update: tab highlight, terminal visibility, hotkey bar, keyboard.
     * Deliberately cheap and hierarchy-preserving so a tab tap never rebuilds views;
     * the old selectSession -> rebuild path recreated the whole strip per tap, which
     * is what made tabbing feel weird and could leave the newly shown terminal
     * without focus (keyboard input dead until an accidental tap).
     */
    private fun applySelection() {
        val b = _binding ?: return
        val sessions = SessionManager.all()
        val live = sessions.map { it.id }.toSet()
        if (selectedId !in live) selectedId = sessions.lastOrNull()?.id ?: -1L

        for (i in sessions.indices) {
            if (i < b.tabsStrip.childCount) {
                b.tabsStrip.getChildAt(i).isSelected = sessions[i].id == selectedId
            }
        }
        for ((id, v) in termViews) {
            v.visibility = if (id == selectedId) View.VISIBLE else View.GONE
        }
        val sel = termViews[selectedId]
        val sess = sessions.firstOrNull { it.id == selectedId }
        if (sel != null && sess != null) {
            HotkeyBar.wire(b.hotkeysStrip, sel, sess.termHost, Prefs.hotkeysOrder)
            addSnippetChip(b.hotkeysStrip, sess)
            // Hand focus + IME to the terminal that just became visible; a GONE view
            // loses focus silently and nothing re-raised the keyboard on switch.
            sel.post { showKeyboardFor(sel) }
        }
        b.hotkeysScroll.visibility =
            if (Prefs.hotkeysEnabled && sessions.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private companion object {
        const val TAG = "TermSailUI"
    }
}