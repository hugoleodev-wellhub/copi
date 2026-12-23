package com.copi.protocol

/**
 * Clipboard payload. Mirrors `ClipboardContent` in the Rust `src/modules/sync.rs`
 * (serde's default externally-tagged enum encoding).
 */
public sealed interface ClipboardContent {
    public data class Text(val text: String) : ClipboardContent

    /**
     * [data] is a base64-encoded PNG. [width] and [height] are pixels: Rust `u32` on the wire, so
     * 0..=4294967295, hence [Long].
     */
    public data class Image(val data: String, val width: Long, val height: Long) : ClipboardContent

    /** [text] is the plain-text fallback; it may be absent on the wire and then defaults to "". */
    public data class Html(val html: String, val text: String = "") : ClipboardContent
}

/**
 * One framed message. [timestamp] is seconds since the Unix epoch (Rust `u64`, held as a
 * non-negative [Long]); [clientId] identifies the sender and may be absent.
 */
public data class ClipboardMessage(
    val content: ClipboardContent,
    val timestamp: Long,
    val clientId: String? = null,
)
