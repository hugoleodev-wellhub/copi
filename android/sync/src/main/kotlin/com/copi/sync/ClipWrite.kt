package com.copi.sync

import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage

/** What to put on the phone's clipboard for a received message; see [ClipboardMessage.toClipWrite]. */
public sealed interface ClipWrite {
    public data class PlainText(val text: String) : ClipWrite

    /** [text] is the plain-text fallback (never empty), [html] the markup. */
    public data class Html(val text: String, val html: String) : ClipWrite
}

/**
 * Decides what a received message becomes on the clipboard, or null when it must not be written:
 * images (not supported yet), empty text and HTML with neither markup nor any visible text (writing it
 * would only wipe the user's clipboard).
 *
 * An HTML message whose `text` fallback is empty gets one derived by stripping tags, so apps that only
 * understand plain text still paste something.
 */
public fun ClipboardMessage.toClipWrite(): ClipWrite? = when (val c = content) {
    is ClipboardContent.Text -> if (c.text.isEmpty()) null else ClipWrite.PlainText(c.text)
    is ClipboardContent.Image -> null
    is ClipboardContent.Html -> {
        val text = c.text.ifEmpty { stripTags(c.html) }
        if (c.html.isEmpty() || text.isEmpty()) null else ClipWrite.Html(text, c.html)
    }
}

/** True for content the phone cannot store yet, so the UI can count what it skipped. */
public val ClipboardMessage.isImage: Boolean get() = content is ClipboardContent.Image

/** Minimal HTML to text: drops tags and `script`/`style` bodies, decodes a few common entities, trims. */
internal fun stripTags(html: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < html.length) {
        val c = html[i]
        if (c != '<') {
            out.append(c)
            i++
            continue
        }
        val end = html.indexOf('>', i)
        if (end < 0) break // unterminated tag: drop the rest
        val tag = html.substring(i + 1, end).trimStart().lowercase()
        i = end + 1
        for (raw in RAW_TEXT_TAGS) {
            if (tag.startsWith(raw) && tag.getOrNull(raw.length)?.let { !it.isLetterOrDigit() } != false) {
                val close = html.indexOf("</$raw", i, ignoreCase = true)
                i = if (close < 0) html.length else (html.indexOf('>', close).takeIf { it >= 0 }?.plus(1) ?: html.length)
                break
            }
        }
        if (tag.startsWith("br") || tag.startsWith("/p") || tag.startsWith("/div") || tag.startsWith("/li")) {
            out.append('\n')
        }
    }
    var text = out.toString()
    for ((entity, replacement) in ENTITIES) text = text.replace(entity, replacement)
    return text.trim()
}

private val RAW_TEXT_TAGS = listOf("script", "style")

// `&amp;` last so "&amp;lt;" ends up as "&lt;", not "<".
private val ENTITIES = listOf(
    "&nbsp;" to " ",
    "&lt;" to "<",
    "&gt;" to ">",
    "&quot;" to "\"",
    "&#39;" to "'",
    "&amp;" to "&",
)
