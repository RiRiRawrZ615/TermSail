package app.termsail

import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Base64
import android.util.Log
import android.view.View
import com.termux.terminal.SshTermHost
import com.termux.terminal.TerminalSessionClient
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.PTYMode
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.PublicKey

/**
 * One SSH connection: sshj transport on one side, a Termux-derived SshTermHost
 * (terminal emulation) on the other. Remote bytes are queued by the reader thread
 * and appended on the main thread by the host, so the emulator never sees two
 * threads at once.
 */
class SshSession(override val id: Long, override val host: HostConfig) : TermSession, SshTermHost.Remote, TerminalSessionClient {

    override val termHost = SshTermHost(this, this, Prefs.scrollback)

    @Volatile
    override var state = SessionState.IDLE
        private set
    override var lastError: String? = null
        private set

    /** True while a TUI app (btop/htop/vim/less...) holds the alternate screen.
     *  Set by onAltScreenChange from the terminal host's drain loop (main thread). */
    @Volatile
    override var altScreenActive = false
        private set

    @Volatile
    private var tuiFontPinnedFlag = false

    override val tuiFontPinned: Boolean
        get() = tuiFontPinnedFlag

    /** Set by the session view to refit the font on alt-screen transitions. */
    override var altListener: ((Boolean) -> Unit)? = null

    private var client: SSHClient? = null
    private var sshSession: Session? = null
    private var shell: Session.Shell? = null
    private var out: java.io.OutputStream? = null
    private val outLock = Any()
    private var readerThread: Thread? = null
    private var writerThread: Thread? = null
    private val writeQueue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(256)
    private val controlQueue = java.util.concurrent.ArrayBlockingQueue<Runnable>(32)
    private var termCols = 0
    private var termRows = 0
    @Volatile
    private var closedByUser = false
    private var pendingError: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    override val title: String get() = termHost.getTitle()?.takeIf { it.isNotEmpty() } ?: host.name

    override fun attachView(v: View?) {
        Log.i(DIAG_TAG, "attachView " + (v?.javaClass?.simpleName ?: "null"))
        termHost.viewRef = v
    }

    override fun start() {
        if (state != SessionState.IDLE) return
        // Hosts that have ever run a whiptail/newt dialog start pinned at fit
        // size: the PTY advertises the fitted width from connect and static-draw
        // TUIs center correctly from their first frame.
        if (HostRepository.byId(host.id)?.tuiPin == true) tuiFontPinnedFlag = true
        state = SessionState.CONNECTING
        Log.i(TAG, "session $id: start connecting ${host.user}@${host.host}:${host.port} auth=${host.auth}")
        SessionManager.notifyChanged()
        Thread({
            runCatching { connectFlow() }.onFailure { fail(it) }
        }, "ssh-$id").start()
    }

