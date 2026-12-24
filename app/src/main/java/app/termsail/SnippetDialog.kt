package app.termsail

import android.widget.EditText
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.UUID

/**
 * Snippet picker and manager. Picking a snippet writes its body straight into the
 * live session (no auto-enter: the user decides when to run it). Managing offers
 * add/edit/delete over the same plain-JSON store.
 */
object SnippetDialog {

    fun insert(fragment: Fragment, session: TermSession) {
        val list = SnippetStore.all()
        val builder = MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.snippets)
        if (list.isEmpty()) {
            builder.setMessage(R.string.no_snippets_yet)
        } else {
            builder.setItems(list.map { it.name }.toTypedArray()) { _, which ->
                session.termHost.write(list[which].body)
            }
        }
        builder.setNeutralButton(R.string.manage_snippets) { _, _ -> manage(fragment) }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    fun manage(fragment: Fragment) {
        val list = SnippetStore.all()
        MaterialAlertDialogBuilder(fragment.requireContext())
            .setTitle(R.string.manage_snippets)
            .setItems(list.map { "${it.name}  -  ${it.body.take(48)}" }.toTypedArray()) { _, which ->
                edit(fragment, list[which])
            }
            .setNeutralButton(R.string.add_snippet) { _, _ -> edit(fragment, null) }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun edit(fragment: Fragment, existing: SnippetStore.Snippet?) {
        val ctx = fragment.requireContext()
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad, pad, 0)
        val nameField = EditText(ctx)
        nameField.hint = "Name"
        nameField.setText(existing?.name.orEmpty())
        val bodyField = EditText(ctx)
        bodyField.hint = "Command body"
        bodyField.setText(existing?.body.orEmpty())
        box.addView(nameField)
        box.addView(bodyField)
        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) R.string.add_snippet else R.string.edit_snippet)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
        if (existing != null) {
            builder.setNeutralButton(R.string.delete) { _, _ ->
                SnippetStore.delete(existing.id)
                fragment.requireActivity().runOnUiThread { manage(fragment) }
            }
        }
        builder.setPositiveButton(R.string.save) { _, _ ->
            val name = nameField.text.toString().trim()
            val body = bodyField.text.toString()
            if (name.isNotEmpty() && body.isNotEmpty()) {
                SnippetStore.upsert(
                    SnippetStore.Snippet(existing?.id ?: UUID.randomUUID().toString(), name, body)
                )
            }
        }.show()
    }
}