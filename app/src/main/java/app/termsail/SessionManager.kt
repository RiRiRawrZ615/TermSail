package app.termsail

import android.content.Context
import android.os.Handler
import android.os.Looper

interface Prompter {
    fun confirmHost(host: String, port: Int, fingerprint: String): Boolean
    fun askPassword(label: String): String?
}

object SessionManager {

    interface Listener {
        fun onSessionsChanged() {}
    }

    lateinit var appContext: Context
        private set

    private val sessions = ArrayList<TermSession>()
    private val listeners = ArrayList<Listener>()
    private var idCounter = 1L
    private val mainHandler = Handler(Looper.getMainLooper())

    var prompter: Prompter? = null

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    fun openHost(h: HostConfig): TermSession {
        Prefs.addRecent(h)
        val s = SshSession(idCounter++, h)
        synchronized(sessions) { sessions.add(s) }
        s.start()
        TermSailService.ensure(appContext)
        notifyChanged()
        return s
    }

    /** The saved-local session id; one live local shell at a time, reused. */
    const val LOCAL_HOST_ID = "termsail-local"

    /** Open (or reuse) the on-device local shell session. No recents entry:
     *  recents are ssh quick-connections, and the Local row is a fixed slot. */
    fun openLocal(): TermSession {
        synchronized(sessions) {
            val existing = sessions.firstOrNull {
                it.host.id == LOCAL_HOST_ID &&
                    (it.state == SessionState.CONNECTING || it.state == SessionState.CONNECTED)
            }
            if (existing != null) return existing
        }
        val h = HostConfig(id = LOCAL_HOST_ID, name = "Local", host = "local", user = "", port = 0)
        val s = LocalSession(idCounter++, h)
        synchronized(sessions) { sessions.add(s) }
        s.start()
        TermSailService.ensure(appContext)
        notifyChanged()
        return s
    }

    fun all(): List<TermSession> = synchronized(sessions) { ArrayList(sessions) }

    fun activeCountForHost(hostId: String): Int = synchronized(sessions) {
        sessions.count { it.host.id == hostId && (it.state == SessionState.CONNECTING || it.state == SessionState.CONNECTED) }
    }

    fun close(s: TermSession) {
        synchronized(sessions) { sessions.remove(s) }
        s.closeQuietly()
        notifyChanged()
    }

    fun closeAll() {
        val list = all()
        synchronized(sessions) { sessions.clear() }
        list.forEach { it.closeQuietly() }
        notifyChanged()
    }

    fun refreshTerminalStyles() {
        all().forEach { s ->
            mainHandler.post {
                (s.termHost.viewRef as? com.termux.view.TerminalView)?.let { TermPalette.apply(it) }
            }
        }
    }

    fun addListener(l: Listener) {
        synchronized(listeners) { listeners.add(l) }
    }

    fun removeListener(l: Listener) {
        synchronized(listeners) { listeners.remove(l) }
    }

    fun notifyChanged() {
        mainHandler.post {
            val snapshot = synchronized(listeners) { ArrayList(listeners) }
            snapshot.forEach { it.onSessionsChanged() }
        }
    }
}
