package app.termsail

import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.termux.terminal.SshTermHost
import com.termux.terminal.TerminalSessionClient

/**
 * On-device shell session for the Connections page "Local" row: the same
 * terminal emulation and view wiring as SshSession, but the byte stream is a
 * local process instead of an SSH channel.
 *
 * Transport preference order (first one that starts and stays alive wins):
 *  1. root+PTY: su -c 'busybox script -q -c sh -i /dev/null' - needs KernelSU
 *     to have granted this app and a busybox with the script applet; gives a
 *     real tty, so TUI apps and line editing work. busybox script does NOT
 *     forward window-size changes, so the pty keeps its initial size.
 *  2. root pipe: su -c 'sh -i' - root, no tty.
 *  3. app pipe: /system/bin/sh -i - always available, app uid.
 *
 * Pipe modes have no tty line discipline: nothing echoes typing and escape
 * sequences would land as literal garbage. Pipe modes therefore run a minimal
 * cooked discipline inside this class: line buffer + echo (printables,
 * backspace -> "\b \b", Enter sends the buffered line, ^C aborts, Ctrl-U
 * clears). PTY mode passes bytes through untouched (the pty does the echo).
 * Non-ASCII slices are decoded as UTF-8 and split on newlines; per-byte
 * editing is ASCII-only. Pasted text routes through the same cooked path.
 *
 * Threading follows SshSession's contract: process output is read on the
 * reader thread and appended via SshTermHost's main-thread queue, so the
 * emulator is only ever touched from one thread.
 */
