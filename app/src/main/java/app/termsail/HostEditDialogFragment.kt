package app.termsail

import android.app.Dialog
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import app.termsail.databinding.DialogHostEditBinding
import net.schmizz.sshj.SSHClient

class HostEditDialogFragment : DialogFragment() {

    private var binding: DialogHostEditBinding? = null
    private var editing: HostConfig? = null
    private var keyPath: String? = null
    private var keyPass: String = ""

    private val pickKey = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importKey(it) } }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val b = DialogHostEditBinding.inflate(layoutInflater)
        binding = b

        editing = arguments?.getString(ARG_HOST_ID)?.let { HostRepository.byId(it) }
        editing?.let { h ->
            b.etName.setText(h.name)
            b.etHost.setText(h.host)
            b.etPort.setText(h.port.toString())
            b.etUser.setText(h.user)
            b.etMac.setText(h.mac)
            b.etAuth.setText(authLabel(h.auth), false)
            keyPath = h.keyPath
            keyPass = h.keyPass
            b.etKey.setText(h.keyPath.orEmpty())
            b.etPassword.setText(if (h.auth == HostConfig.AUTH_KEY) h.keyPass else h.password.orEmpty())
        } ?: run {
            b.etPort.setText("22")
            b.etAuth.setText("None", false)
            b.etHost.requestFocus()
        }

        b.etAuth.setSimpleItems(arrayOf("None", "Password", "Key"))
        b.etAuth.setOnItemClickListener { _, _, _, _ -> applyAuthUi() }
        applyAuthUi()

        b.btnImportKey.setOnClickListener { pickKey.launch(arrayOf("*/*")) }
        b.btnKeychain.setOnClickListener { pickFromKeychain() }
        b.btnSave.setOnClickListener { save() }
        b.btnCancel.setOnClickListener { dismiss() }

        return com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (editing != null) getString(R.string.edit_host) else "New host")
            .setView(b.root)
            .create()
    }

    /**
     * Only show the fields the chosen auth mode actually uses. With "None" the password box and
     * the key row are dead space; with "Key" the password box becomes the key passphrase box.
     */
    private fun applyAuthUi() {
        val b = binding ?: return
        val auth = b.etAuth.text?.toString().orEmpty()
        val isKey = auth == "Key"
        b.tilPassword.visibility = if (auth == "None") View.GONE else View.VISIBLE
        b.tilPassword.hint = if (isKey) "Key passphrase (empty if unencrypted)" else getString(R.string.password)
        b.rowKey.visibility = if (isKey) View.VISIBLE else View.GONE
        b.keyNote.visibility = if (isKey) View.VISIBLE else View.GONE
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private fun importKey(uri: Uri) {
        val ctx = requireContext().applicationContext
        val act = activity ?: return
        Thread {
            var error: String? = null
            var cancelled = false
            var imported: java.io.File? = null
            var storedPass = ""
            try {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null || bytes.isEmpty()) {
                    error = "Could not read the selected file"
                } else if (KeyFormat.isOpenSshFormat(bytes)) {
                    // Native format for sshj. Plain files load without a passphrase.
                    if (probeKey(ctx, bytes, null)) {
                        imported = writeKey(ctx, uri, bytes)
                    } else {
                        val pass = SessionManager.prompter?.askPassword("Key passphrase")
                        when {
                            pass == null -> cancelled = true
                            probeKey(ctx, bytes, pass) -> {
                                storedPass = pass
                                imported = writeKey(ctx, uri, bytes)
                            }
                            else -> error = "Cannot parse private key file (wrong passphrase?)"
                        }
                    }
                } else {
                    // PEM / DER input: convert to plain OpenSSH once, so Ed25519 and friends all
                    // become first-class and the passphrase never needs storing.
                    var converted = KeyFormat.toOpenSshPlain(bytes, null)
                    if (converted == null) {
                        val pass = SessionManager.prompter?.askPassword("Key passphrase")
                        if (pass == null) cancelled = true
                        else converted = KeyFormat.toOpenSshPlain(bytes, pass)
                    }
                    if (converted == null) {
                        if (!cancelled) error = "Cannot parse private key file (unsupported format)"
                    } else if (!probeKey(ctx, converted, null)) {
                        error = "Cannot parse private key file"
                    } else {
                        imported = writeKey(ctx, uri, converted)
                    }
                }
            } catch (t: Throwable) {
                error = "Could not import key: ${t.message ?: t.javaClass.simpleName}"
            }
            val finalError = error
            val file = imported
            act.runOnUiThread {
                when {
                    finalError != null ->
                        Toast.makeText(act, finalError, Toast.LENGTH_LONG).show()
                    cancelled ->
                        Toast.makeText(act, "Key import cancelled", Toast.LENGTH_SHORT).show()
                    file != null -> {
                        keyPath = file.absolutePath
                        keyPass = storedPass
                        binding?.etKey?.setText(file.absolutePath)
                        binding?.etAuth?.setText("Key", false)
                        binding?.etPassword?.setText(storedPass)
                        applyAuthUi()
                        Toast.makeText(act, "Imported ${KeyFormat.algorithmLabel(file.readBytes())} key", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun pickFromKeychain() {
        val b = binding ?: return
        val entries = KeychainStore.all()
        if (entries.isEmpty()) {
            Toast.makeText(requireContext(), "Keychain empty", Toast.LENGTH_SHORT).show()
            return
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.keychain)
            .setItems(entries.map {
                if (it.kind == "key") "key  ${it.name}" else "password  ${it.user.orEmpty()}@${it.name}"
            }.toTypedArray()) { _, which ->
                val e = entries[which]
                if (e.kind == "key") {
                    keyPath = e.path
                    b.etKey.setText(e.path.orEmpty())
                    b.etAuth.setText("Key", false)
                    applyAuthUi()
                } else {
                    b.etUser.setText(e.user.orEmpty())
                    b.etPassword.setText(e.pass.orEmpty())
                    b.etAuth.setText("Password", false)
                    applyAuthUi()
                }
            }
            .show()
    }

    private fun writeKey(ctx: android.content.Context, uri: Uri, data: ByteArray): java.io.File {
        val dir = java.io.File(ctx.filesDir, "keys").apply { mkdirs() }
        val docName = uri.lastPathSegment?.substringAfterLast('/') ?: "key"
        val safe = docName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = java.io.File(dir, "${System.currentTimeMillis()}_$safe")
        target.writeBytes(data)
        return target
    }

    /** sshj itself must accept the file, otherwise auth would fail later with a stranger error. */
    private fun probeKey(ctx: android.content.Context, data: ByteArray, pass: String?): Boolean {
        val tmp = java.io.File(ctx.cacheDir, "key_probe").apply { delete() }
        try {
            tmp.writeBytes(data)
            val client = SSHClient(SshCrypto.newConfig())
            try {
                if (pass != null) client.loadKeys(tmp.absolutePath, pass) else client.loadKeys(tmp.absolutePath)
                return true
            } finally {
                try { client.close() } catch (t: Throwable) { }
            }
        } catch (t: Throwable) {
            return false
        } finally {
            tmp.delete()
        }
    }

    private fun authLabel(auth: String): String = when (auth) {
        HostConfig.AUTH_PASSWORD -> "Password"
        HostConfig.AUTH_KEY -> "Key"
        else -> "None"
    }

    private fun save() {
        val b = binding ?: return
        val hostAddr = b.etHost.text?.toString()?.trim().orEmpty()
        if (hostAddr.isEmpty()) {
            b.etHost.error = "Required"
            return
        }
        val name = b.etName.text?.toString()?.trim().orEmpty()
        val port = b.etPort.text?.toString()?.toIntOrNull() ?: 22
        var user = b.etUser.text?.toString()?.trim().orEmpty()
        if (user.isEmpty()) user = System.getenv("USER") ?: "root"
        val auth = when (b.etAuth.text?.toString()?.substringBefore(' ')) {
            "Password" -> HostConfig.AUTH_PASSWORD
            "Key" -> HostConfig.AUTH_KEY
            else -> HostConfig.AUTH_NONE
        }
        val pass = b.etPassword.text?.toString().orEmpty()
        val key = keyPath

        if (auth == HostConfig.AUTH_KEY && key == null) {
            Toast.makeText(requireContext(), "Import a private key first", Toast.LENGTH_SHORT).show()
            return
        }

        val keyPassValue = if (auth == HostConfig.AUTH_KEY) pass else ""
        val macValue = b.etMac.text?.toString()?.trim().orEmpty()
        val existing = editing
        val h = if (existing != null) {
            existing.name = name.ifEmpty { hostAddr }
            existing.host = hostAddr
            existing.port = port
            existing.user = user
            existing.auth = auth
            if (auth == HostConfig.AUTH_KEY) existing.password = existing.password else existing.password = pass.ifEmpty { null }
            existing.keyPath = if (auth == HostConfig.AUTH_KEY) key else null
            existing.keyPass = keyPassValue
            existing.mac = macValue
            existing
        } else {
            HostConfig(
                name = name.ifEmpty { hostAddr },
                host = hostAddr,
                port = port,
                user = user,
                auth = auth,
                password = if (auth == HostConfig.AUTH_KEY) null else pass.ifEmpty { null },
                keyPath = if (auth == HostConfig.AUTH_KEY) key else null,
                keyPass = keyPassValue,
                mac = macValue
            )
        }
        HostRepository.upsert(h)
        (activity as? MainActivity)?.refreshHostsList()
        dismiss()
    }

    companion object {
        private const val ARG_HOST_ID = "host_id"

        fun show(fm: FragmentManager, hostId: String?) {
            val f = HostEditDialogFragment()
            if (hostId != null) {
                f.arguments = Bundle().apply { putString(ARG_HOST_ID, hostId) }
            }
            f.show(fm, "host_edit")
        }
    }
}
