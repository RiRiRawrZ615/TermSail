package app.termsail

import com.termux.terminal.SshTermHost

enum class SessionState { IDLE, CONNECTING, CONNECTED, FAILED, CLOSED }

/**
 * Common session surface shared by SshSession (remote SSH) and LocalSession
 * (the on-device shell behind the Connections page "Local" row), so
 * SessionManager, SessionFragment and the connection page can treat both
 * identically. Introduced 2026-12-24 when the Local row got wired in; the
 * terminal emulation and view wiring are unchanged for both kinds.
 */
interface TermSession {
    val id: Long
    val host: HostConfig
    val termHost: SshTermHost
    val state: SessionState
    val lastError: String?
    val title: String
    val altScreenActive: Boolean
    var altListener: ((Boolean) -> Unit)?

    /** True once a whiptail/newt dialog has been detected in this session's stream.
     *  Sessions with this set keep fit-size font for their whole life: static-draw
     *  TUIs (whiptail dialogs and other newt programs) position their box once, at
     *  whatever width the terminal had at draw time, so a mid-session resize
     *  mis-centers the first frame for that dialog's life. Pinning from detection
     *  onward makes every later dialog draw at the fitted geometry. Default false;
     *  SshSession overrides. (2026-12-27) */
    val tuiFontPinned: Boolean get() = false
    fun attachView(v: android.view.View?)
    fun start()
    fun closeQuietly()
    fun write(bytes: ByteArray)
    fun writeUtf8(s: String)
}
