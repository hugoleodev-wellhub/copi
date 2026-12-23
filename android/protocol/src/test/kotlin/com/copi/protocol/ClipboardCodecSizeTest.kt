package com.copi.protocol

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * A message whose strings cannot fit in a frame is rejected by a cheap length check, before the JSON tree and
 * the UTF-8 copy are built. The `:protocol` test task runs with a 256 MB heap (see `build.gradle.kts`): building
 * those copies for the huge messages below would not fit, so these tests only pass if the check comes first.
 */
class ClipboardCodecSizeTest {
    private val max = ClipboardCodec.MAX_FRAME_LENGTH
    private val sentinel = "SECRETSENTINEL"

    private fun assertRejectedCleanly(message: ClipboardMessage) {
        for (attempt in listOf<() -> Unit>({ ClipboardCodec.encodeBody(message) }, { ClipboardCodec.encode(message) })) {
            val e = assertFailsWith<MessageTooLargeException> { attempt() }
            assertNull(e.cause, "the error must not carry a cause")
            assertFalse(e.message!!.contains(sentinel), "the error must not quote the content")
            assertFalse(e.message!!.contains("aaaa"), "the error must not quote the content")
        }
    }

    @Test
    fun `a text far beyond the limit throws ProtocolException instead of running out of memory`() {
        // 80 million chars (80 MB): the JSON text and the UTF-8 copy on top of it would not fit in the 256 MB test heap.
        assertRejectedCleanly(ClipboardMessage(ClipboardContent.Text("a".repeat(80_000_000)), 1, "android-1"))
    }

    @Test
    fun `the strings of every content kind and the client id add up`() {
        val half = "a".repeat(max / 2 + 1)
        val table = listOf(
            "text, one more char than the limit" to ClipboardMessage(ClipboardContent.Text(sentinel + "a".repeat(max)), 1, null),
            "image data" to ClipboardMessage(ClipboardContent.Image(sentinel + "a".repeat(max), 1, 1), 1, null),
            "html and its text fallback together" to ClipboardMessage(ClipboardContent.Html(half, half), 1, null),
            "text plus a client id" to ClipboardMessage(ClipboardContent.Text("a".repeat(max)), 1, "x"),
            "html plus a client id" to ClipboardMessage(ClipboardContent.Html("a".repeat(max), ""), 1, "x"),
        )
        for ((name, message) in table) {
            try {
                assertRejectedCleanly(message)
            } catch (e: AssertionError) {
                throw AssertionError("case '$name': ${e.message}", e)
            }
        }
    }

    @Test
    fun `the error reports a lower bound made of numbers only`() {
        val e = assertFailsWith<MessageTooLargeException> {
            ClipboardCodec.encodeBody(ClipboardMessage(ClipboardContent.Text("a".repeat(max + 5)), 1, null))
        }
        assertEquals("Message body is at least ${max + 5} bytes, max is $max", e.message)
    }

    @Test
    fun `the strings of an html message are added up before the limit is checked`() {
        // Each string alone is exactly at the limit; only their sum is over it. This does NOT exercise the
        // Long arithmetic of the sum (that needs more than 2^31 chars in total, which no test heap holds): it
        // only pins that the sum, not each string, is what is compared with the limit.
        val big = "a".repeat(max)
        assertRejectedCleanly(ClipboardMessage(ClipboardContent.Html(big, big), 1, null))
    }

    @Test
    fun `a message that fits is encoded as before`() {
        val m = ClipboardMessage(ClipboardContent.Text("a".repeat(max / 2)), 1, "android-1")
        val body = ClipboardCodec.encodeBody(m)
        assertEquals(max / 2 + """{"content":{"Text":""},"timestamp":1,"client_id":"android-1"}""".length, body.size)
    }

    @Test
    fun `a message whose strings fit but whose UTF-8 does not still throws ProtocolException`() {
        // 4 million euro signs: 4 million chars (under the check) but 12 MB of UTF-8.
        // Only encode() enforces the byte limit; encodeBody() has no limit of its own beyond the length check.
        val e = assertFailsWith<MessageTooLargeException> {
            ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Text("\u20AC".repeat(4_000_000)), 1, null))
        }
        assertNull(e.cause)
    }

    @Test
    fun `writeMessage writes nothing for a message rejected by the length check`() {
        val out = ByteArrayOutputStream()
        assertFailsWith<MessageTooLargeException> {
            ClipboardCodec.writeMessage(out, ClipboardMessage(ClipboardContent.Text("a".repeat(max + 1)), 1, null))
        }
        assertEquals(0, out.size())
    }
}