class LocalSession(
    override val id: Long,
    override val host: HostConfig,
) : TermSession, SshTermHost.Remote, TerminalSessionClient {

    override val termHost = SshTermHost(this, this, Prefs.scrollback)

    @Volatile
    override var state = SessionState.IDLE
        private set
    override var lastError: String? = null
        private set
    override val title: String
        get() = termHost.getTitle()?.takeIf { it.isNotEmpty() } ?: host.name.ifEmpty { "Local" }

    @Volatile
    override var altScreenActive = false
        private set
    override var altListener: ((Boolean) -> Unit)? = null

    private var process: Process? = null
    private var stdin: java.io.OutputStream? = null
    private var readerThread: Thread? = null

    @Volatile
    private var closedByUser = false
    private var ptyMode = false
    private var modeName = ""

    // Cooked line buffer, pipe modes only. Touched from the view's key path
    // (main thread) via writeRemote; see class doc.
    private val line = StringBuilder()

    // Banner/error text that can only be painted once the emulator exists
    // (the view's first updateSize creates it); flushed from resizeRemote.
    private var pendingBanner: String? = null
    private var pendingError: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun start() {
        if (state != SessionState.IDLE) return
        state = SessionState.CONNECTING
        Log.i(TAG, "local session $id: start")
        SessionManager.notifyChanged()
        Thread({ startFlow() }, "local-$id").start()
    }

    private fun startFlow() {
        val busybox = "/data/adb/ksu/bin/busybox"
        val sh = "/system/bin/sh -i"
        val attempts = listOf(
            Triple("root-pty", arrayOf("su", "-c", "$busybox script -q -c '$sh' /dev/null"), true),
            Triple("root", arrayOf("su", "-c", sh), false),
            Triple("app", arrayOf("/system/bin/sh", "-i"), false),
        )
        for ((name, cmd, pty) in attempts) {
            if (closedByUser) return
            val started = runCatching {
                val pb = ProcessBuilder(*cmd)
                pb.redirectErrorStream(true)
                pb.environment().put("TERM", "xterm-256color")
                val p = pb.start()
                process = p
                stdin = p.outputStream
                ptyMode = pty
                modeName = name
                // start() throwing means the exec was denied (su not permitted);
                // a process that exits instantly is also a miss.
                runCatching { p.exitValue(); false }.getOrDefault(true)
            }.getOrDefault(false)
            if (started) {
                state = SessionState.CONNECTED
                lastError = null
                Log.i(TAG, "local session $id: started mode=$name pty=$pty")
                SessionManager.notifyChanged()
                readerThread = Thread({ readerLoop() }, "local-io-$id").also { it.start() }
                pendingBanner = "\r\n\u001b[32mTermSail local: ${modeLabel()}\u001b[0m\r\n"
                flushPending()
                return
            }
            Log.w(TAG, "local session $id: mode $name unavailable, trying next")
            runCatching { stdin?.close() }
            runCatching { process?.destroy() }
            process = null
            stdin = null
        }
        fail("No local shell could start")
    }

    private fun modeLabel(): String = when (modeName) {
        "root-pty" -> "root shell (PTY)"
        "root" -> "root shell (pipe: no TUI apps)"
        else -> "shell (app uid, pipe: no TUI apps)"
    }

    private fun readerLoop() {
        var reason = "Shell exited"
        try {
            val ins = process?.inputStream ?: return
            val arr = ByteArray(16384)
            while (!closedByUser) {
                val n = ins.read(arr)
                if (n < 0) break
                if (n == 0) continue
                termHost.appendFromRemote(arr, 0, n)
            }
        } catch (e: Exception) {
            if (closedByUser) return
            reason = e.message ?: e.javaClass.simpleName
        }
        if (state == SessionState.CLOSED) return
        state = SessionState.FAILED
        lastError = reason
        Log.w(TAG, "local session $id: reader ended: $reason")
        reportError(reason)
        SessionManager.notifyChanged()
    }

    private fun fail(reason: String) {
        if (closedByUser) return
        lastError = reason
        state = SessionState.FAILED
        Log.w(TAG, "local session $id: $reason")
        reportError(reason)
        SessionManager.notifyChanged()
    }

    /** Errors (and the banner) are only paintable once the emulator exists;
     *  held and flushed when it appears, same pattern as SshSession. */
    private fun reportError(reason: String) {
        mainHandler.post {
            val em = termHost.mEmulator
            if (em != null) {
                appendRaw(("\r\n\u001b[31m[$reason]\u001b[0m\r\n").toByteArray(Charsets.UTF_8))
            } else {
                pendingError = reason
            }
        }
    }

    private fun flushPending() {
        val banner = pendingBanner
        val err = pendingError
        if (banner == null && err == null) return
        if (termHost.mEmulator == null) return
        pendingBanner = null
        pendingError = null
        mainHandler.post {
            if (banner != null) appendRaw(banner.toByteArray(Charsets.UTF_8))
            if (err != null) appendRaw(("\r\n\u001b[31m[$err]\u001b[0m\r\n").toByteArray(Charsets.UTF_8))
        }
    }

    private fun appendRaw(bytes: ByteArray) {
        val em = termHost.mEmulator ?: return
        em.append(bytes, bytes.size)
        termHost.viewRef?.postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ input

    override fun write(bytes: ByteArray) {
        val o = stdin ?: return
        runCatching { o.write(bytes); o.flush() }
    }

    override fun writeUtf8(s: String) {
        // Route through writeRemote so pasted text gets the same cooked
        // treatment as typing (newlines inside a paste execute lines).
        val b = s.toByteArray(Charsets.UTF_8)
        writeRemote(b, 0, b.size)
    }

    override fun writeRemote(data: ByteArray, offset: Int, count: Int) {
        val slice = if (offset == 0 && count == data.size) data else data.copyOfRange(offset, offset + count)
        if (ptyMode) {
            write(slice)
            return
        }
        cooked(slice)
    }

    /**
     * Minimal tty line discipline for pipe modes: echo as we go, buffer the
     * line, send it on Enter. Escape sequences (arrows etc.) are dropped:
     * without a tty nothing interprets them and forwarding would inject
     * literal garbage into the command line.
     */
    private fun cooked(bytes: ByteArray) {
        var ascii = true
        for (b in bytes) if (b < 0) { ascii = false; break }
        if (!ascii) {
            // Non-ASCII run (paste with multibyte chars, IME input): decode
            // whole, split on newlines, echo the printable segments.
            val text = String(bytes, Charsets.UTF_8)
            val seg = StringBuilder()
            for (ch in text) {
                if (ch == '\r' || ch == '\n') {
                    sendLine(seg.toString())
                    seg.setLength(0)
                    echoNow("\r\n")
                } else if (ch != '\u007f' && ch != '\b') {
                    seg.append(ch)
                }
            }
            if (seg.isNotEmpty()) {
                line.append(seg)
                echoNow(seg.toString())
            }
            return
        }
        val echo = StringBuilder()
        for (b in bytes) {
            when {
                b == 0x7f.toByte() || b == 0x08.toByte() ->
                    if (line.isNotEmpty()) {
                        line.deleteCharAt(line.length - 1)
                        echo.append("\b \b")
                    }
                b == 0x0d.toByte() -> {
                    sendLine(line.toString())
                    echo.append("\r\n")
                }
                b == 0x03.toByte() -> {
                    line.setLength(0)
                    echo.append("^C\r\n")
                    write(byteArrayOf(0x03))
                }
                b == 0x15.toByte() -> line.setLength(0) // Ctrl-U; stale echo accepted
                b == 0x09.toByte() -> { /* tab: no completion without a tty */ }
                b in 0x20..0x7e.toByte() -> {
                    line.append(b.toInt().toChar())
                    echo.append(b.toInt().toChar())
                }
                else -> { /* escape/control bytes dropped */ }
            }
        }
        if (echo.isNotEmpty()) echoNow(echo.toString())
    }

    private fun sendLine(s: String) {
        line.setLength(0)
        write((s + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun echoNow(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        termHost.appendFromRemote(b, 0, b.size)
    }

    // ------------------------------------------------------------------ SshTermHost.Remote

    override fun onAltScreenChange(active: Boolean) {
        altScreenActive = active
        Log.i(TAG, "local session $id: alt screen -> $active")
        altListener?.invoke(active)
    }

    override fun resizeRemote(columns: Int, rows: Int) {
        // No PTY resize to forward (busybox script keeps its initial window
        // size); this call is still our cue that the emulator exists, so it
        // doubles as the flush point for held banner/error text.
        flushPending()
    }

    override fun attachView(v: android.view.View?) {
        termHost.viewRef = v
        flushPending()
    }

    // ------------------------------------------------------------------ TerminalSessionClient

    override fun onTextChanged(changedSession: SshTermHost) {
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

    override fun setTerminalShellPid(session: SshTermHost, pid: Int) { /* local pid is known internally */ }

    override fun getTerminalCursorStyle(): Int = 0 // block

    override fun logError(tag: String, message: String) { Log.e(tag, message) }
    override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
    override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
    override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
    override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.w(tag, message, e) }
    override fun logStackTrace(tag: String, e: Exception) { Log.w(tag, tag, e) }

    // ------------------------------------------------------------------ teardown

    override fun closeQuietly() {
        if (state == SessionState.CLOSED) return
        closedByUser = true
        state = SessionState.CLOSED
        runCatching { stdin?.close() }
        runCatching { process?.destroy() }
        readerThread?.interrupt()
    }

    private companion object {
        const val TAG = "TermSailLocal"
    }
}
