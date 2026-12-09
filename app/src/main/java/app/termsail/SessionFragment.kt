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

/**
 * Full-screen session view, modelled on Termius: the terminal fills the screen and the
 * session tab bar plus hotkey row form a stack that sits directly above the keyboard
 * (MainActivity pads this view's bottom by the IME inset), instead of the terminal being
 * squeezed between fixed bars like before.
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
        for (v in termViews.values) binding.termFrame.removeView(v)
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
        b.hotkeys.rebuild()
        b.hotkeys.visibility = if (Prefs.hotkeysEnabled) View.VISIBLE else View.GONE
    }

    private fun rebuild() {
        val b = _binding ?: return
        val sessions = SessionManager.all()

        for (v in termViews.values) v.refreshStyleIfStale()

        // Skip no-op rebuilds: OSC title churn used to rebuild the strip per update,
        // which also ate taps mid-gesture.
        val sig = buildString {
            append(selectedId).append('|')
            for (s in sessions) append(s.id).append(':').append(s.state).append(':').append(s.title).append(';')
        }
        if (sig == lastSignature && termViews.size == sessions.size) {
            Log.i(TAG, "rebuild skipped (unchanged) sessions=${sessions.size}")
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
                val tv = TerminalView(requireContext())
                b.termFrame.addView(tv, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
                tv.bindSession(s)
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
            if (show && id in live) {
                v.session?.let { b.hotkeys.bind(v) }
            }
        }
        b.hotkeys.visibility =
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