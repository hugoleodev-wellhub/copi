package com.copi.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClipboardCodecTest {
    private fun roundTrip(message: ClipboardMessage): ClipboardMessage =
        ClipboardCodec.readMessage(ByteArrayInputStream(ClipboardCodec.encode(message)))

    private fun frameOf(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    private fun decodeJson(json: String): ClipboardMessage =
        ClipboardCodec.readMessage(ByteArrayInputStream(frameOf(json)))

    private fun lengthPrefix(length: Long): ByteArray =
        ByteBuffer.allocate(4).putInt(length.toInt()).array()

    /** Hands out at most one byte per read call. */
    private class OneByteAtATime(private val bytes: ByteArray) : InputStream() {
        private var pos = 0
        override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (len == 0) 0 else read().let { if (it < 0) -1 else { b[off] = it.toByte(); 1 } }
    }

    // --- round trips -------------------------------------------------------------------------

    @Test
    fun `text round trips`() {
        val m = ClipboardMessage(ClipboardContent.Text("hi"), 1766400000, "android-1")
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `non-ASCII and escaped text round trips`() {
        val text = "h\u00e9llo \u4e16\u754c \uD83C\uDF89 \"q\" \\ / \n\r\t\u0001\u007f end"
        val m = ClipboardMessage(ClipboardContent.Text(text), 1, null)
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `empty text round trips`() {
        val m = ClipboardMessage(ClipboardContent.Text(""), 0, "")
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `image round trips`() {
        val m = ClipboardMessage(ClipboardContent.Image("iVBORw0KGgo=", 640, 480), 1766400001, "x")
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `html round trips`() {
        val m = ClipboardMessage(ClipboardContent.Html("<b>caf\u00e9</b>", "caf\u00e9"), 2, "x")
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `client id absent, null and present`() {
        assertEquals(null, roundTrip(ClipboardMessage(ClipboardContent.Text("a"), 1, null)).clientId)
        assertEquals("c", roundTrip(ClipboardMessage(ClipboardContent.Text("a"), 1, "c")).clientId)
        assertEquals(null, decodeJson("""{"content":{"Text":"a"},"timestamp":1}""").clientId)
        assertEquals(null, decodeJson("""{"content":{"Text":"a"},"timestamp":1,"client_id":null}""").clientId)
        assertEquals("c", decodeJson("""{"content":{"Text":"a"},"timestamp":1,"client_id":"c"}""").clientId)
    }

    @Test
    fun `html with missing text defaults to empty`() {
        val m = decodeJson("""{"content":{"Html":{"html":"<i>x</i>"}},"timestamp":1,"client_id":null}""")
        assertEquals(ClipboardContent.Html("<i>x</i>", ""), m.content)
    }

    @Test
    fun `timestamp keeps full Long range`() {
        val m = ClipboardMessage(ClipboardContent.Text("t"), Long.MAX_VALUE, null)
        assertEquals(m, roundTrip(m))
    }

    @Test
    fun `encode emits the serde field order with null client id`() {
        val body = ClipboardCodec.encodeBody(ClipboardMessage(ClipboardContent.Text("hi"), 5, null))
        assertEquals("""{"content":{"Text":"hi"},"timestamp":5,"client_id":null}""", body.toString(Charsets.UTF_8))
    }

    @Test
    fun `encode prefixes the body length big-endian`() {
        val frame = ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Text("hi"), 5, null))
        val body = ClipboardCodec.encodeBody(ClipboardMessage(ClipboardContent.Text("hi"), 5, null))
        assertEquals(body.size, ByteBuffer.wrap(frame, 0, 4).getInt())
        assertEquals(4 + body.size, frame.size)
    }

    @Test
    fun `writeMessage writes the same bytes as encode`() {
        val m = ClipboardMessage(ClipboardContent.Text("hi"), 5, "a")
        val out = ByteArrayOutputStream()
        ClipboardCodec.writeMessage(out, m)
        assertTrue(ClipboardCodec.encode(m).contentEquals(out.toByteArray()))
    }

    @Test
    fun `several frames can be read back to back`() {
        val a = ClipboardMessage(ClipboardContent.Text("a"), 1, null)
        val b = ClipboardMessage(ClipboardContent.Text("b"), 2, "x")
        val input = ByteArrayInputStream(ClipboardCodec.encode(a) + ClipboardCodec.encode(b))
        assertEquals(a, ClipboardCodec.readMessage(input))
        assertEquals(b, ClipboardCodec.readMessage(input))
        assertFailsWith<EOFException> { ClipboardCodec.readMessage(input) }
    }

    @Test
    fun `encode rejects a negative timestamp`() {
        assertFailsWith<IllegalArgumentException> {
            ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Text("a"), -1, null))
        }
    }

    // --- framing -----------------------------------------------------------------------------

    @Test
    fun `partial reads of one byte at a time`() {
        val m = ClipboardMessage(ClipboardContent.Text("h\u00e9llo"), 9, "c")
        assertEquals(m, ClipboardCodec.readMessage(OneByteAtATime(ClipboardCodec.encode(m))))
    }

    @Test
    fun `EOF before any byte`() {
        assertFailsWith<EOFException> { ClipboardCodec.readMessage(ByteArrayInputStream(ByteArray(0))) }
    }

    @Test
    fun `EOF in the middle of the length prefix`() {
        val e = assertFailsWith<EOFException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(byteArrayOf(0, 0, 1)))
        }
        assertTrue("length prefix" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `EOF in the middle of the body`() {
        val frame = ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Text("hello"), 1, null))
        val e = assertFailsWith<EOFException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(frame.copyOf(frame.size - 1)))
        }
        assertTrue("message body" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `length zero is rejected`() {
        val e = assertFailsWith<ProtocolException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(lengthPrefix(0)))
        }
        assertTrue("0" in e.message.orEmpty())
    }

    @Test
    fun `length above the limit is rejected before reading the body`() {
        // No body bytes follow: a length check that read first would fail with EOF instead.
        assertFailsWith<ProtocolException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(lengthPrefix(10_000_001)))
        }
    }

    @Test
    fun `length with the high bit set is rejected, not treated as negative`() {
        assertFailsWith<ProtocolException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(lengthPrefix(0xFFFF_FFFFL)))
        }
    }

    @Test
    fun `length of exactly 10_000_000 passes the length check`() {
        // Prefix only: the check passes, so the failure is the missing body (EOF), not an invalid length.
        assertFailsWith<EOFException> {
            ClipboardCodec.readMessage(ByteArrayInputStream(lengthPrefix(10_000_000)))
        }
    }

    @Test
    fun `a real 10_000_000 byte message is accepted`() {
        val head = """{"content":{"Text":""""
        val tail = """"},"timestamp":1,"client_id":null}"""
        val padding = "a".repeat(10_000_000 - head.length - tail.length)
        val json = head + padding + tail
        assertEquals(10_000_000, json.length)
        val m = decodeJson(json)
        assertEquals(padding, (m.content as ClipboardContent.Text).text)
    }

    @Test
    fun `encode rejects a message larger than the limit`() {
        val big = ClipboardMessage(ClipboardContent.Text("a".repeat(10_000_000)), 1, null)
        assertFailsWith<ProtocolException> { ClipboardCodec.encode(big) }
    }

    // --- malformed bodies ----------------------------------------------------------------------

    @Test
    fun `invalid JSON`() {
        assertFailsWith<ProtocolException> { decodeJson("{not json") }
    }

    @Test
    fun `invalid UTF-8 body`() {
        val body = byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte())
        val frame = ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
        assertFailsWith<ProtocolException> { ClipboardCodec.readMessage(ByteArrayInputStream(frame)) }
    }

    @Test
    fun `JSON that is not an object`() {
        assertFailsWith<ProtocolException> { decodeJson("[1,2]") }
    }

    @Test
    fun `unknown variant tag`() {
        val e = assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Video":"x"},"timestamp":1}""") }
        assertTrue("Video" in e.message.orEmpty())
    }

    @Test
    fun `content with two variants`() {
        assertFailsWith<ProtocolException> {
            decodeJson("""{"content":{"Text":"a","Html":{"html":"b"}},"timestamp":1}""")
        }
    }

    @Test
    fun `missing required fields`() {
        assertFailsWith<ProtocolException> { decodeJson("""{"timestamp":1}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"}}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Image":{"data":"x","width":1}},"timestamp":1}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Html":{"text":"x"}},"timestamp":1}""") }
    }

    @Test
    fun `wrong field types`() {
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":5},"timestamp":1}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":"1"}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":1.5}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":-1}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":1,"client_id":7}""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Html":{"html":"a","text":null}},"timestamp":1}""") }
    }

    @Test
    fun `timestamp above Long range is rejected`() {
        assertFailsWith<ProtocolException> {
            decodeJson("""{"content":{"Text":"a"},"timestamp":18446744073709551615}""")
        }
    }

    @Test
    fun `unknown fields are ignored at every level`() {
        val m = decodeJson(
            """{"content":{"Html":{"html":"h","text":"t","extra":1}},"timestamp":3,"client_id":"c","v":2,"meta":{"a":[1]}}""",
        )
        assertEquals(ClipboardMessage(ClipboardContent.Html("h", "t"), 3, "c"), m)
    }
}
