package app.termsail

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.termsail.databinding.ActivitySftpBinding
import app.termsail.databinding.ItemSftpEntryBinding
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Standalone SFTP browser: list, navigate, mkdir, rename, delete, upload (system
 * picker) and download (into MediaStore Downloads). Launched from the host
 * long-press menu with a host id, or from the Connections page "Connect via
 * SFTP" row with a saved host id or a quick user@host config; opens its own
 * SSH connection separate from terminal sessions so browsing never disturbs a
 * live terminal.
 *
 * 0.10.10: UI moved from fully-programmatic views to activity_sftp.xml
 * (MaterialToolbar + icon actions + styled rows + loading/empty/error states +
 * transfer progress bar + jump-to-path). All sshj logic and its threading
 * rules are unchanged: every sftp call stays on the background thread, and the
 * AIOOBE self-heal reconnect is preserved.
 */
class SftpActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySftpBinding
    private lateinit var host: HostConfig
    private lateinit var pathView: TextView
    private lateinit var list: RecyclerView
    private val adapter = EntryAdapter()
    private var client: SSHClient? = null
    private var session: net.schmizz.sshj.connection.channel.direct.Session? = null
    private var sftp: SFTPClient? = null
    private var cwd: String = "~"
    private val entries = ArrayList<RemoteResourceInfo>()

    private val uploadPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { uploadFrom(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val quick = intent.getBooleanExtra(EXTRA_QUICK, false)
        val quickHost = intent.getStringExtra(EXTRA_HOST).orEmpty()
        val resolved: HostConfig? = if (quick && quickHost.isNotEmpty()) {
            HostConfig(
                name = "",
                host = quickHost,
                port = intent.getIntExtra(EXTRA_PORT, 22),
                user = intent.getStringExtra(EXTRA_USER).orEmpty(),
            )
        } else {
            HostRepository.byId(intent.getStringExtra(EXTRA_HOST_ID).orEmpty())
                ?: HostRepository.all().firstOrNull()
        }
        if (resolved == null) {
            finish()
            return
        }
        host = resolved

        binding = ActivitySftpBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pathView = binding.pathView
        list = binding.list
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        binding.toolbar.title = host.label()
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_up -> goUp()
                R.id.menu_mkdir -> promptMkdir()
                R.id.menu_upload -> uploadPicker.launch(arrayOf("*/*"))
                R.id.menu_jump -> jumpToPath()
                R.id.menu_refresh -> refresh()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        binding.pathView.setOnClickListener { jumpToPath() }
        binding.stateRetry.setOnClickListener { retryReconnect() }

        showLoading("Connecting to ${host.host}...")
        connectAndList()
    }

    // ---------------------------------------------------------------- connection

    private fun connectAndList() = background {
        showLoading("Connecting to ${host.host}...")
        var err: String? = null
        runCatching {
            val c = SSHClient(SshCrypto.newConfig())
            c.setConnectTimeout(8_000)
            c.addHostKeyVerifier(verifier())
            c.connect(host.host, host.port)
            auth(c)
            client = c
            // SSHClient itself is the SessionFactory SFTPClient wants; no separate
            // session needed for the file subsystem.
            sftp = SFTPClient(c)
            // The SFTP server's cwd at session start is the user's home. "~" is a
            // shell convention the protocol does not expand, which made the first
            // listing ask for a literal directory named "~" ("no such file").
            cwd = runCatching { sftp?.canonicalize(".") }.getOrNull()
                ?: runCatching { sftp?.canonicalize("~") }.getOrNull() ?: "~"
            Log.i("TermSail", "sftp cwd=" + cwd)
            refreshList()
        }.onFailure { err = it.message ?: it.javaClass.simpleName }
        val e = err
        if (e != null) {
            showError(e)
            onUi { Toast.makeText(this@SftpActivity, "SFTP: $e", Toast.LENGTH_LONG).show() }
        }
    }

    private fun auth(c: SSHClient) {
        val keyPath = host.keyPath
        if (!keyPath.isNullOrEmpty() && java.io.File(keyPath).exists()) {
            val pass = host.keyPass
            val provider = if (pass.isNotEmpty()) c.loadKeys(keyPath, pass) else c.loadKeys(keyPath)
            if (runCatching { c.authPublickey(host.user, provider) }.isSuccess) return
        }
        if (!host.password.isNullOrEmpty()) {
            if (runCatching { c.authPassword(host.user, host.password!!) }.isSuccess) return
        }
        var entered: String? = null
        val latch = CountDownLatch(1)
        onUi {
            val box = LinearLayout(this)
            box.setPadding(48, 48, 48, 0)
            val field = EditText(this)
            field.hint = "Password"
            box.addView(field)
            MaterialAlertDialogBuilder(this)
                .setTitle("${host.user}@${host.host}")
                .setView(box)
                .setPositiveButton("OK") { d, _ ->
                    entered = field.text.toString()
                    d.dismiss()
                }
                .setNegativeButton("Cancel") { d, _ -> d.dismiss() }
                .setOnDismissListener { latch.countDown() }
                .show()
        }
        latch.await(60, TimeUnit.SECONDS)
        if (entered != null && runCatching { c.authPassword(host.user, entered!!) }.isSuccess) return
        runCatching { c.auth(host.user, net.schmizz.sshj.userauth.method.AuthNone()) }
    }

    private fun verifier(): HostKeyVerifier = object : HostKeyVerifier {
        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val fp = "SHA256:" + Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(key.encoded), Base64.NO_WRAP
            )
            if (Prefs.hasKnownKey(hostname, port, fp)) return true
            var ok = false
            val latch = CountDownLatch(1)
            onUi {
                MaterialAlertDialogBuilder(this@SftpActivity)
                    .setTitle("Unknown host key")
                    .setMessage("$hostname:$port\n$fp\n\nTrust and save?")
                    .setPositiveButton("Trust") { d, _ -> ok = true; d.dismiss() }
                    .setNegativeButton("Cancel") { d, _ -> d.dismiss() }
                    .setOnDismissListener { latch.countDown() }
                    .show()
            }
            latch.await(60, TimeUnit.SECONDS)
            if (ok) Prefs.addKnownKey(hostname, port, fp)
            return ok
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> =
            ArrayList()
    }

    // ---------------------------------------------------------------- operations

    private fun goUp() {
        if (cwd == "~" || cwd == "/") return
        val cut = cwd.lastIndexOf('/')
        val next = if (cut <= 0) "/" else cwd.substring(0, cut)
        // sshj's transport is not thread-safe: every call, including this one,
        // belongs on the background thread (main-thread ls raced and corrupted
        // internal buffers: negative-index array copy toast).
        background {
            cwd = next
            refreshList()
        }
    }

    private fun jumpToPath() {
        val box = LinearLayout(this)
        box.setPadding(48, 48, 48, 0)
        val field = EditText(this)
        field.hint = "/path/to/folder"
        field.setText(cwd)
        box.addView(field)
        MaterialAlertDialogBuilder(this)
            .setTitle("Open path")
            .setView(box)
            .setPositiveButton("Go") { d, _ ->
                val p = field.text.toString().trim()
                if (p.isNotEmpty()) background {
                    cwd = p
                    refreshList()
                }
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptMkdir() {
        val box = LinearLayout(this)
        box.setPadding(48, 48, 48, 0)
        val field = EditText(this)
        field.hint = "Folder name"
        box.addView(field)
        MaterialAlertDialogBuilder(this)
            .setTitle("New folder in $cwd")
            .setView(box)
            .setPositiveButton("Create") { d, _ ->
                val name = field.text.toString().trim()
                if (name.isNotEmpty()) background {
                    runCatching { sftp?.mkdir(join(name)) }.onFailure { toast("mkdir: $it") }
                    refreshList()
                }
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun uploadFrom(uri: Uri) {
        binding.progress.visibility = View.VISIBLE
        background {
            var err: String? = null
            runCatching {
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "upload"
                val tmp = java.io.File(cacheDir, "upload_tmp")
                contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                sftp?.put(tmp.absolutePath, join(name))
                tmp.delete()
            }.onFailure { err = it.message }
            val e = err
            onUi {
                binding.progress.visibility = View.GONE
                Toast.makeText(this, e ?: "Uploaded", Toast.LENGTH_SHORT).show()
            }
            refreshList()
        }
    }

    /**
     * Follow a symlink: read its target, resolve relative targets against the
     * entry's parent, verify the resolved path exists (a broken link toasts
     * instead of landing on the error screen), then navigate into it. Every
     * sshj call stays on the background thread like the rest of this activity.
     * Symlinks used to render as plain files with a misleading byte size and no
     * way through (RiRi 2026-12-27).
     */
    private fun followLink(entry: RemoteResourceInfo) {
        background {
            var err: String? = null
            runCatching {
                val target = sftp?.readlink(entry.path)
                    ?: throw java.io.IOException("readlink failed")
                val resolved = if (target.startsWith("/")) {
                    normalizeRemote(target)
                } else {
                    normalizeRemote(((entry.parent ?: cwd).let { if (it.endsWith("/")) it else "$it/" }) + target)
                }
                runCatching { sftp?.stat(resolved) }.getOrNull()
                    ?: throw java.io.IOException("broken symlink: ${entry.name} -> $target")
                cwd = resolved
                refreshList()
            }.onFailure { err = it.message ?: it.javaClass.simpleName }
            val e = err
            if (e != null) toast(e)
        }
    }

    /** Collapse "." and ".." segments and duplicate slashes in a remote path. */
    private fun normalizeRemote(path: String): String {
        val parts = ArrayList<String>()
        for (seg in path.split("/")) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        return (if (path.startsWith("/")) "/" else "") + parts.joinToString("/")
    }

    private fun isSymlink(entry: RemoteResourceInfo): Boolean =
        entry.attributes.type == net.schmizz.sshj.sftp.FileMode.Type.SYMLINK

    private fun fileActions(entry: RemoteResourceInfo) {
        val name = entry.name
        val link = isSymlink(entry)
        val items = if (entry.isDirectory) {
            arrayOf("Open", "Rename", "Delete")
        } else if (link) {
            arrayOf("Open", "Download", "Rename", "Delete")
        } else {
            arrayOf("Download", "Rename", "Delete")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(items) { _, which ->
                when {
                    items[which] == "Open" ->
                        if (link) followLink(entry)
                        else background { cwd = join(name); refreshList() }
                    items[which] == "Download" -> {
                        binding.progress.visibility = View.VISIBLE
                        background {
                            var err: String? = null
                            runCatching {
                                val tmp = java.io.File(cacheDir, name)
                                sftp?.get(join(name), tmp.absolutePath)
                                val values = android.content.ContentValues().apply {
                                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                                }
                                if (android.os.Build.VERSION.SDK_INT >= 29) {
                                    val out = contentResolver.insert(
                                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                    out?.let { u ->
                                        contentResolver.openOutputStream(u)?.use { os ->
                                            tmp.inputStream().use { it.copyTo(os) }
                                        }
                                    }
                                } else {
                                    val dst = java.io.File(getExternalFilesDir(null), name)
                                    tmp.inputStream().use { input ->
                                        dst.outputStream().use { input.copyTo(it) }
                                    }
                                    tmp.delete()
                                }
                                tmp.delete()
                            }.onFailure { err = it.message }
                            val e = err
                            onUi {
                                binding.progress.visibility = View.GONE
                                Toast.makeText(this, e ?: "Saved to Downloads: $name", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    items[which] == "Rename" -> promptRename(entry)
                    else -> background {
                        runCatching {
                            if (entry.isDirectory) sftp?.rmdir(join(name)) else sftp?.rm(join(name))
                        }.onFailure { toast(it.message) }
                        refreshList()
                    }
                }
            }
            .show()
    }

    private fun promptRename(entry: RemoteResourceInfo) {
        val box = LinearLayout(this)
        box.setPadding(48, 48, 48, 0)
        val field = EditText(this)
        field.hint = "New name"
        field.setText(entry.name)
        box.addView(field)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename ${entry.name}")
            .setView(box)
            .setPositiveButton("Rename") { d, _ ->
                val newName = field.text.toString().trim()
                if (newName.isNotEmpty() && newName != entry.name) {
                    background {
                        runCatching { sftp?.rename(join(entry.name), join(newName)) }
                            .onFailure { toast(it.message) }
                        refreshList()
                    }
                }
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refresh() = background { refreshList() }

    private fun retryReconnect() = background {
        runCatching { sftp?.close() }
        runCatching { client?.disconnect() }
        connectAndList()
    }

    private fun refreshList() {
        var err: String? = null
        runCatching {
            val fresh = sftp?.ls(cwd) ?: emptyList()
            entries.clear()
            entries.addAll(fresh.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })))
            onUi {
                pathView.text = cwd
                adapter.notifyDataSetChanged()
                if (entries.isEmpty()) showEmpty() else showList()
            }
        }.onFailure { err = it.message
            Log.w("TermSail", "sftp ls failed path=$cwd", it)
            // An aborted or raced transmit can leave sshj's encoder corrupted, and
            // then every later ls dies with ArrayIndexOutOfBounds until reconnect.
            // Tear the connection down and rebuild it so browsing self-heals.
            if (it is ArrayIndexOutOfBoundsException) {
                runCatching { sftp?.close() }
                connectAndList()
                err = null // the reconnect owns UI/state from here; skip the error paint
            }
        }
        val e = err
        if (e != null) {
            showError(e)
            onUi { Toast.makeText(this, "SFTP: $e", Toast.LENGTH_LONG).show() }
        }
    }

    private fun join(name: String): String =
        if (cwd == "~" || cwd == "/") "$cwd/$name" else "$cwd/$name".replace("//", "/")

    private fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
        else -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    }

    // ---------------------------------------------------------------- states

    private fun showLoading(text: String) = onUi {
        binding.stateView.visibility = View.VISIBLE
        binding.stateSpinner.visibility = View.VISIBLE
        binding.stateText.text = text
        binding.stateRetry.visibility = View.GONE
        binding.list.visibility = View.GONE
    }

    private fun showEmpty() = onUi {
        binding.stateView.visibility = View.VISIBLE
        binding.stateSpinner.visibility = View.GONE
        binding.stateText.text = "Empty folder"
        binding.stateRetry.visibility = View.GONE
        binding.list.visibility = View.VISIBLE
    }

    private fun showError(msg: String) = onUi {
        binding.stateView.visibility = View.VISIBLE
        binding.stateSpinner.visibility = View.GONE
        binding.stateText.text = msg
        binding.stateRetry.visibility = View.VISIBLE
        binding.list.visibility = View.VISIBLE
    }

    private fun showList() = onUi {
        binding.stateView.visibility = View.GONE
        binding.list.visibility = View.VISIBLE
    }

    private fun toast(msg: String?) = onUi {
        Toast.makeText(this, msg ?: "failed", Toast.LENGTH_SHORT).show()
    }

    private fun background(block: () -> Unit) {
        Thread { runCatching(block).onFailure { Log.w("TermSail", "sftp bg failed", it) } }.start()
    }

    private fun onUi(block: () -> Unit) {
        runOnUiThread { runCatching(block).onFailure { Log.w("TermSail", "sftp ui failed", it) } }
    }

    override fun onDestroy() {
        runCatching { sftp?.close() }
        runCatching { session?.close() }
        runCatching { client?.disconnect() }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- list

    inner class EntryAdapter : RecyclerView.Adapter<EntryVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryVH {
            val b = ItemSftpEntryBinding.inflate(
                android.view.LayoutInflater.from(parent.context), parent, false)
            return EntryVH(b)
        }

        override fun onBindViewHolder(holder: EntryVH, position: Int) {
            val e = entries[position]
            val b = holder.binding
            val link = isSymlink(e)
            if (e.isDirectory) {
                b.entryIcon.setImageResource(R.drawable.ic_folder_sftp)
                b.entryIcon.setColorFilter(0xFF73A2E5.toInt())
                b.entryMeta.text = "folder"
            } else if (link) {
                // Distinct tint + meta so a symlink stops masquerading as a plain
                // file with a misleading byte size; tap follows it (below).
                b.entryIcon.setImageResource(R.drawable.ic_file_sftp)
                b.entryIcon.setColorFilter(0xFFB58CE5.toInt())
                b.entryMeta.text = "symlink"
            } else {
                b.entryIcon.setImageResource(R.drawable.ic_file_sftp)
                b.entryIcon.colorFilter = null
                b.entryMeta.text = humanSize(e.attributes.size)
            }
            b.entryName.text = e.name
            // Tap a folder to enter it, tap a symlink to follow it, tap a file for
            // its menu; the menu (including rename/delete for folders) lives on
            // long-press.
            b.root.setOnClickListener {
                if (link) followLink(e)
                else if (e.isDirectory) {
                    // ls() touches the socket: keep it off the main thread like
                    // every other sshj call in this activity.
                    background {
                        cwd = join(e.name)
                        refreshList()
                    }
                } else fileActions(e)
            }
            b.root.setOnLongClickListener { fileActions(e); true }
        }

        override fun getItemCount(): Int = entries.size
    }

    class EntryVH(val binding: ItemSftpEntryBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        const val EXTRA_HOST_ID = "host_id"
        const val EXTRA_QUICK = "quick"
        private const val EXTRA_USER = "quick_user"
        private const val EXTRA_HOST = "quick_host"
        private const val EXTRA_PORT = "quick_port"

        fun intentForHost(ctx: Context, hostId: String): Intent =
            Intent(ctx, SftpActivity::class.java).putExtra(EXTRA_HOST_ID, hostId)

        fun intentForQuick(ctx: Context, cfg: HostConfig): Intent =
            Intent(ctx, SftpActivity::class.java)
                .putExtra(EXTRA_QUICK, true)
                .putExtra(EXTRA_USER, cfg.user)
                .putExtra(EXTRA_HOST, cfg.host)
                .putExtra(EXTRA_PORT, cfg.port)
    }
}
