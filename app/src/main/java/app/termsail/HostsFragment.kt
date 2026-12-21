package app.termsail

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import app.termsail.databinding.FragmentHostsBinding
import app.termsail.databinding.ItemHostBinding

class HostsFragment : Fragment() {

    private var _binding: FragmentHostsBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: HostAdapter
    private var query = ""
    private var sortAsc = true

    private val managerListener = object : SessionManager.Listener {
        override fun onSessionsChanged() {
            if (_binding != null) refresh()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHostsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        sortAsc = Prefs.sortAsc
        binding.searchField.setHint("Search hosts")
        adapter = HostAdapter(
            onClick = { h -> (activity as? MainActivity)?.openHost(h) },
            onLongClick = { h -> showOptions(h) }
        )
        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter

        binding.fab.setOnClickListener {
            HostEditDialogFragment.show(parentFragmentManager, null)
        }
        binding.btnSearch.setOnClickListener {
            if (binding.searchField.visibility == View.VISIBLE) {
                binding.searchField.visibility = View.GONE
                query = ""
                binding.searchField.setText("")
            } else {
                binding.searchField.visibility = View.VISIBLE
                binding.searchField.requestFocus()
            }
            refresh()
        }
        binding.searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {
                query = s?.toString().orEmpty().trim()
                refresh()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.btnSort.setOnClickListener {
            sortAsc = !sortAsc
            Prefs.sortAsc = sortAsc
            binding.btnSort.alpha = if (sortAsc) 1f else 0.5f
            refresh()
        }
        binding.btnSort.alpha = if (sortAsc) 1f else 0.5f
    }

    override fun onStart() {
        super.onStart()
        SessionManager.addListener(managerListener)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onStop() {
        SessionManager.removeListener(managerListener)
        super.onStop()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun showOptions(h: HostConfig) {
        val items = arrayOf(
            getString(R.string.connect_now),
            getString(R.string.edit_host),
            getString(R.string.delete),
            getString(R.string.wake_wol),
            "Browse files (SFTP)"
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(h.name.ifEmpty { h.host })
            .setItems(items) { _, which ->
                when (which) {
                    0 -> (activity as? MainActivity)?.openHost(h, forceNew = true)
                    1 -> HostEditDialogFragment.show(parentFragmentManager, h.id)
                    3 -> {
                        val mac = h.mac
                        if (mac.isEmpty()) {
                            Toast.makeText(requireContext(), "No MAC saved for this host", Toast.LENGTH_SHORT).show()
                        } else {
                            // UDP send off the main thread: StrictMode throws
                            // NetworkOnMainThreadException on socket writes there,
                            // which silently failed every magic packet on 0.7.0/0.7.1.
                            val appCtx = requireContext().applicationContext
                            val act = requireActivity()
                            Thread {
                                val msg = Wol.sendWol(appCtx, mac)
                                act.runOnUiThread {
                                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                }
                            }.start()
                        }
                    }
                    4 -> startActivity(
                        android.content.Intent(requireContext(), SftpActivity::class.java)
                            .putExtra("host_id", h.id)
                    )
                    2 -> MaterialAlertDialogBuilder(requireContext())
                        .setMessage("Delete ${h.name.ifEmpty { h.host }}?")
                        .setPositiveButton(R.string.delete) { _, _ ->
                            HostRepository.delete(h.id)
                            refresh()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    fun refresh() {
        val b = _binding ?: return
        var list = HostRepository.all()
        if (query.isNotEmpty()) {
            val q = query.lowercase()
            list = list.filter {
                it.name.lowercase().contains(q) || it.host.lowercase().contains(q) ||
                    it.user.lowercase().contains(q)
            }
        }
        list = list.sortedBy { it.name.lowercase() }
        if (!sortAsc) list = list.reversed()
        adapter.submit(list)
        binding.emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ adapter

    class HostVH(val b: ItemHostBinding) : RecyclerView.ViewHolder(b.root)

    class HostAdapter(
        val onClick: (HostConfig) -> Unit,
        val onLongClick: (HostConfig) -> Unit
    ) : RecyclerView.Adapter<HostVH>() {

        private var items: List<HostConfig> = emptyList()

        fun submit(list: List<HostConfig>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HostVH {
            val b = ItemHostBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return HostVH(b)
        }

        override fun onBindViewHolder(holder: HostVH, position: Int) {
            val h = items[holder.bindingAdapterPosition]
            val b = holder.b
            b.tvName.text = h.name.ifEmpty { "${h.user}@${h.host}" }
            val active = SessionManager.activeCountForHost(h.id)
            if (active > 0) {
                b.tvSub.text = "Active"
                b.tvSub.setTextColor(0xFF73A2E5.toInt())
                b.tvBadge.visibility = View.VISIBLE
                b.tvBadge.text = "$active \u25BE"
            } else {
                b.tvSub.text = "ssh, ${h.user}"
                b.tvSub.setTextColor(0xFF929AB0.toInt())
                b.tvBadge.visibility = View.GONE
            }
            b.card.setOnClickListener { onClick(h) }
            b.card.setOnLongClickListener { onLongClick(h); true }
        }

        override fun getItemCount(): Int = items.size
    }
}
