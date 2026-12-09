package app.termsail

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Base64
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.PTYMode
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.PublicKey

class SshSession(val id: Long, val host: HostConfig) : TerminalBuffer.Listener {

    enum class State { IDLE, CONNECTING, CONNECTED, FAILED, CLOSED }

    val buffer = TerminalBuffer(80, 24, Prefs.scrollback)

    @Volatile
    var state = State.IDLE
        private set
    var lastError: String? = null
        private set

    private var client: SSHClient? = null
    private var sshSession: Session? = null
    private var shell: Session.Shell? = null
    private var out: java.io.OutputStream? = null
    private val outLock = Any()
    private var readerThread: Thread? = null
    private var view: TerminalView? = null

    private var termCols = 0
    private var termRows = 0
    @Volatile
    private var closedByUser = false

    private val mainHandler = Handler(Looper.getMainLooper())

    val title: String get() = buffer.windowTitle.ifEmpty { host.name }

    init { buffer.listener = this }

    fun attachView(v: TerminalView) {
        view = v
    }

    fun onTerminalSize(c: Int, r: Int) {
        if (c < 2 || r < 2) return
        termCols = c
        termRows = r
        when (state) {
            State.IDLE -> start()
            State.CONNECTED -> winch(c, r)
            else -> {}
        }
    }

    private fun winch(c: Int, r: Int) {
        runCatching { shell?.changeWindowDimensions(c, r, 0, 0) }
    }

    fun start() {
        if (state != State.IDLE) return
        state = State.CONNECTING
        Log.i(TAG, "session $id: start connecting ${host.user}@${host.host}:${host.port} auth=${host.auth}")
        SessionManager.notifyChanged()
        buffer.feedText("\u001b[2J\u001b[38;5;244mConnecting to ${host.user}@${host.host}:${host.port}...\u001b[0m\r\n\r\n")
        pingView()
        Thread({
            runCatching { connectFlow() }.onFailure { fail(it) }
        }, "ssh-$id").start()
    }

    private fun connectFlow() {
        val c = SSHClient(SshCrypto.newConfig())
        client = c
        c.setConnectTimeout(8)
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
        state = State.CONNECTED
        lastError = null
        Log.i(TAG, "session $id: CONNECTED, shell started ($cols x $rows)")
        SessionManager.notifyChanged()
        pingView()
        readerThread = Thread({ readerLoop(sh) }, "ssh-io-$id").also { it.start() }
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
                synchronized(buffer) { buffer.feed(arr, 0, n) }
                view?.onOutputAvailable()
            }
        } catch (e: Exception) {
            if (closedByUser) return
            reason = friendly(e)
        }
        if (state == State.CLOSED) return
        state = State.FAILED
        lastError = reason
        Log.w(TAG, "session $id: reader ended: $reason")
        buffer.feedText("\r\n\u001b[31m[$reason]\u001b[0m\r\n")
        pingView()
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
        state = State.FAILED
        Log.w(TAG, "session $id: connect failed: $lastError", e)
        buffer.feedText("\r\n\u001b[31m[${friendly(e)}]\u001b[0m\r\n")
        pingView()
        SessionManager.notifyChanged()
    }

    fun write(bytes: ByteArray) {
        val o = out ?: return
        synchronized(outLock) { runCatching { o.write(bytes); o.flush() } }
    }

    fun writeUtf8(s: String) = write(s.toByteArray(Charsets.UTF_8))

    // ------------------------------------------------------------------ buffer listener

    override fun onBell() {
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

    override fun onTitle(title: String) {
        mainHandler.post { SessionManager.notifyChanged() }
    }

    override fun onReply(text: String) {
        writeUtf8(text)
    }

    override fun onClipboard(text: String) {
        mainHandler.post { view?.setClipboardText(text) }
    }

    // ------------------------------------------------------------------ teardown

    fun closeQuietly() {
        if (state == State.CLOSED) return
        closedByUser = true
        state = State.CLOSED
        runCatching { shell?.close() }
        runCatching { sshSession?.close() }
        runCatching { client?.disconnect() }
        pingView()
    }

    private fun pingView() {
        mainHandler.post { view?.invalidate() }
    }

    private companion object {
        const val TAG = "TermSailSsh"
    }
}
