package app.termsail

import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Keychain manager: lists indexed private keys and stored passwords, offers add-password
 * (the neutral button) and per-entry actions (copy path / delete for keys, delete for
 * passwords). Keys enter the keychain through the host dialog's validated SAF import;
 * this screen unifies visibility and the password store.
 */
object KeychainDialog {

    fun manage(fragment: Fragment) {
        val entries = KeychainStore.all()
        val rows = ArrayList<String>()
        rows.add("+ ${fragment.getString(R.string.add_password)}")
        for (e in entries) {
            rows.add(
                if (e.kind == "key") "key  ${e.name}"
                else "password  ${e.user.orEmpty()}@${e.name}"
            )
        }
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.keychain)
            .setItems(rows.toTypedArray()) { _, which ->
                if (which == 0) {
                    addPassword(fragment)
                } else {
                    action(fragment, entries[which - 1])
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun action(fragment: Fragment, e: KeychainStore.Entry) {
        val ctx = fragment.requireContext()
        val items = if (e.kind == "key") {
            arrayOf(ctx.getString(R.string.copy_path), ctx.getString(R.string.delete_file))
        } else {
            arrayOf(ctx.getString(R.string.delete_file))
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(e.name)
            .setItems(items) { _, which ->
                if (e.kind == "key" && which == 0) {
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("keychain", e.path.orEmpty())
                    )
                    Toast.makeText(ctx, R.string.copied_path, Toast.LENGTH_SHORT).show()
                } else {
                    KeychainStore.delete(e.id)
                    manage(fragment)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addPassword(fragment: Fragment) {
        val ctx = fragment.requireContext()
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad, pad, 0)
        val nameField = EditText(ctx)
        nameField.hint = "Name"
        val userField = EditText(ctx)
        userField.hint = "Username"
        val passField = EditText(ctx)
        passField.hint = "Password"
        box.addView(nameField)
        box.addView(userField)
        box.addView(passField)
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.add_password)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = nameField.text.toString().trim()
                val pass = passField.text.toString()
                if (name.isNotEmpty() && pass.isNotEmpty()) {
                    KeychainStore.addPassword(name, userField.text.toString().trim(), pass)
                    manage(fragment)
                }
            }
            .show()
    }
}