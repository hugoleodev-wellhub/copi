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
        assertFailsWith<ProtocolException> {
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
        // The tag itself is peer-controlled and must not be echoed (see `no decode error carries input`).
        val e = assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Video":"x"},"timestamp":1}""") }
        assertTrue("unknown key in 'content'" in e.message.orEmpty(), e.message)
        assertTrue("Video" !in e.message.orEmpty(), e.message)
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

    // --- limits aligned with the server (u32 dimensions, u64 timestamp) ------------------------

    @Test
    fun `image dimensions use the full u32 range`() {
        val m = ClipboardMessage(ClipboardContent.Image("x", 4_294_967_295L, 0), 1, null)
        assertEquals(m, roundTrip(m))
        val decoded = decodeJson("""{"content":{"Image":{"data":"x","width":4294967295,"height":2147483648}},"timestamp":1}""")
        assertEquals(ClipboardContent.Image("x", 4_294_967_295L, 2_147_483_648L), decoded.content)
    }

    @Test
    fun `image dimensions outside u32 are rejected on decode`() {
        for (bad in listOf("4294967296", "-1", "1.0", "1e2", "\"1\"", "null", "[1]", "18446744073709551615")) {
            assertFailsWith<ProtocolException>("width=$bad") {
                decodeJson("""{"content":{"Image":{"data":"x","width":$bad,"height":1}},"timestamp":1}""")
            }
            assertFailsWith<ProtocolException>("height=$bad") {
                decodeJson("""{"content":{"Image":{"data":"x","width":1,"height":$bad}},"timestamp":1}""")
            }
        }
    }

    @Test
    fun `number forms serde rejects are rejected for the timestamp too`() {
        for (bad in listOf("1e2", "1E2", "10e-1", "+1", "\"5\"", "null", "true", "[]", "{}", "1.0")) {
            assertFailsWith<ProtocolException>("timestamp=$bad") {
                decodeJson("""{"content":{"Text":"a"},"timestamp":$bad}""")
            }
        }
    }

    @Test
    fun `encode rejects image dimensions outside u32 with ProtocolException`() {
        for ((w, h) in listOf(-1L to 1L, 1L to -1L, 4_294_967_296L to 1L, 1L to 4_294_967_296L, Long.MAX_VALUE to 0L)) {
            assertFailsWith<ProtocolException>("$w x $h") {
                ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Image("x", w, h), 1, null))
            }
        }
    }

    @Test
    fun `writeMessage throws ProtocolException and writes nothing for an invalid or oversized message`() {
        val out = ByteArrayOutputStream()
        assertFailsWith<ProtocolException> {
            ClipboardCodec.writeMessage(out, ClipboardMessage(ClipboardContent.Text("a"), -1, null))
        }
        assertFailsWith<ProtocolException> {
            ClipboardCodec.writeMessage(out, ClipboardMessage(ClipboardContent.Text("a".repeat(10_000_000)), 1, null))
        }
        assertEquals(0, out.size())
    }

    // --- lone surrogates -----------------------------------------------------------------------

    @Test
    fun `unpaired surrogates are replaced by U+FFFD on encode, in every string`() {
        val m = ClipboardMessage(ClipboardContent.Text("a\uD800b\uDC00c\uD83C\uDF89d\uD800"), 1, "id\uDFFF")
        val body = ClipboardCodec.encodeBody(m).toString(Charsets.UTF_8)
        assertEquals(
            "{\"content\":{\"Text\":\"a\uFFFDb\uFFFDc\uD83C\uDF89d\uFFFD\"},\"timestamp\":1,\"client_id\":\"id\uFFFD\"}",
            body,
        )
        val html = ClipboardCodec.encodeBody(ClipboardMessage(ClipboardContent.Html("\uD800", "\uDC00\uD800"), 1, null))
        assertEquals(
            "{\"content\":{\"Html\":{\"html\":\"\uFFFD\",\"text\":\"\uFFFD\uFFFD\"}},\"timestamp\":1,\"client_id\":null}",
            html.toString(Charsets.UTF_8),
        )
        val image = ClipboardCodec.encodeBody(ClipboardMessage(ClipboardContent.Image("\uD800", 1, 1), 1, null))
        assertTrue("\"data\":\"\uFFFD\"" in image.toString(Charsets.UTF_8))
    }

    @Test
    fun `valid surrogate pairs survive encode untouched`() {
        val m = ClipboardMessage(ClipboardContent.Text("\uD83C\uDF89\uD83C\uDF89"), 1, null)
        assertEquals(m, roundTrip(m))
    }

    // --- content must hold exactly one variant -------------------------------------------------

    @Test
    fun `content must hold exactly one non-null variant and nothing else`() {
        val bad = listOf(
            """{"content":{},"timestamp":1}""",
            """{"content":null,"timestamp":1}""",
            """{"content":{"Text":null},"timestamp":1}""",
            """{"content":{"Text":"a","Html":null},"timestamp":1}""",
            """{"content":{"Text":"a","Text":"b"},"timestamp":1}""",
            """{"content":{"Text":"a","Video":1},"timestamp":1}""",
            """{"content":{"Text":"a","Image":{"data":"x","width":1,"height":1}},"timestamp":1}""",
            """{"content":{"text":"a"},"timestamp":1}""",
            """{"content":"Text","timestamp":1}""",
            """{"content":["Text","a"],"timestamp":1}""",
            """{"content":{"Text":["a"]},"timestamp":1}""",
            """{"content":{"Image":"x"},"timestamp":1}""",
            """{"content":{"Html":["x"]},"timestamp":1}""",
        )
        for (json in bad) assertFailsWith<ProtocolException>(json) { decodeJson(json) }
    }

    @Test
    fun `trailing data after the object is rejected`() {
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":1} x""") }
        assertFailsWith<ProtocolException> { decodeJson("""{"content":{"Text":"a"},"timestamp":1}{}""") }
    }

    @Test
    fun `decode errors name the failed rule or field`() {
        fun messageOf(json: String): String = assertFailsWith<ProtocolException> { decodeJson(json) }.message.orEmpty()
        assertTrue("missing required field(s) 'content'" in messageOf("""{"timestamp":1}"""))
        assertTrue("'timestamp'" in messageOf("""{"content":{"Text":"a"}}"""))
        assertTrue("field 'timestamp' must be an integer literal" in messageOf("""{"content":{"Text":"a"},"timestamp":1e2}"""))
        assertTrue("field 'Image.width' must be an integer literal" in messageOf(
            """{"content":{"Image":{"data":"x","width":"1","height":1}},"timestamp":1}""",
        ))
        assertTrue("field 'Image.height' must be between 0 and 4294967295" in messageOf(
            """{"content":{"Image":{"data":"x","width":1,"height":4294967296}},"timestamp":1}""",
        ))
        assertTrue("'content' must have exactly one variant, found none" in messageOf("""{"content":{},"timestamp":1}"""))
        assertTrue("'content' must have exactly one variant" in messageOf("""{"content":{"Text":"a","Html":{"html":"b"}},"timestamp":1}"""))
        assertTrue("'timestamp' must be non-negative" in messageOf("""{"content":{"Text":"a"},"timestamp":-1}"""))
        assertTrue("not valid UTF-8" in assertFailsWith<ProtocolException> {
            ClipboardCodec.decodeBody(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28))
        }.message.orEmpty())
        assertTrue("malformed JSON" in messageOf("{not json"))
    }

    /** Peer-controlled text that must never come back out of an exception. */
    private val sentinel = "SECRETSENTINEL"

    private fun assertNoLeak(e: Throwable, label: String) {
        assertEquals(null, e.cause, "$label: cause")
        assertTrue(sentinel !in e.message.orEmpty(), "$label: message")
        assertTrue(sentinel !in e.toString(), "$label: toString")
        assertTrue(sentinel !in e.stackTraceToString(), "$label: stack trace")
        assertTrue(e.suppressed.isEmpty(), "$label: suppressed")
    }

    @Test
    fun `no decode error carries input`() {
        // kotlinx puts the whole frame in line 2 of its messages and echoes unknown key names; neither the
        // message nor the cause (including its own cause chain, printed as "Caused by:") may carry it.
        val s = sentinel
        val bodies = listOf(
            """{"content":{"Text":"$s"},"timestamp":"oops"}""", // text + bad timestamp
            """{"content":{"Text":"$s"},"timestamp":1.5}""",
            """{"content":{"Text":"$s"},"timestamp":1e2}""", // second numeric pass
            """{"content":{"Text":"$s"},"timestamp":-1}""",
            """{"content":{"Text":"$s"},"timestamp":99999999999999999999999}""",
            """{"content":{"Text":"$s"},"timestamp":$s}""",
            """{"content":{"$s":"x"},"timestamp":1}""", // unknown variant tag
            """{"content":{"Text":"a","$s":1},"timestamp":1}""", // extra key in content
            """{"content":{"Text":"a"},"timestamp":1,"$s":[}""", // unknown key, broken skipped value
            """{"content":{"Text":"a"},"timestamp":1,"$s":"unterminated}""",
            """{"content":{"Image":{"data":"$s","width":"1","height":1}},"timestamp":1}""", // image data + bad dim
            """{"content":{"Image":{"data":"$s","width":4294967296,"height":1}},"timestamp":1}""",
            """{"content":{"Image":{"data":"$s","width":1}},"timestamp":1}""", // missing field
            """{"content":{"Html":{"html":"<b>$s</b>","text":null}},"timestamp":1}""",
            """{"content":{"Html":{"html":"$s","text":5}},"timestamp":1}""",
            """{"content":{"Text":"a"},"timestamp":"x","client_id":"$s"}""",
            """{"content":{"Text":"a"},"timestamp":1,"client_id":{"$s":1}}""",
            """{"content":{"Text":"a"},"timestamp":1,"client_id":["$s"]}""",
            """{"content":{"Text":"$s","Html":{"html":"$s"}},"timestamp":1}""", // two variants
            """{"content":{"Text":"$s","Text":"$s"},"timestamp":1}""",
            """{"content":"$s","timestamp":1}""",
            """{"content":["$s"],"timestamp":1}""",
            """{"content":{"Text":"$s"},"timestamp":1} $s""", // trailing data
            """{"content":{"Text":"$s"},"timestamp":1,""", // truncated
            """{"content":{"Text":"$s""",
            """{"content":{"Text":"$s\q"},"timestamp":1}""", // bad escape
            """{'content':{'Text':'$s'},'timestamp':1}""",
            """{"timestamp":1,"client_id":"$s"}""",
            s,
        )
        for (json in bodies) {
            assertNoLeak(assertFailsWith<ProtocolException>(json) { decodeJson(json) }, json)
        }
        // Invalid UTF-8 right next to the sentinel.
        val tail = "\"},\"timestamp\":1}".toByteArray()
        val invalid = """{"content":{"Text":"$s""".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + tail
        assertNoLeak(assertFailsWith<ProtocolException> { ClipboardCodec.decodeBody(invalid) }, "invalid UTF-8")
        // Truncated frame bodies: the failure is EOF, whose message has sizes only.
        val frame = ClipboardCodec.encode(ClipboardMessage(ClipboardContent.Text(s), 1, s))
        assertNoLeak(assertFailsWith<EOFException> { ClipboardCodec.readMessage(ByteArrayInputStream(frame.copyOf(frame.size - 3))) }, "EOF")
    }

    @Test
    fun `no encode error carries input`() {
        val s = sentinel
        val bad = listOf(
            ClipboardMessage(ClipboardContent.Text(s), -1, s),
            ClipboardMessage(ClipboardContent.Image(s, -1, 1), 1, s),
            ClipboardMessage(ClipboardContent.Image(s, 1, 4_294_967_296L), 1, s),
            ClipboardMessage(ClipboardContent.Text(s.repeat(1_000_000)), 1, s), // over the size limit
        )
        for (m in bad) assertNoLeak(assertFailsWith<ProtocolException> { ClipboardCodec.encode(m) }, m.toString().take(60))
    }

    @Test
    fun `documented leniencies of the decoder`() {
        // Keep in sync with the KDoc of ClipboardCodec.decodeBody: serde rejects each of these.
        assertEquals(2L, decodeJson("""{"content":{"Text":"a"},"timestamp":1,"timestamp":2}""").timestamp)
        assertEquals(ClipboardContent.Text("a\tb"), decodeJson("{\"content\":{\"Text\":\"a\tb\"},\"timestamp\":1}").content)
        assertEquals(ClipboardContent.Text("a\uD800"), decodeJson("""{"content":{"Text":"a\ud800"},"timestamp":1}""").content)
        assertEquals(1L, decodeJson("""{"content":{"Text":"a"},"timestamp":01}""").timestamp)
        assertEquals(0L, decodeJson("""{"content":{"Text":"a"},"timestamp":-0}""").timestamp)
        assertEquals(1L, decodeJson("""{"content":{"Text":"a"},"timestamp":1,"x":[1,,2]}""").timestamp)
        // A missing comma between members is accepted at every object level (serde rejects it).
        assertEquals(1L, decodeJson("""{"content":{"Text":"a"} "timestamp":1}""").timestamp)
        assertEquals(1L, decodeJson("""{"content":{"Text":"a"},"timestamp":1 "client_id":"c"}""").timestamp)
        assertEquals(
            ClipboardContent.Image("d", 1, 2),
            decodeJson("""{"content":{"Image":{"data":"d" "width":1 "height":2}},"timestamp":1}""").content,
        )
        assertEquals(
            ClipboardContent.Html("h", "t"),
            decodeJson("""{"content":{"Html":{"html":"h" "text":"t"}},"timestamp":1}""").content,
        )
        assertEquals(1L, decodeJson("""{"content":{"Text":"a"},"timestamp":1,"x":{"a":1 "b":2}}""").timestamp)
        // Duplicate keys: last wins in the top-level object, in Image and in Html, and for a repeated top-level
        // `content`. Only a repeated or extra variant key INSIDE `content` is rejected (see the test below).
        assertEquals(ClipboardContent.Text("b"), decodeJson("""{"content":{"Text":"a"},"content":{"Text":"b"},"timestamp":1}""").content)
        assertEquals(
            ClipboardContent.Image("d2", 3, 4),
            decodeJson("""{"content":{"Image":{"data":"d","data":"d2","width":1,"width":3,"height":4}},"timestamp":1}""").content,
        )
        assertEquals(
            ClipboardContent.Html("h2", "t2"),
            decodeJson("""{"content":{"Html":{"html":"h","html":"h2","text":"t","text":"t2"}},"timestamp":1}""").content,
        )
        assertEquals("c2", decodeJson("""{"content":{"Text":"a"},"timestamp":1,"client_id":"c","client_id":"c2"}""").clientId)
    }
}
