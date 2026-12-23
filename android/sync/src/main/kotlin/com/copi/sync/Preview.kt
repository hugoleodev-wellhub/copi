package com.copi.sync

/**
 * What [Preview.of] made of a text.
 *
 * "Characters" are Unicode code points (a surrogate pair is one, a lone surrogate is one, a CR LF pair is two),
 * the unit a person counts in; every number except [text] describes the WHOLE input, not only the part shown.
 *
 * @property text the excerpt to display, at most `max` UTF-16 chars plus [Preview.ELLIPSIS] when [truncated]
 * @property shownChars how many characters of the input the excerpt represents (always a prefix of it)
 * @property totalChars how many characters the input has
 * @property lineCount how many lines the input has: its line breaks (`\n`, `\r\n` or `\r`), plus one when text
 *   follows the last break. `""` has 0, `"a"` 1, `"a\n"` 1, `"a\nb"` 2, `"\n"` 1.
 * @property hiddenCount characters shown as [Preview.HIDDEN_MARKER] because they would otherwise be invisible
 *   or unpredictable on screen (see [Preview.of]); counts those beyond the excerpt too
 * @property unusualSpaceCount spaces other than U+0020 (shown as [Preview.SPACE_MARKER]), also over the whole input
 * @property truncated the excerpt stops before the end of the input
 */
public data class PreviewResult(
    val text: String,
    val shownChars: Int,
    val totalChars: Int,
    val lineCount: Int,
    val hiddenCount: Int,
    val unusualSpaceCount: Int,
    val truncated: Boolean,
) {
    /** Characters of the input that the excerpt does not show. */
    val notShownChars: Int get() = totalChars - shownChars
}

/**
 * A safe-to-display excerpt of text that came from somewhere the user does not control (the share
 * confirmation shows it so the user can decide whether to send). It **makes invisible and multi-line content
 * visible**: it does not, and cannot, guarantee that what is shown reads the way its author meant.
 *
 * **Accepted residual risk: homoglyphs.** Letters from other scripts that look like Latin ones (Cyrillic
 * "а" for "a", Greek "ο" for "o") are ordinary visible characters and are shown as they are. Telling them
 * apart needs a confusables table and still guesses; this class does not try, so a lookalike URL or command
 * can pass for another. The same goes for the marker characters themselves: a text may contain a literal
 * "▯" or "⏎", so the numbers in [PreviewResult] (counted from the input, not from the excerpt) are what to
 * trust, and the dialog shows them.
 */
public object Preview {
    /** The ellipsis appended to a truncated preview. */
    public const val ELLIPSIS: String = "\u2026"

    /** Shown in place of a character that would be invisible or unpredictable (U+25AF). */
    public const val HIDDEN_MARKER: Char = '\u25AF'

    /** Shown in place of each line break (U+23CE). */
    public const val LINE_MARKER: Char = '\u23CE'

    /** Shown in place of a space other than U+0020 (U+00B7). */
    public const val SPACE_MARKER: Char = '\u00B7'

    /** Shown in place of a tab (U+2192). */
    public const val TAB_MARKER: Char = '\u2192'

    private const val ZWJ = 0x200D
    private const val VARIATION_SELECTOR_16 = 0xFE0F

    /** The number of characters (code points) in [text], the unit used by [PreviewResult]. */
    public fun characterCount(text: CharSequence): Int = Character.codePointCount(text, 0, text.length)

