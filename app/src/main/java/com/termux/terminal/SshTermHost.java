package com.termux.terminal;

import android.os.Handler;
import android.util.Log;
import android.os.Looper;
import android.os.Message;

/**
 * TermSail's stand-in for Termux's PTY-based TerminalSession.
 * <p>
 * Keeps exactly the surface TerminalView and the session-client callbacks use
 * (write / writeCodePoint / updateSize / getEmulator / reset / isRunning / getTitle),
 * but the byte stream is an SSH channel owned by app.termsail.SshSession instead of a
 * local pseudoterminal, so no JNI or PTX is involved and the emulator runs unmodified.
 * <p>
 * Threading follows Termux's own contract: bytes received from the SSH channel are
 * queued by the reader thread and appended on the main thread by MainThreadHandler,
 * so TerminalEmulator is only ever touched from one thread.
 * <p>
 * Derived from the Termux terminal-emulator library (Apache-2.0, via jackpal's
 * Android-Terminal-Emulator).
 */
public class SshTermHost extends TerminalOutput {

    /** Where host-bound bytes and resizes go. Implemented by app.termsail.SshSession. */
    public interface Remote {
        void writeRemote(byte[] data, int offset, int count);
        void resizeRemote(int columns, int rows);
        /** TermSail: TUI alt-screen takeover/restore; implemented by SshSession. */
        void onAltScreenChange(boolean active);

        /** TermSail: a whiptail/newt dialog was detected in the stream; the session
         *  pins its font for its whole life so later dialogs draw at fit size.
         *  Default no-op; SshSession overrides. */
        default void onNewtDetected() {}
    }

    public TerminalEmulator mEmulator;

    /** Set by the UI so screen updates can invalidate exactly this view. */
    public android.view.View viewRef;

    TerminalSessionClient mClient;
    private final Remote mRemote;
    private final int mTranscriptRows;
    private final ByteQueue mRemoteToEmulatorQueue = new ByteQueue(64 * 1024);
    private final MainThreadHandler mMainThreadHandler = new MainThreadHandler();
    private final byte[] mUtf8InputBuffer = new byte[5];
    private int mExitStatus = -2; // -2 = still running
    private boolean mLastAltScreen = false;

    public SshTermHost(Remote remote, TerminalSessionClient client, int transcriptRows) {
        mRemote = remote;
        mClient = client;
        mTranscriptRows = transcriptRows;
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mEmulator != null) mEmulator.updateTerminalSessionClient(client);
    }

    /** Called by TerminalView.updateSize(); creates the emulator on first use. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels,
                    mTranscriptRows, mClient);
            // TermSail: bytes that arrived while connecting (banner/MOTD) can already be
            // queued while mEmulator is still null; their drain messages are consumed
            // and dropped, so nothing would ever render them. Poke the handler once the
            // emulator exists so the backlog flushes.
            mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
        mRemote.resizeRemote(columns, rows);
    }

    /** Queue bytes received from the SSH channel; appended on the main thread. */
    public void appendFromRemote(byte[] data, int offset, int length) {
        Log.i("TermSailDiag", "appendFromRemote " + length + " bytes, emulator=" + (mEmulator != null));
        if (!mRemoteToEmulatorQueue.write(data, offset, length)) return;
        mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
    }

    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    public synchronized boolean isRunning() {
        return mExitStatus == -2;
    }

    public synchronized int getExitStatus() {
        return mExitStatus;
    }

    public int getPid() {
        return -1; // no local process; the shell lives on the remote host
    }

    public String getCwd() {
        return null;
    }

    public void reset() {
        if (mEmulator != null) {
            mEmulator.reset();
            notifyScreenUpdate();
        }
    }

    public void finishIfRunning() {
        if (mExitStatus == -2) {
            mExitStatus = 0;
            notifyScreenUpdate();
            if (mClient != null) mClient.onSessionFinished(this);
        }
    }

    @Override
    public void write(byte[] data, int offset, int count) {
        Log.i("TermSailDiag", "host.write off=" + offset + " count=" + count);
        mRemote.writeRemote(data, offset, count);
    }

    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }
        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;
        if (codePoint <= 0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= 0b11111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= 0b1111111111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint >> 12));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        Log.i("TermSailDiag", "writeCodePoint cp=" + codePoint + " utf8len=" + bufferPosition);
        // Copy out of the shared buffer: the SSH writer queue is asynchronous and must
        // never hold a reference to a buffer the next keystroke overwrites.
        byte[] utf8 = java.util.Arrays.copyOf(mUtf8InputBuffer, bufferPosition);
        write(utf8, 0, utf8.length);
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        if (mClient != null) mClient.onTitleChanged(this);
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        if (mClient != null) mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        if (mClient != null) mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        if (mClient != null) mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        if (mClient != null) mClient.onColorsChanged(this);
    }

    protected void notifyScreenUpdate() {
        if (mClient != null) mClient.onTextChanged(this);
    }

    /** newt init marker: ESC[?1049h (alt screen) immediately followed by
     *  ESC[22;0;0t (xterm title-stack push). Whiptail and every other newt-based
     *  dialog program emits this pair as its very first output; scanned in the
     *  batch that carries the alt switch. Verified against captured whiptail
     *  bytes on 2026-12-27 (nvidia, /tmp/wt_sig.out). */
    private static boolean containsNewtSignature(byte[] buf, int len) {
        final byte[] sig = {0x1b, '[', '?', '1', '0', '4', '9', 'h',
                            0x1b, '[', '2', '2', ';', '0', ';', '0', 't'};
        outer:
        for (int i = 0; i + sig.length <= len; i++) {
            for (int j = 0; j < sig.length; j++) {
                if (buf[i + j] != sig[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static final int MSG_NEW_INPUT = 1;

    private class MainThreadHandler extends Handler {

        final byte[] mReceiveBuffer = new byte[64 * 1024];

        MainThreadHandler() {
            super(Looper.getMainLooper());
        }

        @Override
        public void handleMessage(Message msg) {
            if (msg.what == MSG_NEW_INPUT && mEmulator != null) {
                int bytesRead = mRemoteToEmulatorQueue.read(mReceiveBuffer, false);
                Log.i("TermSailDiag", "main-thread drain bytesRead=" + bytesRead);
                if (bytesRead > 0) {
                    mEmulator.append(mReceiveBuffer, bytesRead);
                    notifyScreenUpdate();
                    // TermSail: detect TUI alt-screen transitions. btop/htop/vim/less
                    // take the alternate screen over on start and hand it back on exit;
                    // the session view shrinks the font to the target columns while a TUI
                    // is active and restores the comfortable font on exit (dynamic
                    // auto-fit, RiRi 2026-12-21: resize only "when something like btop
                    // is opened"). First observation fires if a TUI is already running
                    // when a view attaches (e.g. fragment re-created mid-session).
                    boolean alt = mEmulator.isAlternateBufferActive();
                    if (alt != mLastAltScreen) {
                        mLastAltScreen = alt;
                        mRemote.onAltScreenChange(alt);
                        if (alt && containsNewtSignature(mReceiveBuffer, bytesRead)) {
                            Log.i("TermSailDiag", "newt/whiptail signature detected");
                            mRemote.onNewtDetected();
                        }
                    }
                }
            }
        }
    }
}