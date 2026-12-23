package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.sync.ClipTextDecision.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ClipTextDecisionTest {
    private val plain = listOf("text/plain")
    private val html = listOf("text/html")
    private val both = listOf("text/plain", "text/html")

    private fun decide(
        mime: List<String> = plain,
        text: CharSequence? = "hello",
        uri: Boolean = false,
        sensitive: Boolean = false,
        hasItem: Boolean = true,
    ) = ClipTextDecision.decide(hasItem, mime, text, uri, sensitive)

    private fun refused(outcome: SendOutcome) = Decision.Refuse(outcome)

    @Test
    fun `a text item is sent as it is`() {
        val sent = assertIs<Decision.Send>(decide(plain, "  keep my spaces\n"))
        assertEquals("  keep my spaces\n", sent.text.toString())
    }

    @Test
    fun `an html item with its text fallback sends the fallback`() {
        assertEquals("fallback", assertIs<Decision.Send>(decide(html, "fallback")).text.toString())
        assertEquals("fallback", assertIs<Decision.Send>(decide(both, "fallback")).text.toString())
    }

    @Test
    fun `text and a uri together send the text`() {
        assertEquals("note", assertIs<Decision.Send>(decide(plain, "note", uri = true)).text.toString())
    }

    @Test
    fun `refusals, case by case`() {
        val table = listOf(
            "no clip or no item" to (decide(hasItem = false) to SendOutcome.EMPTY),
            "uri only, typed text/plain by its provider (a copied text file)" to (decide(plain, null, uri = true) to SendOutcome.NOT_TEXT),
            "uri only, typed text/html" to (decide(html, null, uri = true) to SendOutcome.NOT_TEXT),
            "uri with blank text" to (decide(plain, "  ", uri = true) to SendOutcome.NOT_TEXT),
            "uri with empty text" to (decide(plain, "", uri = true) to SendOutcome.NOT_TEXT),
            "html without a text fallback" to (decide(html, null) to SendOutcome.NOT_TEXT),
            "plain item with no text and no uri" to (decide(plain, null) to SendOutcome.EMPTY),
            "plain and html with no text" to (decide(both, null) to SendOutcome.EMPTY),
            "empty text" to (decide(plain, "") to SendOutcome.EMPTY),
            "blank text" to (decide(plain, " \n\t\u00A0") to SendOutcome.EMPTY),
            "html with blank fallback" to (decide(html, "   ") to SendOutcome.EMPTY),
            "image" to (decide(listOf("image/png"), null, uri = true) to SendOutcome.NOT_TEXT),
            "an intent item" to (decide(listOf("text/vnd.android.intent"), null) to SendOutcome.NOT_TEXT),
            "no mime types at all" to (decide(emptyList(), "hello") to SendOutcome.NOT_TEXT),
            "non-text type even with text" to (decide(listOf("application/json"), "{}") to SendOutcome.NOT_TEXT),
            "too long" to (decide(plain, "a".repeat(ClipboardCodec.MAX_FRAME_LENGTH + 1)) to SendOutcome.TOO_LARGE),
            "sensitive text" to (decide(plain, "hunter2", sensitive = true) to SendOutcome.SENSITIVE),
            "sensitive html" to (decide(html, "hunter2", sensitive = true) to SendOutcome.SENSITIVE),
            "sensitive wins over everything else" to (decide(listOf("image/png"), null, uri = true, sensitive = true) to SendOutcome.SENSITIVE),
        )
        for ((name, pair) in table) assertEquals(refused(pair.second), pair.first, name)
    }

    @Test
    fun `no item is empty even when flagged sensitive`() {
        assertEquals(refused(SendOutcome.EMPTY), decide(hasItem = false, sensitive = true))
    }

    @Test
    fun `text at exactly the limit is not refused here`() {
        assertIs<Decision.Send>(decide(plain, "a".repeat(ClipboardCodec.MAX_FRAME_LENGTH)))
    }

    @Test
    fun `a text under a uri is never read, the decision needs no content access`() {
        // The item's text is passed as null for a uri-only item; a CharSequence that throws proves that the
        // decision does not look inside a text it refuses on other grounds.
        val bomb = object : CharSequence {
            override val length: Int get() = throw AssertionError("must not be read")
            override fun get(index: Int): Char = throw AssertionError("must not be read")
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = throw AssertionError("must not be read")
        }
        assertEquals(refused(SendOutcome.SENSITIVE), decide(plain, bomb, sensitive = true))
        assertEquals(refused(SendOutcome.NOT_TEXT), decide(listOf("image/png"), bomb))
        assertEquals(refused(SendOutcome.EMPTY), decide(plain, bomb, hasItem = false))
    }
}
