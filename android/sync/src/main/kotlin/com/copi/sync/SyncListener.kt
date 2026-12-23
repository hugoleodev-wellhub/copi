package com.copi.sync

import com.copi.protocol.ClipboardMessage

/** Connection state of a [SyncSession], reported through [SyncListener.onState]. */
public sealed interface SyncState {
    /** An attempt is starting (DNS resolution + TCP connect). */
    public data object Connecting : SyncState

    /** The socket is connected to [address] (`ip:port`); frames can flow both ways. */
    public data class Connected(val address: String) : SyncState

    /**
     * The attempt or the connection ended. [reason] is a short description built from exception types
     * and fixed text, never from clipboard content. The session retries after [willRetryInMs]
     * milliseconds (0 when [SyncSession.nudge] asked for an immediate retry), unless it is being stopped.
     */
    public data class Disconnected(val reason: String, val willRetryInMs: Long) : SyncState

    /** Final state, delivered exactly once after [SyncSession.stop]; nothing is delivered after it. */
    public data object Stopped : SyncState
}

/**
 * Receives what a [SyncSession] sees. Callbacks run on the session's worker thread (or on the thread
 * that called [SyncSession.stop], for [SyncState.Stopped]), one at a time, in order. Keep them short:
 * a slow callback delays reading the socket and [SyncSession.stop]. An exception thrown from a callback
 * is swallowed (and logged by class name only); it never stops the session.
 */
public interface SyncListener {
    /** A clipboard update from the server that did not originate from this client. */
    public fun onMessage(message: ClipboardMessage)

    public fun onState(state: SyncState)
}

/** Outcome of [SyncSession.send]. */
public sealed interface SendResult {
    /** The whole frame was written to the socket (not a guarantee that the server processed it). */
    public data object Sent : SendResult

    /** No live connection right now; nothing was written and nothing is queued. */
    public data object NotConnected : SendResult

    /**
     * Nothing was written: the message does not fit in a frame ([com.copi.protocol.ClipboardCodec.MAX_FRAME_LENGTH]
     * bytes once encoded; a text can be under that many chars and still be over it in UTF-8). The connection is
     * untouched and the next send works.
     */
    public data object TooLarge : SendResult

    /**
     * Nothing was sent: the message cannot be framed for another reason, or the write failed, in which case
     * the connection is dropped and the session reconnects. [reason] never contains clipboard content.
     */
    public data class Failed(val reason: String) : SendResult
}
