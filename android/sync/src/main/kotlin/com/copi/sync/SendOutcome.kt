package com.copi.sync

import com.copi.protocol.ClipboardCodec

/**
 * What the user is told after trying to send text to the PC (Quick Settings tile, share target). The app maps
 * each value to a short message; none of them ever carries clipboard content.
 */
public enum class SendOutcome {
    SENT,

    /** The sync service is not running, or has no connection right now. */
    NOT_CONNECTED,

    /** Nothing to send: no text, or only whitespace. */
    EMPTY,

    /** The clipboard holds something that is not text (an image, a file). */
    NOT_TEXT,

    /** Too large for a frame (see [ClipboardCodec.MAX_FRAME_LENGTH]), by char count or once encoded. */
    TOO_LARGE,

    /**
     * The clipboard is marked sensitive (typically copied from a password manager) and the tile has no
     * confirmation step, so it refuses. Share, which always confirms, is not affected.
     */
    SENSITIVE,

    /** The message could not be framed, or the write or the system failed. */
    FAILED,
}

/** Decisions about phone-to-PC sends that need no Android classes. */
public object SendPolicy {
    /**
     * Checks [text] before it is handed to the session: null when it may be sent, otherwise the outcome to
     * show. Null and blank text are [SendOutcome.EMPTY]. Text longer than the protocol's frame limit, counted in
     * UTF-16 chars, is [SendOutcome.TOO_LARGE]: every char takes at least one byte on the wire, so it can never
     * fit (the codec rejects it too, but this check does not need the text to be copied first). Text within that
     * limit can still be too large once encoded (a euro sign takes three bytes); the session reports that as
     * [SendResult.TooLarge], which is [SendOutcome.TOO_LARGE] as well.
     */
    public fun precheck(text: CharSequence?): SendOutcome? = when {
        text == null || text.isBlank() -> SendOutcome.EMPTY
        text.length > ClipboardCodec.MAX_FRAME_LENGTH -> SendOutcome.TOO_LARGE
        else -> null
    }

    /** What a [SendResult] means for the user. */
    public fun outcome(result: SendResult): SendOutcome = when (result) {
        SendResult.Sent -> SendOutcome.SENT
        SendResult.NotConnected -> SendOutcome.NOT_CONNECTED
        SendResult.TooLarge -> SendOutcome.TOO_LARGE
        is SendResult.Failed -> SendOutcome.FAILED
    }
}