    /**
     * Pin this process's sockets to a Wi-Fi network that can actually reach the host.
     * The phone may hold several networks at once (two Wi-Fi bands plus cellular) and
     * Android's per-uid policy can route an SSH socket out one that black-holes LAN
     * traffic, which shows up as an intermittent connect timeout while ping looks fine.
     * Probes each validated Wi-Fi with a short TCP connect and keeps the first that
     * answers; falls back to the default route when none do.
     */
    private fun bindNetworkForHost() {
        val cm = SessionManager.appContext.getSystemService(ConnectivityManager::class.java)
        if (cm == null) return
        val all = runCatching { cm.allNetworks ?: emptyArray() }.getOrDefault(emptyArray<Network>())
        val tried = ArrayList<String>()
        for (n in all) {
            val caps = runCatching { cm.getNetworkCapabilities(n) }.getOrNull() ?: continue
            val isWifi = runCatching {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.getOrDefault(false)
            if (!isWifi) continue
            runCatching { cm.bindProcessToNetwork(n) }
            val ok = runCatching {
                Socket().use { s -> s.connect(InetSocketAddress(host.host, host.port), 2500); true }
            }.getOrDefault(false)
            tried.add("$n=$ok")
            Log.i(TAG, "network probe $n -> $ok")
            if (ok) return
        }
        runCatching { cm.bindProcessToNetwork(null) }
        Log.w(TAG, "no wifi network reached ${host.host}:${host.port}, tried $tried; using default route")
    }

    private fun connectFlow() {
        bindNetworkForHost()
        val c = SSHClient(SshCrypto.newConfig())
        client = c
        // sshj's setConnectTimeout takes MILLISECONDS, not seconds: passing 8 meant an
        // 8ms budget, so any connect slower than ARP/Wi-Fi wake died as "Connection
        // timed out" (verified on-device 2026-12-09: socket failed "after 8ms").
        c.setConnectTimeout(8_000)
        c.addHostKeyVerifier(verifier)
        c.connect(host.host, host.port)
        authenticate(c)
        val ses = c.startSession()
        sshSession = ses
        val cols = if (termCols > 0) termCols else 80
        val rows = if (termRows > 0) termRows else 24
        ses.allocatePTY(Prefs.termType, cols, rows, 0, 0, HashMap<PTYMode, Int>())
        val sh = ses.startShell()
        shell = sh
        out = sh.getOutputStream()
        state = SessionState.CONNECTED
        lastError = null
        Log.i(TAG, "session $id: CONNECTED, shell started ($cols x $rows)")
        SessionManager.notifyChanged()
        readerThread = Thread({ readerLoop(sh) }, "ssh-io-$id").also { it.start() }
        writerThread = Thread({ writerLoop() }, "ssh-writer-$id").also { it.start() }
        discoverMac()
    }

    private fun authenticate(c: SSHClient) {
        if (host.auth == HostConfig.AUTH_KEY) {
            val path = host.keyPath
            if (path.isNullOrEmpty()) throw IllegalStateException("No private key selected")
            val provider = runCatching {
                if (host.keyPass.isNotEmpty()) c.loadKeys(path, host.keyPass) else c.loadKeys(path)
            }.getOrElse {
                throw IllegalStateException("Cannot load key (unsupported format or wrong passphrase)")
            }
            if (!runCatching { c.authPublickey(host.user, provider) }.isSuccess) {
                throw IllegalStateException("Public key authentication failed")
            }
            return
        }

        // No explicit key configured: follow the server instead of guessing. Try the
        // "none" method, then every key we know about (this host's first, then other
        // saved hosts'), and only prompt for a password when all of those are refused.
        // A fresh tab on a publickey-only machine used to jump straight to the prompt.
        if (host.auth != HostConfig.AUTH_PASSWORD) {
            if (runCatching { c.auth(host.user, AuthNone()) }.isSuccess) {
                Log.i(TAG, "session $id: auth method=none accepted")
                return
            }
            for (path in candidateKeyPaths()) {
                val pass = if (path == host.keyPath) host.keyPass else ""
                val provider = runCatching {
                    if (pass.isNotEmpty()) c.loadKeys(path, pass) else c.loadKeys(path)
                }.getOrNull() ?: continue
                if (runCatching { c.authPublickey(host.user, provider) }.isSuccess) {
                    Log.i(TAG, "session $id: auth method=publickey via $path")
                    return
                }
            }
        }

        val saved = host.password
        if (host.auth == HostConfig.AUTH_NONE && saved == null) {
            // try an empty password first (works on PermitEmptyPasswords servers)
            if (runCatching { c.authPassword(host.user, "") }.isSuccess) return
        }
        if (saved != null) {
            if (runCatching { c.authPassword(host.user, saved) }.isSuccess) return
        }
        val entered = SessionManager.prompter?.askPassword("${host.user}@${host.host}")
            ?: throw IllegalStateException("Authentication required")
        if (!runCatching { c.authPassword(host.user, entered) }.isSuccess) {
            throw IllegalStateException("Authentication failed")
        }
        if (HostRepository.byId(host.id) != null) {
            host.password = entered
            HostRepository.upsert(host)
        }
    }

    /** This host's key first, then keys configured on other saved hosts. */
    private fun candidateKeyPaths(): List<String> {
        val paths = LinkedHashSet<String>()
        host.keyPath?.takeIf { it.isNotEmpty() }?.let { paths.add(it) }
        for (h in HostRepository.all()) h.keyPath?.takeIf { it.isNotEmpty() }?.let { paths.add(it) }
        return paths.toList()
    }

    private val verifier = object : HostKeyVerifier {
        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val fp = "SHA256:" + Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(key.encoded),
                Base64.NO_WRAP
            )
            if (Prefs.hasKnownKey(hostname, port, fp)) return true
            val ok = SessionManager.prompter?.confirmHost(hostname, port, fp) ?: false
            if (ok) Prefs.addKnownKey(hostname, port, fp)
            return ok
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> {
            return ArrayList()
        }
    }

