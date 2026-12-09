package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The interface for communication between {@link SshTermHost} and its client. It is used to
 * send callbacks to the client when {@link SshTermHost} changes or for sending other
 * back data to the client like logs.
 */
public interface TerminalSessionClient {

    void onTextChanged(@NonNull SshTermHost changedSession);

    void onTitleChanged(@NonNull SshTermHost changedSession);

    void onSessionFinished(@NonNull SshTermHost finishedSession);

    void onCopyTextToClipboard(@NonNull SshTermHost session, String text);

    void onPasteTextFromClipboard(@Nullable SshTermHost session);

    void onBell(@NonNull SshTermHost session);

    void onColorsChanged(@NonNull SshTermHost session);

    void onTerminalCursorStateChange(boolean state);

    void setTerminalShellPid(@NonNull SshTermHost session, int pid);



    Integer getTerminalCursorStyle();



    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
