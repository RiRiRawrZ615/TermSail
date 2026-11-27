package app.termsail

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.Toast
import androidx.fragment.app.Fragment
import app.termsail.databinding.FragmentConnectionsBinding
import app.termsail.databinding.ItemConnTabBinding

class ConnectionsFragment : Fragment() {

    private var _binding: FragmentConnectionsBinding? = null
    private val binding get() = _binding!!

    private val termViews = LinkedHashMap<Long, TerminalView>()
    private var selectedId = -1L

    private val managerListener = object : SessionManager.Listener {
        override fun onSessionsChanged() {
            if (_binding != null) rebuild()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentConnectionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnConnect.setOnClickListener { quickConnect() }
        binding.quickInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                quickConnect(); true
            } else false
        }
        applyHotkeysVisibility()
    }

    override fun onStart() {
        super.onStart()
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

    fun applyHotkeysVisibility() {
        val b = _binding ?: return
        b.hotkeys.rebuild()
        b.hotkeys.visibility = if (Prefs.hotkeysEnabled) View.VISIBLE else View.GONE
    }

    private fun quickConnect() {
        val text = binding.quickInput.text?.toString().orEmpty()
        val cfg = HostConfig.parseQuick(text)
        if (cfg == null) {
            Toast.makeText(requireContext(), "Could not parse: $text", Toast.LENGTH_SHORT).show()
            return
        }
        binding.quickInput.setText("")
        (activity as? MainActivity)?.openHost(cfg)
    }

    fun selectSession(id: Long) {
        selectedId = id
        if (_binding != null) rebuild()
    }

    private fun rebuild() {
        val b = _binding ?: return
        val sessions = SessionManager.all()

        b.tabsStrip.removeAllViews()
        for (s in sessions) {
            val tab = ItemConnTabBinding.inflate(layoutInflater, b.tabsStrip, false)
            val title = s.title + when (s.state) {
                SshSession.State.FAILED -> "  \u2715"
                SshSession.State.CLOSED -> "  \u2013"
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

        if (selectedId !in live) selectedId = sessions.lastOrNull()?.id ?: -1L

        for ((id, v) in termViews) {
            val show = id == selectedId
            v.visibility = if (show) View.VISIBLE else View.GONE
            if (show && id in live) {
                v.session?.let { b.hotkeys.bind(v) }
            }
        }
        b.hotkeys.visibility =
            if (Prefs.hotkeysEnabled && sessions.isNotEmpty()) View.VISIBLE else View.GONE

        b.emptyText.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
    }
}
