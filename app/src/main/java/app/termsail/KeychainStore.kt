package app.termsail

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local keychain, Termius-parity with no account: password entries live in plain
 * JSON in the app-private dir (the platform encrypts at rest), and private keys are
 * indexed LIVE from filesDir/keys so the host dialog's validated imports appear here
 * without a second copy of every key. Everything is readable on disk on purpose:
 * the vault belongs to the user, in formats they can inspect and export.
 */
object KeychainStore {

    data class Entry(
        val id: String,
        val kind: String, // "key" | "password"
        val name: String,
        val user: String?,
        val pass: String?,
        val path: String?
    )

    private lateinit var appCtx: Context
    private lateinit var file: File
    private val passwords = ArrayList<Entry>()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        file = File(appCtx.filesDir, "keychain.json")
        load()
    }

    private fun keyDir(): File = File(appCtx.filesDir, "keys").apply { mkdirs() }

    fun all(): List<Entry> {
        val keys = keyDir().listFiles()?.sortedBy { it.name }?.map {
            Entry(it.name, "key", it.name, null, null, it.absolutePath)
        } ?: emptyList()
        return synchronized(passwords) { ArrayList(passwords) } + keys
    }

    fun keyCount(): Int = keyDir().listFiles()?.size ?: 0

    fun passwordCount(): Int = synchronized(passwords) { passwords.size }

    fun addPassword(name: String, user: String, pass: String) {
        synchronized(passwords) {
            passwords.add(Entry(UUID.randomUUID().toString(), "password", name, user, pass, null))
            save()
        }
    }

    /** Deletes a password entry by id, or a key file by file name. */
    fun delete(id: String) {
        synchronized(passwords) {
            val idx = passwords.indexOfFirst { it.id == id }
            if (idx >= 0) {
                passwords.removeAt(idx)
                save()
                return
            }
        }
        keyDir().listFiles()?.firstOrNull { it.name == id }?.delete()
    }

    fun keyPathFor(id: String): String? = keyDir().listFiles()?.firstOrNull { it.name == id }?.absolutePath

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            synchronized(passwords) {
                passwords.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    passwords.add(
                        Entry(
                            o.optString("id", UUID.randomUUID().toString()),
                            "password",
                            o.optString("name"),
                            o.optString("user"),
                            o.optString("pass"),
                            null
                        )
                    )
                }
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        passwords.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("user", it.user)
                    .put("pass", it.pass)
            )
        }
        file.writeText(arr.toString())
    }
}