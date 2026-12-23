package com.copi.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewTest {
    private val ell = Preview.ELLIPSIS

    @Test
    fun `short text is shown as is`() {
        assertEquals("hello world", Preview.of("hello world", 200))
        assertEquals("", Preview.of("", 200))
    }

    @Test
    fun `whitespace and line breaks collapse into one space`() {
        val table = listOf(
            "a\nb" to "a b",
            "a\r\n\r\nb" to "a b",
            "a \t \n b" to "a b",
            "\n\n  a  \n" to "a",
            "a\u2028b\u2029c\u0085d" to "a b c d",
            "a\u00A0\u00A0b" to "a b",
            "   " to "",
        )
        for ((input, expected) in table) assertEquals(expected, Preview.of(input, 200), input.replace("\n", "\\n"))
    }

    @Test
    fun `control characters are dropped`() {
        assertEquals("ab", Preview.of("a\u0000\u0001\u007Fb", 200))
        assertEquals("a[31mb", Preview.of("a\u001B[31mb", 200))
        assertEquals("ab", Preview.of("a\u0007\u0008\u009Fb", 200))
    }

    @Test
    fun `bidirectional controls that could disguise the text are dropped`() {
        val rlo = "\u202E"
        assertEquals("gpj.exe", Preview.of("${rlo}gpj.exe", 200))
        for (c in listOf('\u200E', '\u200F', '\u202A', '\u202B', '\u202C', '\u202D', '\u202E', '\u2066', '\u2067', '\u2068', '\u2069')) {
            assertEquals("ab", Preview.of("a${c}b", 200), "U+%04X".format(c.code))
        }
    }

    @Test
    fun `an unpaired surrogate becomes the replacement character`() {
        assertEquals("a\uFFFDb\uFFFD", Preview.of("a\uD800b\uDC00", 200))
        assertEquals("\uFFFD", Preview.of("\uD83C", 200)) // a high surrogate at the very end
    }

    @Test
    fun `truncation adds an ellipsis and counts chars`() {
        assertEquals("abcde$ell", Preview.of("abcdefgh", 5))
        assertEquals("abcde", Preview.of("abcde", 5)) // exactly max: nothing cut, no ellipsis
        assertEquals("a$ell", Preview.of("abc", 1))
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        val party = "\uD83C\uDF89"
        // max falls in the middle of the second emoji: the whole emoji is left out
        assertEquals("ab$party$ell", Preview.of("ab${party}${party}c", 4))
        assertEquals("ab$party$party", Preview.of("ab${party}${party}", 6)) // fits exactly, nothing cut
        val cut = Preview.of(party.repeat(10), 5)
        assertEquals(party.repeat(2) + ell, cut)
        for (max in 1..12) {
            val result = Preview.of(party.repeat(10) + "x", max).removeSuffix(ell)
            assertEquals(0, result.length % 2, "max=$max must leave whole emoji only")
            assertTrue(result.length <= max)
        }
    }

    @Test
    fun `the ellipsis is not added when only blanks follow the shown part`() {
        assertEquals("abc", Preview.of("abc   \n\n\t  ", 3))
        assertEquals("abc", Preview.of("abc\u202E\u0000", 3))
    }

    @Test
    fun `a collapsed space counts towards the limit`() {
        assertEquals("a b$ell", Preview.of("a b c", 3))
        assertEquals("a$ell", Preview.of("a b", 2)) // the space would fit, the b would not
    }

    @Test
    fun `a very long text yields a short preview`() {
        val long = "x".repeat(5_000_000)
        val preview = Preview.of(long, 200)
        assertEquals(201, preview.length)
        assertTrue(preview.endsWith(ell))
        assertFalse(preview.dropLast(1).contains(ell))
    }

    @Test
    fun `max must be positive`() {
        assertFailsWith<IllegalArgumentException> { Preview.of("a", 0) }
    }
}
