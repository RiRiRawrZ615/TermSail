package app.termsail

import android.content.Context
import org.json.JSONArray
import java.io.File

object HostRepository {
    private lateinit var file: File
    private val hosts = ArrayList<HostConfig>()

    fun init(ctx: Context) {
        file = File(ctx.applicationContext.filesDir, "hosts.json")
        load()
    }

    fun all(): List<HostConfig> = synchronized(hosts) { ArrayList(hosts) }

    fun byId(id: String): HostConfig? = synchronized(hosts) { hosts.firstOrNull { it.id == id } }

    fun upsert(h: HostConfig) {
        synchronized(hosts) {
            val idx = hosts.indexOfFirst { it.id == h.id }
            if (idx >= 0) hosts[idx] = h else hosts.add(h)
            save()
        }
    }

    fun delete(id: String) {
        synchronized(hosts) {
            hosts.removeAll { it.id == id }
            save()
        }
    }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            synchronized(hosts) {
                hosts.clear()
                for (i in 0 until arr.length()) hosts.add(HostConfig.fromJson(arr.getJSONObject(i)))
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        hosts.forEach { arr.put(it.toJson()) }
        file.writeText(arr.toString())
    }
}
