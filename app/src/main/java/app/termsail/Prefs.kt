package app.termsail

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences("termsail", Context.MODE_PRIVATE)
        // One-time migration: a stray legacy "light" value painted light-scheme text
        // (fg #232734, dark blue-gray) over the dark app chrome, which read as "busted
        // colors". Dark is the shipped intent; Light stays selectable in Settings and now
        // renders as a matched pair because the view paints its own background.
        if (!sp.getBoolean("palette_migrated_v2", false) && sp.getString("palette", null) == "light") {
            sp.edit().putString("palette", "dark").putBoolean("palette_migrated_v2", true).apply()
        }
    }

    var autofitCols: Int
        get() = sp.getInt("autofit_cols", 80)
        set(v) { sp.edit().putInt("autofit_cols", v).apply() }

    var lastTab: Int
        get() = sp.getInt("last_tab", 0)
        set(v) { sp.edit().putInt("last_tab", v).apply() }

    var sortAsc: Boolean
        get() = sp.getBoolean("sort_asc", true)
        set(v) { sp.edit().putBoolean("sort_asc", v).apply() }

    /** "system" or "source" */
    var font: String
        get() = sp.getString("font", "system") ?: "system"
        set(v) { sp.edit().putString("font", v).apply() }

    var fontSize: Int
        get() = sp.getInt("font_size", 14)
        set(v) { sp.edit().putInt("font_size", v).apply() }

    /** "dark", "light", "dracula" */
    var palette: String
        get() = sp.getString("palette", "dark") ?: "dark"
        set(v) { sp.edit().putString("palette", v).apply() }

    var termType: String
        get() = sp.getString("term_type", "xterm-256color") ?: "xterm-256color"
        set(v) { sp.edit().putString("term_type", v).apply() }

    var scrollback: Int
        get() = sp.getInt("scrollback", 1000)
        set(v) {
            // Transcript length is fixed when a session's emulator is created; this
            // applies to connections opened from now on.
            sp.edit().putInt("scrollback", v).apply()
        }

    var bellVibrate: Boolean
        get() = sp.getBoolean("bell_vibrate", true)
        set(v) { sp.edit().putBoolean("bell_vibrate", v).apply() }

    var bellSound: Boolean
        get() = sp.getBoolean("bell_sound", false)
        set(v) { sp.edit().putBoolean("bell_sound", v).apply() }

    var hotkeysEnabled: Boolean
        get() = sp.getBoolean("hotkeys", true)
        set(v) { sp.edit().putBoolean("hotkeys", v).apply() }

    var hotkeysOrder: String
        get() = sp.getString("hotkeys_order", DEF_HOTKEYS) ?: DEF_HOTKEYS
        set(v) { sp.edit().putString("hotkeys_order", v).apply() }

    /** Termius-style "Recent connections": newest first, capped at 10, deduped by user@host:port. */
    fun recents(): List<org.json.JSONObject> {
        val raw = sp.getString("recents", "[]") ?: "[]"
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }.getOrDefault(emptyList())
    }

    fun addRecent(h: HostConfig) {
        val older = org.json.JSONArray()
        for (r in recents()) {
            if (r.optString("host") == h.host && r.optInt("port") == h.port &&
                r.optString("user") == h.user) continue
            if (older.length() >= 9) break
            older.put(r)
        }
        val entry = org.json.JSONObject()
            .put("name", h.name).put("host", h.host).put("port", h.port).put("user", h.user)
        val out = org.json.JSONArray().put(entry)
        for (i in 0 until older.length()) out.put(older.get(i))
        sp.edit().putString("recents", out.toString()).apply()
    }

    fun hasKnownKey(host: String, port: Int, fp: String): Boolean =
        sp.getStringSet("known_keys", emptySet())?.contains("$host:$port|$fp") == true

    fun addKnownKey(host: String, port: Int, fp: String) {
        val set = HashSet(sp.getStringSet("known_keys", emptySet()) ?: emptySet())
        set.add("$host:$port|$fp")
        sp.edit().putStringSet("known_keys", set).apply()
    }

    const val DEF_HOTKEYS = "ctrl,esc,tab,copy,paste,ctrlc,ctrld,left,right,up,down,kbd"
}