    private fun readerLoop(sh: Session.Shell) {
        var reason = "Connection closed"
        try {
            val ins = sh.getInputStream()
            val arr = ByteArray(16384)
            while (!closedByUser) {
                val n = ins.read(arr)
                if (n < 0) break
                if (n == 0) continue
                Log.i(DIAG_TAG, "reader <- $n bytes from channel")
                termHost.appendFromRemote(arr, 0, n)
            }
        } catch (e: Exception) {
            if (closedByUser) return
            reason = friendly(e)
        }
        if (state == SessionState.CLOSED) return
        state = SessionState.FAILED
        lastError = reason
        Log.w(TAG, "session $id: reader ended: $reason")
        reportError(reason)
        SessionManager.notifyChanged()
    }

    private fun friendly(e: Throwable): String = when (e) {
        is SocketTimeoutException -> "Connection timed out"
        is ConnectException -> "Could not connect: ${e.message ?: host.host}"
        is java.io.EOFException -> "Connection closed by peer"
        is net.schmizz.sshj.userauth.UserAuthException -> "Authentication failed"
        is net.schmizz.sshj.transport.TransportException -> "Protocol error: ${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun fail(e: Throwable) {
        if (closedByUser) return
        lastError = friendly(e)
        state = SessionState.FAILED
        Log.w(TAG, "session $id: connect failed: $lastError", e)
        reportError(lastError!!)
        SessionManager.notifyChanged()
    }

    /** Errors are only paintable once the emulator exists (created by the view's first
     *  updateSize). Before that they are held and flushed when the emulator appears. */
    private fun reportError(reason: String) {
        mainHandler.post {
            val em = termHost.mEmulator
            if (em != null) {
                val bytes = ("\r\n\u001b[31m[$reason]\u001b[0m\r\n").toByteArray(Charsets.UTF_8)
                em.append(bytes, bytes.size)
                termHost.viewRef?.postInvalidateOnAnimation()
            } else {
                pendingError = reason
            }
        }
    }

    /**
     * Enqueue host-bound bytes. The writer thread owns the socket: Android delivers
     * IME callbacks on the main thread and StrictMode throws NetworkOnMainThread
     * Exception on any socket write there, which also corrupted sshj's channel
     * buffer (proven on device 2026-12-20 01:17: NetworkOnMainThreadException
     * then ArrayIndexOutOfBoundsException on every keystroke).
     */
    override fun write(bytes: ByteArray) {
        if (!writeQueue.offer(bytes)) Log.w(DIAG_TAG, "write queue FULL, dropped ${bytes.size} bytes")
    }

