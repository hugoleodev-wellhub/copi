package com.copi.sync

/**
 * A short, single-line, safe-to-display excerpt of text that came from somewhere the user does not control (the
 * share confirmation shows it to decide whether to send). Nothing in it can reshape the dialog or disguise
 * what is being sent.
 */
public object Preview {
    /** The ellipsis appended to a truncated preview. */
    public const val ELLIPSIS: String = "\u2026"

    /**
     * At most [max] UTF-16 chars of [text], plus [ELLIPSIS] when something was cut. Never splits a surrogate
     * pair. Runs of whitespace and line breaks (including U+0085, U+2028 and U+2029) collapse into one space,
     * other control characters and the bidirectional controls that can reorder text on screen (U+200E, U+200F,
     * U+202A..U+202E, U+2066..U+2069) are dropped, and an unpaired surrogate becomes U+FFFD. Leading and
     * trailing whitespace is removed. Only the part that is shown is scanned for content, so the cost does not
     * depend on how long [text] is, apart from skipping a trailing run of blanks.
     */
    public fun of(text: CharSequence, max: Int): String {
        require(max >= 1) { "max must be at least 1" }
        val out = StringBuilder(minOf(max, text.length) + 1)
        var pendingSpace = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            val step = if (pair) 2 else 1
            val shown = if (c.isSurrogate() && !pair) '\uFFFD' else c
            when {
                !pair && isBlankLike(shown) -> pendingSpace = out.isNotEmpty()
                !pair && isDropped(shown) -> Unit
                else -> {
                    if (out.length + step + (if (pendingSpace) 1 else 0) > max) return out.append(ELLIPSIS).toString()
                    if (pendingSpace) out.append(' ')
                    pendingSpace = false
                    out.append(shown)
                    if (pair) out.append(text[i + 1])
                }
            }
            i += step
        }
        return out.toString()
    }

    private fun isBlankLike(c: Char): Boolean =
        c.isWhitespace() || c == '\u00A0' || c == '\u0085' || c == '\u2028' || c == '\u2029' || c == '\u200B' || c == '\uFEFF'

    private fun isDropped(c: Char): Boolean =
        Character.isISOControl(c) || c == '\u200E' || c == '\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'
}
