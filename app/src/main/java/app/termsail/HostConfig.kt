package app.termsail

import org.json.JSONObject
import java.util.UUID

data class HostConfig(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var host: String = "",
    var port: Int = 22,
    var user: String = "",
    /** none | password | key */
    var auth: String = AUTH_NONE,
    var password: String? = null,
    var keyPath: String? = null,
    var keyPass: String = "",
    var mac: String = "",
    /** Learned 2026-12-27: a whiptail/newt dialog was detected in a session to
     *  this host. Sessions to flagged hosts start at fit-size font from connect so
     *  static-draw TUIs query the fitted width and center correctly from their
     *  first frame (whiptail locks geometry at startup; see SshTermHost). */
    var tuiPin: Boolean = false
) {
    companion object {
        const val AUTH_NONE = "none"
        const val AUTH_PASSWORD = "password"
        const val AUTH_KEY = "key"

        fun fromJson(o: JSONObject): HostConfig = HostConfig(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            host = o.optString("host"),
            port = o.optInt("port", 22),
            user = o.optString("user"),
            auth = o.optString("auth", AUTH_NONE),
            password = if (o.isNull("password")) null else o.optString("password"),
            keyPath = if (o.isNull("keyPath")) null else o.optString("keyPath"),
            keyPass = o.optString("keyPass", ""),
            mac = o.optString("mac", ""),
            tuiPin = o.optBoolean("tuiPin", false)
        )

        /** Parses "ssh user@host -p 2222", "user@host:2222", or "host". */
        fun parseQuick(raw: String): HostConfig? {
            var text = raw.trim()
            if (text.isEmpty()) return null
            if (text.startsWith("ssh ")) text = text.substring(4)
            val tokens = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
            var port = 22
            var portSet = false
            var user = ""
            var hostPart: String? = null
            val it = tokens.iterator()
            while (it.hasNext()) {
                when (val tok = it.next()) {
                    "-p" -> if (it.hasNext()) {
                        it.next().toIntOrNull()?.let { p -> port = p; portSet = true }
                    }
                    "-i", "-l", "-o", "-e", "-F", "-b", "-c" -> if (it.hasNext()) it.next()
                    else -> if (!tok.startsWith("-") && hostPart == null) hostPart = tok
                }
            }
            var host = hostPart ?: return null
            if (host.contains('@')) {
                user = host.substringBefore('@')
                host = host.substringAfter('@')
            }
            if (host.contains(':')) {
                val parts = host.split(':', limit = 2)
                host = parts[0]
                if (!portSet) parts[1].toIntOrNull()?.let { port = it }
            }
            if (host.isEmpty()) return null
            if (user.isEmpty()) user = System.getenv("USER") ?: "root"
            return HostConfig(
                name = host, host = host, port = port, user = user,
                auth = AUTH_NONE, password = null
            )
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("host", host); put("port", port)
        put("user", user); put("auth", auth)
        put("password", password ?: JSONObject.NULL)
        put("keyPath", keyPath ?: JSONObject.NULL)
        put("keyPass", keyPass)
        put("mac", mac); put("tuiPin", tuiPin)
    }

    fun label(): String = name.ifEmpty { "${user}@${host}" }
}