    private fun writerLoop() {
        try {
            while (!closedByUser) {
                val b = writeQueue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (b != null) {
                    val o = out ?: return
                    o.write(b); o.flush()
                    Log.i(DIAG_TAG, "writer -> socket ${b.size} bytes")
                }
                while (true) {
                    val ctl = controlQueue.poll() ?: break
                    try { ctl.run() } catch (e: Exception) {
                        Log.w(DIAG_TAG, "control failed: " + e.javaClass.simpleName)
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (!closedByUser) Log.e(DIAG_TAG, "writer died: " + e.javaClass.simpleName + ": " + e.message, e)
        }
    }

    override fun writeUtf8(s: String) = write(s.toByteArray(Charsets.UTF_8))

    // ------------------------------------------------------------------ SshTermHost.Remote

    override fun writeRemote(data: ByteArray, offset: Int, count: Int) {
        if (offset == 0 && count == data.size) write(data)
        else write(data.copyOfRange(offset, offset + count))
    }

    override fun onAltScreenChange(active: Boolean) {
        altScreenActive = active
        Log.i(TAG, "session $id: alt screen -> $active")
        altListener?.invoke(active)
    }

    override fun onNewtDetected() {
        tuiFontPinnedFlag = true
        Log.i(TAG, "session $id: whiptail/newt detected, font pinned for session")
        // Learn the host: from now on, sessions to it start pre-sized so whiptail
        // and friends center correctly from their FIRST frame (the learning
        // session itself keeps its one mis-centered dialog; a frame drawn before
        // the resize existed cannot be repaired afterwards).
        val h = HostRepository.byId(host.id)
        if (h != null && !h.tuiPin) {
            h.tuiPin = true
            HostRepository.upsert(h)
            Log.i(TAG, "session $id: host ${host.id} flagged tuiPin")
        }
    }

    override fun resizeRemote(columns: Int, rows: Int) {
        termCols = columns
        termRows = rows
        if (state == SessionState.CONNECTED) {
            controlQueue.offer(Runnable {
                Log.i(DIAG_TAG, "pty resize -> ${columns}x$rows")
                runCatching { shell?.changeWindowDimensions(columns, rows, 0, 0) }
                    .onFailure { Log.w(DIAG_TAG, "pty resize failed: " + it.javaClass.simpleName) }
            })
        }
        // Flush an error held from before the emulator existed.
        val pending = pendingError
        if (pending != null && termHost.mEmulator != null) {
            pendingError = null
            val bytes = ("\r\n\u001b[31m[$pending]\u001b[0m\r\n").toByteArray(Charsets.UTF_8)
            termHost.mEmulator.append(bytes, bytes.size)
            termHost.viewRef?.postInvalidateOnAnimation()
        }
    }

    // ------------------------------------------------------------------ TerminalSessionClient

    override fun onTextChanged(changedSession: SshTermHost) {
        Log.i(DIAG_TAG, "onTextChanged -> post invalidate, viewRef=" + (changedSession.viewRef != null))
        mainHandler.post { changedSession.viewRef?.postInvalidateOnAnimation() }
    }

    override fun onTitleChanged(changedSession: SshTermHost) {
        mainHandler.post { SessionManager.notifyChanged() }
    }

    override fun onSessionFinished(finishedSession: SshTermHost) {
        mainHandler.post {
            if (state != SessionState.CLOSED) {
                state = SessionState.CLOSED
                SessionManager.notifyChanged()
            }
        }
    }

    override fun onCopyTextToClipboard(session: SshTermHost, text: String) {
        val cm = SessionManager.appContext.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("TermSail", text))
    }

    override fun onPasteTextFromClipboard(session: SshTermHost?) {
        val cm = SessionManager.appContext.getSystemService(ClipboardManager::class.java) ?: return
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            ?.coerceToText(SessionManager.appContext)?.toString() ?: return
        if (text.isNotEmpty()) writeUtf8(text)
    }

    override fun onBell(session: SshTermHost) {
        if (Prefs.bellVibrate) {
            runCatching {
                val vib = SessionManager.appContext.getSystemService(Vibrator::class.java)
                vib?.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
        if (Prefs.bellSound) {
            runCatching {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                tg.release()
            }
        }
    }

    override fun onColorsChanged(session: SshTermHost) {
        mainHandler.post { session.viewRef?.postInvalidateOnAnimation() }
    }

    override fun onTerminalCursorStateChange(state: Boolean) {
        mainHandler.post { termHost.viewRef?.postInvalidateOnAnimation() }
    }

    override fun setTerminalShellPid(session: SshTermHost, pid: Int) { /* remote shell */ }

    override fun getTerminalCursorStyle(): Int = 0 // block

    override fun logError(tag: String, message: String) { Log.e(tag, message) }
    override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
    override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
    override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
    override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.w(tag, message, e) }
    override fun logStackTrace(tag: String, e: Exception) { Log.w(tag, tag, e) }

    // ------------------------------------------------------------------ teardown

    /** Save the remote host's MAC on connect so Wake-on-LAN never needs manual entry. */
    private fun discoverMac() {
        Thread {
            var mac: String? = null
            val ipStr = runCatching { java.net.InetAddress.getByName(host.host).hostAddress }.getOrNull()
            if (ipStr != null) mac = MacDiscover.localArpMac(ipStr)
            if (mac == null) {
                mac = runCatching {
                    val ses = client?.startSession() ?: return@runCatching null
                    try {
                        val cmd = ses.exec(MacDiscover.remoteCommand(ipStr ?: host.host))
                        val out = cmd.getInputStream().bufferedReader().readText()
                        MacDiscover.parseMac(out)
                    } finally {
                        runCatching { ses.close() }
                    }
                }.getOrNull()
            }
            Log.i(TAG, "mac discover -> " + (mac ?: "none"))
            if (mac != null) {
                val existing = HostRepository.byId(host.id)
                if (existing != null && existing.mac != mac) {
                    existing.mac = mac
                    HostRepository.upsert(existing)
                }
            }
        }.start()
    }

    override fun closeQuietly() {
        if (state == SessionState.CLOSED) return
        closedByUser = true
        state = SessionState.CLOSED
        writerThread?.interrupt()
        runCatching { shell?.close() }
        runCatching { sshSession?.close() }
        runCatching { client?.disconnect() }
    }

    private companion object {
        const val TAG = "TermSailSsh"
        const val DIAG_TAG = "TermSailDiag"
    }
}