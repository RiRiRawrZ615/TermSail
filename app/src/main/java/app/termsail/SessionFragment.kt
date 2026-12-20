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
            SessionManager.all().find { it.id == id }?.attachView(null)
        }
        termViews.clear()
        _binding = null
        super.onDestroyView()
    }

    fun openHost(h: HostConfig) {
        val s = SessionManager.openHost(h)
        selectSession(s.id)
    }

    fun selectSession(id: Long) {
        selectedId = id
        lastSignature = ""
        if (_binding != null) rebuild()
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

    /** Shrink the cell size just enough to reach Prefs.autofitCols columns on this
     *  screen, so TUI apps that demand 80/132 columns do not force manual 8px fonts. */
    private fun autoFitColumns(v: TerminalView) {
        val target = Prefs.autofitCols
        if (target <= 0 || v.width <= 0) {
            android.util.Log.i("TermSail", "autofit skip target=$target width=${v.width}")
            return
        }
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
        if (cols >= target && px != startPx) v.setTextSize(px.toInt())
        android.util.Log.i(
            "TermSail",
            "autofit target=$target startPx=$startPx chosenPx=$px cols=$cols"
        )
    }

    private fun colsFor(v: TerminalView, px: Float, paint: android.text.TextPaint): Int {
        paint.textSize = px
        val cell = paint.measureText("X").coerceAtLeast(1f)
        return kotlin.math.floor(v.width / cell).toInt()
    }

    private fun addSnippetChip(strip: android.widget.LinearLayout, s: SshSession) {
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

    private fun newTerminalView(s: SshSession): TerminalView {

        val v = TerminalView(requireContext(), null)
        v.setIsTerminalViewKeyLoggingEnabled(true)
        val client = TermSailViewClient({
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
        TermPalette.apply(v)
        // TermSail: keyboard comes up with the terminal, not on a blind tap.
        v.post { showKeyboardFor(v) }
        // Wait for a real layout pass: a single post runs before layout and v.width is
        // still 0 there, so the old single-shot attempt silently skipped every time.
        v.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: android.view.View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                if (view.width > 0) {
                    view.removeOnLayoutChangeListener(this)
                    view.post { autoFitColumns(v) }
                }
            }
        })
        return v
    }

    private fun rebuild() {
        val b = _binding ?: return
        val sessions = SessionManager.all()

        // Font/palette/size changes in Settings only fire notifyChanged; push the new
        // style into every live view even when the session signature is unchanged.
        for (v in termViews.values) TermPalette.apply(v)

        // Skip no-op rebuilds: OSC title churn used to rebuild the strip per update,
        // which also ate taps mid-gesture.
        val sig = buildString {
            append(selectedId).append('|')
            for (s in sessions) append(s.id).append(':').append(s.state).append(':').append(s.title).append(';')
        }
        if (sig == lastSignature && termViews.size == sessions.size) {
            return
        }
        Log.i(TAG, "rebuild sessions=${sessions.size} views=${termViews.size} sel=$selectedId")
        lastSignature = sig

        b.tabsStrip.removeAllViews()
        for (s in sessions) {
            val tab = ItemConnTabBinding.inflate(layoutInflater, b.tabsStrip, false)
            val title = s.title + when (s.state) {
                SshSession.State.FAILED -> "  ✕"
                SshSession.State.CLOSED -> "  –"
                else -> ""
            }
            tab.tabTitle.text = title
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

        if (selectedId !in live) {
            selectedId = sessions.lastOrNull()?.id ?: -1L
            lastSignature = ""
        }

        for ((id, v) in termViews) {
            val show = id == selectedId
            v.visibility = if (show) View.VISIBLE else View.GONE
        }
        val sel = termViews[selectedId]
        if (sel != null) {
            HotkeyBar.wire(b.hotkeysStrip, sel, SessionManager.all().first { it.id == selectedId }.termHost,
                Prefs.hotkeysOrder)
            addSnippetChip(b.hotkeysStrip, SessionManager.all().first { it.id == selectedId })
        }
        b.hotkeysScroll.visibility =
            if (Prefs.hotkeysEnabled && sessions.isNotEmpty()) View.VISIBLE else View.GONE

        if (sessions.isEmpty()) {
            if (hadSessions) (activity as? MainActivity)?.leaveSessionToLanding()
        } else {
            hadSessions = true
        }
    }

    private companion object {
        const val TAG = "TermSailUI"
    }
}