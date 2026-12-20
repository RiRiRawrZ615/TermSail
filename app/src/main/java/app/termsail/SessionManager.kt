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

    private val sessions = ArrayList<SshSession>()
    private val listeners = ArrayList<Listener>()
    private var idCounter = 1L
    private val mainHandler = Handler(Looper.getMainLooper())

    var prompter: Prompter? = null

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    fun openHost(h: HostConfig): SshSession {
        Prefs.addRecent(h)
        // Count a connect only when no session for this host is already connecting or
        // connected: a double tap or a second entry path into the same host is a
        // re-focus, not a new connect (RiRi saw 2 for 1 on 0.8.0).
        val alreadyActive = synchronized(sessions) {
            sessions.any { it.host.id == h.id &&
                    (it.state == SshSession.State.CONNECTING || it.state == SshSession.State.CONNECTED) }
        }
        if (!alreadyActive && HostRepository.byId(h.id) != null) {
            h.connectCount++
            HostRepository.upsert(h)
        }
        val s = SshSession(idCounter++, h)
        synchronized(sessions) { sessions.add(s) }
        s.start()
        TermSailService.ensure(appContext)
        notifyChanged()
        return s
    }

    fun all(): List<SshSession> = synchronized(sessions) { ArrayList(sessions) }

    fun activeCountForHost(hostId: String): Int = synchronized(sessions) {
        sessions.count { it.host.id == hostId && (it.state == SshSession.State.CONNECTING || it.state == SshSession.State.CONNECTED) }
    }

    fun close(s: SshSession) {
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
