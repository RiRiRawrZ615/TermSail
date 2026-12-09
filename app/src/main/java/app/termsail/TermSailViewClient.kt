package app.termsail

import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import com.termux.terminal.SshTermHost
import com.termux.view.TerminalViewClient

/**
 * TerminalViewClient for TermSail: keeps Termux's view semantics (back as ESC,
 * char-based input, no ctrl-space workaround) and forwards their log calls to
 * logcat. Modifier interception is left to the view's own handling.
 */
class TermSailViewClient(
    private val onEmulatorSetHook: (() -> Unit)? = null
) : TerminalViewClient {

    /** Set by the fragment: focus the view and raise the keyboard on tap. */
    var onTap: (() -> Unit)? = null

    override fun onScale(scale: Float): Float = scale

    override fun onSingleTapUp(e: MotionEvent) {
        onTap?.invoke()
    }

    override fun shouldBackButtonBeMappedToEscape() = true

    override fun shouldEnforceCharBasedInput() = true

    override fun shouldUseCtrlSpaceWorkaround() = false

    override fun isTerminalViewSelected() = true

    override fun copyModeChanged(copyMode: Boolean) { /* status chip could listen here */ }

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: SshTermHost) = false

    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false

    override fun onLongPress(event: MotionEvent) = false

    override fun readControlKey() = false

    override fun readAltKey() = false

    override fun readShiftKey() = false

    override fun readFnKey() = false

    /** Consumes the Ctrl-armed hotkey: turn the next code point into a control char. */
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: SshTermHost): Boolean {
        if (TermCtrl.armed) {
            val ctrl = TermCtrl.controlChar(codePoint)
            TermCtrl.set(false)
            if (ctrl >= 0) {
                session.writeCodePoint(false, ctrl)
                return true
            }
        }
        return false
    }

    override fun onEmulatorSet() {
        onEmulatorSetHook?.invoke()
    }

    override fun logError(tag: String, message: String) { Log.e(TAG, message) }

    override fun logWarn(tag: String, message: String) { Log.w(TAG, message) }

    override fun logInfo(tag: String, message: String) { Log.i(TAG, message) }

    override fun logDebug(tag: String, message: String) { Log.d(TAG, message) }

    override fun logVerbose(tag: String, message: String) { Log.v(TAG, message) }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.w(TAG, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) { Log.w(TAG, tag, e) }

    companion object {
        private const val TAG = "TermSailView"
    }
}