package app.termsail

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.fragment.app.Fragment
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import app.termsail.databinding.DialogSliderBinding
import app.termsail.databinding.FragmentSettingsBinding

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rowFont.tvTitle.text = "Font & colours"
        binding.rowFont.root.setOnClickListener { showFontDialog() }

        binding.rowTermType.tvTitle.text = "Terminal type"
        binding.rowTermType.root.setOnClickListener {
            val types = listOf("xterm-256color", "xterm", "vt100", "linux", "ansi")
            showList("Terminal type", types, Prefs.termType) {
                Prefs.termType = it
                SessionManager.notifyChanged()
                refreshSubs()
            }
        }

        binding.rowHotkeys.tvTitle.text = "Hotkeys settings"
        binding.rowHotkeys.root.setOnClickListener {
            val opts = arrayOf<CharSequence>("On", "Off")
            val current = if (Prefs.hotkeysEnabled) 0 else 1
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Hotkeys settings")
                .setSingleChoiceItems(opts, current) { d, which ->
                    Prefs.hotkeysEnabled = which == 0
                    (activity as? MainActivity)?.applyHotkeysInConnections()
                    refreshSubs()
                    d.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        binding.rowKeys.tvTitle.text = "Customize keyboard"
        binding.rowKeys.root.setOnClickListener { showKeysDialog() }

        binding.rowBuffer.tvTitle.text = "Terminal back buffer size"
        binding.rowBuffer.root.setOnClickListener { showSliderDialog() }

        binding.rowBell.tvTitle.text = "Bell settings"
        binding.rowBell.root.setOnClickListener { showBellDialog() }
        binding.rowKeychain.tvTitle.text = "Keychain"
        binding.rowKeychain.root.setOnClickListener { KeychainDialog.manage(this) }
        binding.rowAutofit.tvTitle.text = "TUI auto-fit columns"
        binding.rowHotkeyOrder.tvTitle.text = "Reorder hotkey chips"
        binding.rowHotkeyOrder.root.setOnClickListener { showHotkeyOrderDialog() }
        binding.rowBackup.tvTitle.text = "Backup & restore"
        binding.rowBackup.root.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Backup & restore")
                .setItems(arrayOf("Export config + keys to zip", "Import from zip")) { _, which ->
                    if (which == 0) pickExport.launch("termsail-backup.zip")
                    else pickImport.launch(arrayOf("application/zip", "*/*"))
                }
                .show()
        }
        binding.rowAutofit.root.setOnClickListener {
            val opts = arrayOf("Off", "80 columns", "132 columns")
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.autofit_title)
                .setItems(opts) { _, which ->
                    Prefs.autofitCols = intArrayOf(0, 80, 132)[which]
                    Toast.makeText(requireContext(), "Applies when a session opens or rotates", Toast.LENGTH_SHORT).show()
                    refreshSubs()
                }
                .show()
        }

        binding.rowAbout.tvTitle.text = "TermSail ${BuildConfig.VERSION_NAME}"
        binding.rowAbout.tvSub.visibility = View.VISIBLE
        binding.rowAbout.tvSub.text =
            "MIT licensed · No accounts · No cloud · No analytics"
        binding.rowAbout.root.setOnClickListener { showAboutDialog() }

        refreshSubs()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun refreshSubs() {
        val b = _binding ?: return

        b.rowFont.tvSub.visibility = View.VISIBLE
        b.rowFont.tvSub.text = "${fontName()} · ${Prefs.fontSize} sp · ${paletteName()}"

        b.rowTermType.tvSub.visibility = View.VISIBLE
        b.rowTermType.tvSub.text = Prefs.termType + "  (new connections)"
        b.rowKeychain.tvSub.visibility = View.VISIBLE
        b.rowKeychain.tvSub.text = "${KeychainStore.keyCount()} keys, ${KeychainStore.passwordCount()} passwords"
        b.rowAutofit.tvSub.visibility = View.VISIBLE
        b.rowAutofit.tvSub.text = if (Prefs.autofitCols == 0) "Off" else "${Prefs.autofitCols} columns"
        b.rowHotkeyOrder.tvSub.visibility = View.VISIBLE
        b.rowHotkeyOrder.tvSub.text = Prefs.hotkeysOrder.replace(",", " ")

        b.rowHotkeys.tvSub.visibility = View.VISIBLE
        b.rowHotkeys.tvSub.text = "Use Ctrl  ·  ${if (Prefs.hotkeysEnabled) "On" else "Off"}"

        b.rowKeys.tvSub.visibility = View.VISIBLE
        b.rowKeys.tvSub.text = Prefs.hotkeysOrder

        b.rowBuffer.tvSub.visibility = View.VISIBLE
        b.rowBuffer.tvSub.text = "${Prefs.scrollback} lines"

        b.rowBell.tvSub.visibility = View.VISIBLE
        b.rowBell.tvSub.text = buildString {
            append(if (Prefs.bellVibrate) "Vibration" else "No vibration")
            append(if (Prefs.bellSound) " and Sound" else " and no Sound")
        }
    }

    private fun fontName(): String =
        if (Prefs.font == "source") "Source Code Pro" else "System monospace"

    private fun paletteName(): String = ColorSchemes.forName(Prefs.palette).display

    private fun showFontDialog() {
        val opts = arrayOf("Typeface", "Text size", "Colour palette")
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Font & colours")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> {
                        val fonts = mutableListOf("System monospace")
                        val hasBundled =
                            resources.getIdentifier("source_code_pro", "font", requireContext().packageName) != 0
                        if (hasBundled) fonts.add("Source Code Pro")
                        showList("Typeface", fonts, fontName()) { pick ->
                            Prefs.font = if (pick.startsWith("Source")) "source" else "system"
                            SessionManager.refreshTerminalStyles()
                            refreshSubs()
                        }
                    }
                    1 -> {
                        val sizes = (8..26).map { "$it sp" }
                        showList("Text size", sizes, "${Prefs.fontSize} sp") {
                            Prefs.fontSize = it.removeSuffix(" sp").toInt()
                            SessionManager.refreshTerminalStyles()
                            refreshSubs()
                        }
                    }
                    2 -> {
                        showList("Colour palette", ColorSchemes.SCHEMES.map { it.display }, paletteName()) { pick ->
                            Prefs.palette = ColorSchemes.SCHEMES.first { it.display == pick }.id
                            SessionManager.refreshTerminalStyles()
                            refreshSubs()
                        }
                    }
                }
            }
            .show()
    }

    private fun showList(title: String, items: List<String>, current: String, onPick: (String) -> Unit) {
        val arr = items.toTypedArray()
        val checked = items.indexOf(current)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setSingleChoiceItems(arr, checked) { d, which ->
                onPick(items[which])
                d.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private val pickExport = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> uri?.let { doExport(it) } }

    private val pickImport = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { doImport(it) } }

    /** Zip hosts/snippets/keychain JSON plus the imported key files. The paywalled
     *  feature in Termius; here it is one dialog and plain files on your own disk. */
    private fun doExport(uri: android.net.Uri) {
        val ctx = requireContext().applicationContext
        val act = requireActivity()
        Thread {
            var err: String? = null
            val count = intArrayOf(0)
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { os ->
                    java.util.zip.ZipOutputStream(os).use { z ->
                        val dir = ctx.filesDir
                        for (name in listOf("hosts.json", "snippets.json", "keychain.json")) {
                            val f = java.io.File(dir, name)
                            if (f.exists()) {
                                z.putNextEntry(java.util.zip.ZipEntry(name))
                                f.inputStream().use { it.copyTo(z) }
                                z.closeEntry()
                                count[0]++
                            }
                        }
                        java.io.File(dir, "keys").listFiles()?.forEach { kf ->
                            z.putNextEntry(java.util.zip.ZipEntry("keys/" + kf.name))
                            kf.inputStream().use { it.copyTo(z) }
                            z.closeEntry()
                            count[0]++
                        }
                    }
                }
            }.onFailure { err = it.message }
            act.runOnUiThread {
                Toast.makeText(ctx, err ?: "Exported ${'$'}{count[0]} files", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun doImport(uri: android.net.Uri) {
        val ctx = requireContext().applicationContext
        val act = requireActivity()
        Thread {
            var err: String? = null
            val n = intArrayOf(0)
            runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { ins ->
                    java.util.zip.ZipInputStream(ins).use { z ->
                        while (true) {
                            val e = z.nextEntry ?: break
                            if (e.isDirectory) continue
                            if (e.name.startsWith("/") || e.name.contains("..")) continue
                            val out = java.io.File(ctx.filesDir, e.name)
                            out.parentFile?.mkdirs()
                            out.outputStream().use { z.copyTo(it) }
                            n[0]++
                        }
                    }
                }
            }.onFailure { err = it.message }
            act.runOnUiThread {
                if (err == null) {
                    HostRepository.init(ctx)
                    SnippetStore.init(ctx)
                    KeychainStore.init(ctx)
                    SessionManager.notifyChanged()
                    refreshSubs()
                }
                Toast.makeText(ctx, err ?: "Imported ${'$'}{n[0]} files", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun showHotkeyOrderDialog() {
        val tokens = Prefs.hotkeysOrder.split(',').map { it.trim() }
            .filter { it.isNotEmpty() }.toMutableList()
        val ctx = requireContext()
        val box = android.widget.LinearLayout(ctx)
        box.orientation = android.widget.LinearLayout.VERTICAL
        val pad = (8 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad, pad, pad)

        fun save() {
            Prefs.hotkeysOrder = tokens.joinToString(",")
            SessionManager.notifyChanged()
            (activity as? MainActivity)?.applyHotkeysInConnections()
            refreshSubs()
        }

        fun render() {
            box.removeAllViews()
            for ((i, t) in tokens.withIndex()) {
                val row = android.widget.LinearLayout(ctx)
                row.orientation = android.widget.LinearLayout.HORIZONTAL
                row.gravity = android.view.Gravity.CENTER_VERTICAL
                val label = android.widget.TextView(ctx)
                label.text = t
                label.textSize = 15f
                label.layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                val up = android.widget.Button(ctx)
                up.text = "↑"
                up.isEnabled = i > 0
                up.setOnClickListener {
                    java.util.Collections.swap(tokens, i, i - 1)
                    save(); render()
                }
                val down = android.widget.Button(ctx)
                down.text = "↓"
                down.isEnabled = i < tokens.size - 1
                down.setOnClickListener {
                    java.util.Collections.swap(tokens, i, i + 1)
                    save(); render()
                }
                row.addView(label)
                row.addView(up)
                row.addView(down)
                box.addView(row)
            }
        }

        render()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Reorder hotkey chips")
            .setView(box)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun showKeysDialog() {
        val input = EditText(requireContext())
        input.setText(Prefs.hotkeysOrder)
        input.setSelection(input.text.length)
        val pad = (24 * resources.displayMetrics.density).toInt()
        input.setPadding(pad, pad, pad, 0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Customize keyboard")
            .setMessage("Comma-separated tokens: ctrl, esc, tab, copy, paste, ctrlc, ctrld, tilde, pipe, left, right, up, down, kbd")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) {
                    Prefs.hotkeysOrder = value
                    (activity as? MainActivity)?.applyHotkeysInConnections()
                    refreshSubs()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showSliderDialog() {
        val dialogBinding = DialogSliderBinding.inflate(LayoutInflater.from(requireContext()))
        dialogBinding.seek.max = 99
        dialogBinding.seek.progress = (Prefs.scrollback / 100 - 1).coerceIn(0, 99)
        dialogBinding.tvValue.text = "${Prefs.scrollback} lines"
        dialogBinding.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                dialogBinding.tvValue.text = "${(progress + 1) * 100} lines"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Terminal back buffer size")
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                Prefs.scrollback = (dialogBinding.seek.progress + 1) * 100
                refreshSubs()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showBellDialog() {
        val container = LinearLayout(requireContext())
        container.orientation = LinearLayout.VERTICAL
        val pad = (24 * resources.displayMetrics.density).toInt()
        container.setPadding(pad, pad, pad, 0)
        val vibrate = MaterialSwitch(requireContext())
        vibrate.text = "Vibration"
        vibrate.isChecked = Prefs.bellVibrate
        val sound = MaterialSwitch(requireContext())
        sound.text = "Sound"
        sound.isChecked = Prefs.bellSound
        container.addView(vibrate)
        container.addView(sound)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Bell settings")
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                Prefs.bellVibrate = vibrate.isChecked
                Prefs.bellSound = sound.isChecked
                refreshSubs()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAboutDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("TermSail")
            .setMessage(
                "A free, open-source SSH client for Android.\n\n" +
                    "MIT License (app), OFL (Source Code Pro), Apache 2.0 (sshj, MINA, BouncyCastle, " +
                    "terminal emulation vendored from Termux / jackpal Android-Terminal-Emulator).\n\n" +
                    "No accounts. No telemetry. Host keys are pinned locally."
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