    /**
     * An excerpt of [text] of at most [max] UTF-16 chars (the ellipsis, added only when real content was left
     * out, comes on top), cut on a code point boundary: a surrogate pair is never split. Every character is
     * classified by **code point**, never by UTF-16 char, and shown as follows:
     *
     * - Line breaks (`\n`, `\r\n`, `\r`) become one [LINE_MARKER] each, so multi-line text is visibly so.
     * - A tab becomes [TAB_MARKER]; a space (U+0020) stays; any other space separator (no-break space, the
     *   U+2000 block, U+202F, U+205F, U+3000) becomes [SPACE_MARKER] and is counted as an unusual space.
     * - Characters of general category Cf (format: zero-width and joiner characters, bidirectional controls,
     *   the U+E0000 "tag" block used to smuggle invisible ASCII, soft hyphen, ...), Cc (controls), Co (private
     *   use), Cn (unassigned, including noncharacters) and lone surrogates become one [HIDDEN_MARKER] each and
     *   are counted. So do these, which are invisible or blank without being Cf: U+034F, U+115F, U+1160,
     *   U+17B4, U+17B5, U+180B..U+180F, U+2800 (blank braille), U+3164, U+FFA0, the variation selectors
     *   U+FE00..U+FE0F and U+E0100..U+E01EF, and U+0085, U+2028, U+2029 (line separators the platform's own
     *   line handling may or may not honour, so they are not treated as line breaks).
     * - Everything else is shown as it is, including a valid surrogate pair such as an emoji.
     *
     * **Emoji.** A zero-width joiner (U+200D) is Cf, and U+FE0F (emoji presentation) is a variation selector, so
     * by the rules above both would be marked, and a family emoji or a heart would look suspicious. They are
     * kept as they are, uncounted, only in these exact spots: U+FE0F right after an emoji base character, and a
     * U+200D right after an emoji base (or after such a U+FE0F) and right before another emoji base. "Emoji
     * base" is a fixed list of ranges (see [isEmojiBase]), deliberately conservative: pictographs from U+1F000
     * to U+1FAFF, the miscellaneous symbols and dingbats U+2600..U+27BF, arrows, keyboard and geometric symbols,
     * and a few legacy ones. Anywhere else a joiner is marked, so at most one joiner per gap between two emoji
     * can hide in a text, and only a text that already is emoji. The price: such a gap can still carry a bit of
     * invisible information, and a keycap sequence (digit, U+FE0F, U+20E3) shows a marker.
     *
     * The whole input is scanned once for the counts (so a hidden tail beyond the excerpt is still reported);
     * only the excerpt is built, so memory does not depend on the input's length.
     *
     * @throws IllegalArgumentException [max] is not positive
     */
    public fun of(text: CharSequence, max: Int): PreviewResult {
        require(max >= 1) { "max must be at least 1" }
        val out = StringBuilder(minOf(max, text.length) + 1)
        var total = 0
        var shown = 0
        var breaks = 0
        var segmentHasText = false
        var hidden = 0
        var spaces = 0
        var full = false
        var last = Last.OTHER
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            var width = Character.charCount(cp)
            var units = 1
            val display: Int
            var next = Last.OTHER
            when {
                cp == '\n'.code || cp == '\r'.code -> {
                    if (cp == '\r'.code && i + 1 < text.length && text[i + 1] == '\n') {
                        width = 2
                        units = 2
                    }
                    breaks++
                    segmentHasText = false
                    display = LINE_MARKER.code
                }
                else -> {
                    segmentHasText = true
                    when {
                        cp == '\t'.code -> display = TAB_MARKER.code
                        cp == ' '.code -> display = cp
                        cp == VARIATION_SELECTOR_16 && last == Last.BASE -> {
                            display = cp
                            next = Last.SELECTOR
                        }
                        cp == ZWJ && last != Last.OTHER && followedByEmojiBase(text, i + width) -> display = cp
                        isHidden(cp) -> {
                            hidden++
                            display = HIDDEN_MARKER.code
                        }
                        Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() -> {
                            spaces++
                            display = SPACE_MARKER.code
                        }
                        else -> {
                            display = cp
                            if (isEmojiBase(cp)) next = Last.BASE
                        }
                    }
                }
            }
            last = next
            total += units
            if (!full && out.length + Character.charCount(display) <= max) {
                out.appendCodePoint(display)
                shown += units
            } else {
                full = true
            }
            i += width
        }
        val truncated = shown < total
        if (truncated) out.append(ELLIPSIS)
        val lines = breaks + if (segmentHasText) 1 else 0
        return PreviewResult(out.toString(), shown, total, lines, hidden, spaces, truncated)
    }

    private enum class Last { OTHER, BASE, SELECTOR }

    private fun followedByEmojiBase(text: CharSequence, index: Int): Boolean =
        index < text.length && isEmojiBase(Character.codePointAt(text, index))

    private fun isHidden(cp: Int): Boolean {
        if (cp in INVISIBLE_RANGES) return true
        return when (Character.getType(cp).toByte()) {
            Character.FORMAT, Character.UNASSIGNED, Character.PRIVATE_USE, Character.SURROGATE, Character.CONTROL -> true
            else -> false
        }
    }

    /** True for the code points treated as an emoji base (see [of]). A fixed, conservative list of ranges. */
    internal fun isEmojiBase(cp: Int): Boolean = EMOJI_BASES.any { cp in it }

    private operator fun List<IntRange>.contains(cp: Int): Boolean = any { cp in it }

    /** Invisible or blank but not Cf/Cc/Co/Cn, see [of]. */
    private val INVISIBLE_RANGES: List<IntRange> = listOf(
        0x0085..0x0085, 0x034F..0x034F, 0x115F..0x1160, 0x17B4..0x17B5, 0x180B..0x180F,
        0x2028..0x2029, 0x2800..0x2800, 0x3164..0x3164, 0xFE00..0xFE0F, 0xFFA0..0xFFA0, 0xE0100..0xE01EF,
    )

    private val EMOJI_BASES: List<IntRange> = listOf(
        0x00A9..0x00A9, 0x00AE..0x00AE, 0x203C..0x203C, 0x2049..0x2049, 0x2122..0x2122, 0x2139..0x2139,
        0x2194..0x21AA, 0x231A..0x23FF, 0x24C2..0x24C2, 0x25AA..0x25FE, 0x2600..0x27BF, 0x2934..0x2935,
        0x2B05..0x2B55, 0x1F000..0x1FAFF,
    )
}
