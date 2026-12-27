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
    // TermSail newt/whiptail re-centering (2026-12-27): a static-draw TUI paints its
    // dialog centered for the width it queried at startup; when our auto-fit resizes
    // the screen underneath it, the painted frame keeps the old geometry. We re-center
    // it ourselves: W0 = width at dialog start, on the first wider resize we shift the
    // painted rows right by k=(W1-W0)/2 and translate later full-row writes by the
    // same k so partial redraws (selection highlight) stay glued to the frame.
    private int mNewtW0 = -1;
    private boolean mNewtPending = false;
    private boolean mNewtTranslating = false;
    private int mNewtK = 0;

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
        if (mNewtPending && mNewtW0 >= 0 && columns > mNewtW0) {
            // AFTER the emulator resized: content now sits left-aligned in new-width
            // rows, so shifting re-centers it without clamping at the old width.
            // (0.10.12 shifted before the resize and recorded W0 after the fit
            // callback, so the window never opened; both orderings fixed 2026-12-27.)
            mNewtK = (columns - mNewtW0) / 2;
            if (mNewtK > 0) {
                TerminalBuffer sb = mEmulator.getScreen();
                if (sb != null) sb.shiftVisibleRowsRight(mNewtK);
            }
            mNewtTranslating = true;
            mNewtPending = false;
            Log.i("TermSailDiag", "newt re-center shift k=" + mNewtK);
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

    /**
     * TermSail: rewrite absolute cursor columns in a newt redraw batch by +k so
     * partial redraws stay glued to the re-centered frame. ESC[y;1H row starts get k
     * spaces injected after the sequence (their text then begins k columns right);
     * ESC[y;xH / ESC[xG with x>1 get x rewritten to x+k. Everything else passes
     * through untouched. Bounded work: dialog batches are a few KB.
     */
    private static byte[] translateNewtBytes(byte[] b, int len, int k) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(len + 128 * k + 16);
        int i = 0;
        while (i < len) {
            byte c = b[i];
            if (c == 0x1b && i + 1 < len && b[i + 1] == '[') {
                int j = i + 2;
                int d1Start = j;
                while (j < len && b[j] >= '0' && b[j] <= '9') j++;
                if (j > d1Start && j + 1 < len && b[j] == ';') {
                    int d2Start = j + 1;
                    int e = d2Start;
                    while (e < len && b[e] >= '0' && b[e] <= '9') e++;
                    if (e > d2Start && (b[e] == 'H' || b[e] == 'G')) {
                        int col = parseDigits(b, d2Start, e - d2Start);
                        int row = parseDigits(b, d1Start, j - d1Start);
                        if (b[e] == 'H' && col == 1) {
                            for (int t = i; t <= e; t++) out.write(b[t]);
                            for (int t = 0; t < k; t++) out.write(' ');
                            i = e + 1;
                            continue;
                        } else {
                            out.write(0x1b);
                            out.write('[');
                            writeAscii(out, Integer.toString(row));
                            out.write(';');
                            writeAscii(out, Integer.toString(col + k));
                            out.write(b[e]);
                            i = e + 1;
                            continue;
                        }
                    }
                }
            }
            out.write(c);
            i++;
        }
        return out.toByteArray();
    }

    private static void writeAscii(java.io.ByteArrayOutputStream out, String s) {
        for (int i = 0; i < s.length(); i++) out.write(s.charAt(i));
    }

    private static int parseDigits(byte[] b, int off, int n) {
        int v = 0;
        for (int i = 0; i < n; i++) v = v * 10 + (b[off + i] - '0');
        return v;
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
                    byte[] toAppend = mReceiveBuffer;
                    int toLen = bytesRead;
                    if (mNewtTranslating) {
                        toAppend = translateNewtBytes(mReceiveBuffer, bytesRead, mNewtK);
                        toLen = toAppend.length;
                    }
                    mEmulator.append(toAppend, toLen);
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
                        boolean sig = alt && containsNewtSignature(mReceiveBuffer, bytesRead);
                        if (sig) {
                            // Record W0 BEFORE onAltScreenChange: the fragment's fit
                            // resize runs synchronously inside that callback, so the
                            // shift window must know the pre-resize width first.
                            mNewtW0 = mEmulator.mColumns;
                            mNewtPending = true;
                            Log.i("TermSailDiag", "newt/whiptail signature detected");
                        }
                        mRemote.onAltScreenChange(alt);
                        if (sig) mRemote.onNewtDetected();
                        if (!alt) {
                            mNewtTranslating = false;
                            mNewtPending = false;
                            mNewtW0 = -1;
                        }
                    }
                }
            }
        }
    }
}