package app.termsail

import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
 * long-press menu with a host id; opens its own SSH connection separate from
 * terminal sessions so browsing never disturbs a live terminal.
 */
class SftpActivity : AppCompatActivity() {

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
        val id = intent.getStringExtra("host_id").orEmpty()
        host = HostRepository.byId(id) ?: HostRepository.all().firstOrNull() ?: return finish()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        pathView = TextView(this)
        pathView.textSize = 14f
        pathView.setPadding(24, 24, 8, 24)
        pathView.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        top.addView(pathView)
        for (label in listOf("Up", "Mkdir", "Upload", "Refresh")) {
            val b = Button(this)
            b.text = label
            b.textSize = 12f
            b.setOnClickListener {
                when (label) {
                    "Up" -> goUp()
                    "Mkdir" -> promptMkdir()
                    "Upload" -> uploadPicker.launch(arrayOf("*/*"))
                    else -> refresh()
                }
            }
            top.addView(b)
        }
        root.addView(top)
        list = RecyclerView(this)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        connectAndList()
    }

    // ---------------------------------------------------------------- connection

    private fun connectAndList() = background {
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
        if (e != null) onUi { Toast.makeText(this@SftpActivity, "SFTP: $e", Toast.LENGTH_LONG).show() }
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
            val field = android.widget.EditText(this)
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

    private fun promptMkdir() {
        val box = LinearLayout(this)
        box.setPadding(48, 48, 48, 0)
        val field = android.widget.EditText(this)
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
            onUi { Toast.makeText(this, e ?: "Uploaded", Toast.LENGTH_SHORT).show() }
            refreshList()
        }
    }

    private fun fileActions(entry: RemoteResourceInfo) {
        val name = entry.name
        val items = if (entry.isDirectory) {
            arrayOf("Open", "Rename", "Delete")
        } else {
            arrayOf("Download", "Rename", "Delete")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(items) { _, which ->
                when {
                    items[which] == "Open" -> background { cwd = join(name); refreshList() }
                    items[which] == "Download" -> background {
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
                        onUi { Toast.makeText(this, e ?: "Saved to Downloads: $name", Toast.LENGTH_SHORT).show() }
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
        val field = android.widget.EditText(this)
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

    private fun refreshList() {
        var err: String? = null
        runCatching {
            val fresh = sftp?.ls(cwd) ?: emptyList()
            entries.clear()
            entries.addAll(fresh.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })))
            onUi {
                pathView.text = cwd
                adapter.notifyDataSetChanged()
            }
        }.onFailure { err = it.message
            Log.w("TermSail", "sftp ls failed path=$cwd", it)
            // An aborted or raced transmit can leave sshj's encoder corrupted, and
            // then every later ls dies with ArrayIndexOutOfBounds until reconnect.
            // Tear the connection down and rebuild it so browsing self-heals.
            if (it is ArrayIndexOutOfBoundsException) {
                runCatching { sftp?.close() }
                connectAndList()
            }
        }
        val e = err
        if (e != null) onUi { Toast.makeText(this, "SFTP: $e", Toast.LENGTH_LONG).show() }
    }

    private fun join(name: String): String =
        if (cwd == "~" || cwd == "/") "$cwd/$name" else "$cwd/$name".replace("//", "/")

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
            val tv = TextView(parent.context)
            tv.textSize = 14f
            tv.setPadding(24, 18, 24, 18)
            return EntryVH(tv)
        }

        override fun onBindViewHolder(holder: EntryVH, position: Int) {
            val e = entries[position]
            val suffix = if (e.isDirectory) "/" else "  ${e.attributes.size} B"
            holder.tv.text = e.name + suffix
            holder.tv.setTextColor(
                if (e.isDirectory) 0xFF73A2E5.toInt() else 0xFFC9D1E0.toInt()
            )
            // Tap a folder to enter it, tap a file for its menu; the menu
            // (including rename/delete for folders) lives on long-press.
            holder.tv.setOnClickListener {
                if (e.isDirectory) {
                    // ls() touches the socket: keep it off the main thread like
                    // every other sshj call in this activity.
                    background {
                        cwd = join(e.name)
                        refreshList()
                    }
                } else fileActions(e)
            }
            holder.tv.setOnLongClickListener { fileActions(e); true }
        }

        override fun getItemCount(): Int = entries.size
    }

    class EntryVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
}