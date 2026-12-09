package app.termsail

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.fragment.app.Fragment
import app.termsail.databinding.FragmentConnectionsBinding
import app.termsail.databinding.ItemHostBinding
import org.json.JSONObject

/**
 * Connections landing page, modelled on Termius: quick-connect bar on top, then a
 * "Recent connections" list of saved ssh commands, then the "Ways to connect" card.
 * Live sessions live in SessionFragment (full screen), not here.
 */
class ConnectionsFragment : Fragment() {

    private var _binding: FragmentConnectionsBinding? = null
    private val binding get() = _binding!!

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
        binding.rowLocal.setOnClickListener {
            Toast.makeText(requireContext(), "Local shells land in the next milestone", Toast.LENGTH_SHORT).show()
        }
        binding.rowSftp.setOnClickListener {
            Toast.makeText(requireContext(), "SFTP land in the next milestone", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        rebuildRecents()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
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

    private fun rebuildRecents() {
        val b = _binding ?: return
        val recents = Prefs.recents()
        b.recentList.removeAllViews()
        b.noRecents.visibility = if (recents.isEmpty()) View.VISIBLE else View.GONE
        for (r in recents) {
            val row = ItemHostBinding.inflate(layoutInflater, b.recentList, false)
            row.tvName.text = r.optString("name")
            row.tvSub.text = "ssh ${r.optString("user")}@${r.optString("host")} -p ${r.optInt("port", 22)}"
            row.tvBadge.visibility = View.GONE
            row.card.setOnClickListener {
                val cfg = HostConfig(
                    name = r.optString("name"),
                    host = r.optString("host"),
                    port = r.optInt("port", 22),
                    user = r.optString("user")
                )
                (activity as? MainActivity)?.openHost(cfg)
            }
            b.recentList.addView(row.root)
        }
    }
}