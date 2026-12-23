package com.copi.sync

import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage

/** Builds the messages the phone sends, so what goes on the wire is decided (and tested) outside Android code. */
public object OutgoingMessage {
    /**
     * A text message for the PC. [clientId] must be the id the [SyncSession] was configured with
     * ([SyncConfig.clientId]): the server broadcasts every message back to its sender, and the session drops the
     * ones carrying its own id, so any other id would make the phone receive (and write to its own clipboard) what
     * it just sent. [nowSeconds] is Unix time in whole seconds, as the Rust side expects (`u64` seconds).
     */
    public fun text(text: String, clientId: String, nowSeconds: Long): ClipboardMessage =
        ClipboardMessage(content = ClipboardContent.Text(text), timestamp = nowSeconds, clientId = clientId)
}
