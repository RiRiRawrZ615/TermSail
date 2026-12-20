package app.termsail

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Saved command snippets (Termius parity), stored as plain JSON next to hosts.json so
 * the data stays inspectable and exportable. Snippet bodies are written straight into
 * the live session's SSH channel when picked.
 */
object SnippetStore {
    data class Snippet(val id: String, val name: String, val body: String)

    private lateinit var file: File
    private val snippets = ArrayList<Snippet>()

    fun init(ctx: Context) {
        file = File(ctx.applicationContext.filesDir, "snippets.json")
        load()
    }

    fun all(): List<Snippet> = synchronized(snippets) { ArrayList(snippets) }

    fun upsert(s: Snippet) {
        synchronized(snippets) {
            val idx = snippets.indexOfFirst { it.id == s.id }
            if (idx >= 0) snippets[idx] = s else snippets.add(s)
            save()
        }
    }

    fun delete(id: String) {
        synchronized(snippets) {
            snippets.removeAll { it.id == id }
            save()
        }
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            synchronized(snippets) {
                snippets.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    snippets.add(
                        Snippet(
                            o.optString("id", UUID.randomUUID().toString()),
                            o.optString("name"),
                            o.optString("body")
                        )
                    )
                }
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        snippets.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("body", it.body))
        }
        file.writeText(arr.toString())
    }
}