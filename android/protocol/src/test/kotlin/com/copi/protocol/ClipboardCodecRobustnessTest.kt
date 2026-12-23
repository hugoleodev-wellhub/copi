package com.copi.protocol

import java.io.IOException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * Hostile input: whatever the peer sends, decoding must either succeed or throw [ProtocolException]
 * (an [IOException]), with bounded memory and stack. Anything else (OutOfMemoryError,
 * StackOverflowError, a stray runtime exception) would take down the Android service.
 *
 * The `:protocol` test task runs with a 256 MB heap, see `build.gradle.kts`.
 */
class ClipboardCodecRobustnessTest {
    private companion object {
        const val SENTINEL = "SECRETSENTINEL"
    }

    private val validPrefix = """{"content":{"Text":"a"},"timestamp":1,"""

    private fun decode(json: String): ClipboardMessage = ClipboardCodec.decodeBody(json.toByteArray(Charsets.UTF_8))

    // --- stack depth ---------------------------------------------------------------------------

    @Test
    fun `unterminated deep nesting in an unknown field is a ProtocolException`() {
        assertFailsWith<ProtocolException> { decode(validPrefix + "\"x\":" + "[".repeat(100_000) + "}") }
        assertFailsWith<ProtocolException> { decode(validPrefix + "\"x\":" + "{\"a\":".repeat(100_000) + "}") }
    }

    @Test
    fun `balanced deep nesting in an unknown field does not overflow the stack`() {
        // Not checked against serde_json's behaviour for skipped fields here; we only require a clean
        // outcome: either it decodes (skipping uses no recursion) or it is a ProtocolException.
        val json = validPrefix + "\"x\":" + "[".repeat(100_000) + "]".repeat(100_000) + "}"
        val outcome = runCatching { decode(json) }
        outcome.exceptionOrNull()?.let { assertIs<ProtocolException>(it) }
    }

    @Test
    fun `deep nesting where a known field is expected is a ProtocolException`() {
        assertFailsWith<ProtocolException> { decode("""{"content":""" + "[".repeat(100_000) + "}") }
        assertFailsWith<ProtocolException> { decode("""{"content":{"Text":""" + "[".repeat(100_000) + "}}") }
    }

    // --- memory --------------------------------------------------------------------------------

    @Test
    fun `a 10 MB unknown array is skipped with bounded memory`() {
        val head = (validPrefix + "\"x\":[").toByteArray()
        val tail = "0]}".toByteArray()
        val elements = (ClipboardCodec.MAX_FRAME_LENGTH - head.size - tail.size) / 2 // "0," each
        val body = ByteArray(head.size + elements * 2 + tail.size)
        head.copyInto(body)
        for (i in 0 until elements) {
            body[head.size + 2 * i] = '0'.code.toByte()
            body[head.size + 2 * i + 1] = ','.code.toByte()
        }
        tail.copyInto(body, body.size - tail.size)
        assertEquals(ClipboardMessage(ClipboardContent.Text("a"), 1, null), ClipboardCodec.decodeBody(body))
    }

    @Test
    fun `a 10 MB unknown array of objects inside content is skipped with bounded memory`() {
        val head = """{"content":{"Image":{"data":"d","width":1,"height":2,"x":[""".toByteArray()
        val item = "{},".toByteArray()
        val tail = """{}]}},"timestamp":1}""".toByteArray()
        val count = (ClipboardCodec.MAX_FRAME_LENGTH - head.size - tail.size) / item.size
        val body = ByteArray(head.size + count * item.size + tail.size)
        head.copyInto(body)
        for (i in 0 until count) item.copyInto(body, head.size + i * item.size)
        tail.copyInto(body, body.size - tail.size)
        assertEquals(ClipboardMessage(ClipboardContent.Image("d", 1, 2), 1, null), ClipboardCodec.decodeBody(body))
    }

    @Test
    fun `a hostile array in a numeric field is rejected without building it`() {
        val head = """{"content":{"Text":"a"},"timestamp":[""".toByteArray()
        val body = head + ByteArray(ClipboardCodec.MAX_FRAME_LENGTH - head.size - 2) { if (it % 2 == 0) '0'.code.toByte() else ','.code.toByte() } + "0]}".toByteArray()
        assertFailsWith<ProtocolException> { ClipboardCodec.decodeBody(body) }
    }

    // --- exception surface ---------------------------------------------------------------------

    private val nasty = listOf(
        "",
        " ",
        "{",
        "}",
        "{}",
        "[]",
        "null",
        "true",
        "1",
        "\"s\"",
        "{\"content\":",
        "{\"content\":null,\"timestamp\":1}",
        "{\"content\":{},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1}garbage",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1}{}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":null}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1e2}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1.0}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":\"1\"}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":99999999999999999999999}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":-1}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":NaN}",
        "{\"content\":{\"Text\":[\"a\"]},\"timestamp\":1}",
        "{\"content\":{\"Text\":{\"a\":1}},\"timestamp\":1}",
        "{\"content\":{\"Text\":null},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\",\"Html\":null},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\",\"Text\":\"b\"},\"timestamp\":1}",
        "{\"content\":{\"Image\":{\"data\":\"x\",\"width\":4294967296,\"height\":1}},\"timestamp\":1}",
        "{\"content\":{\"Image\":{\"data\":\"x\",\"width\":-1,\"height\":1}},\"timestamp\":1}",
        "{\"content\":{\"Image\":{\"data\":\"x\",\"width\":1.5,\"height\":1}},\"timestamp\":1}",
        "{\"content\":{\"Image\":{\"data\":\"x\",\"width\":\"1\",\"height\":1}},\"timestamp\":1}",
        "{\"content\":{\"Image\":null},\"timestamp\":1}",
        "{\"content\":{\"Html\":\"x\"},\"timestamp\":1}",
        "{\"content\":{\"Html\":{\"html\":\"a\",\"text\":null}},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"client_id\":[]}",
        "{\"content\":{\"Text\":\"unterminated},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"bad \\q escape\"},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"bad \\u12 escape\"},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":[1,,2]}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":{\"a\"}}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":\"unterminated}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":[}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":]}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":{]}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\"",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":\\",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":\"\\",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1,\"x\":\"\\u",
        "\u0000",
        "{\u0000}",
        "\uFEFF{\"content\":{\"Text\":\"a\"},\"timestamp\":1}",
        "{'content':{'Text':'a'},'timestamp':1}",
        "{content:{Text:a},timestamp:1}",
        "// c\n{\"content\":{\"Text\":\"a\"},\"timestamp\":1}",
        "{\"content\":{\"Text\":\"a\"},\"timestamp\":1} // c",
    )

    private fun assertCleanOutcome(body: ByteArray, label: String) {
        try {
            ClipboardCodec.decodeBody(body)
        } catch (e: IOException) {
            assertIs<ProtocolException>(e, label)
            // The seeds below carry this sentinel in every kind of value: no failure may echo it, in the
            // message or in a cause chain (which `Throwable.printStackTrace` would print as "Caused by:").
            assertEquals(null, e.cause, "$label: cause")
            for (text in listOf(e.message.orEmpty(), e.toString(), e.stackTraceToString())) {
                assertFalse(SENTINEL in text, "$label: leaked the sentinel in: $text")
            }
        } catch (t: Throwable) {
            fail("$label threw ${t::class.qualifiedName}: ${t.message}")
        }
    }

    @Test
    fun `nasty inputs either decode or throw ProtocolException`() {
        for (input in nasty) assertCleanOutcome(input.toByteArray(Charsets.UTF_8), input.take(80))
    }

    @Test
    fun `nasty inputs outside ignored fields are rejected`() {
        // Entries with an unknown "x" field exercise the skipper, whose leniency is documented on decodeBody.
        for (input in nasty.filterNot { "\"x\"" in it }) {
            assertFailsWith<ProtocolException>(input.take(80)) { decode(input) }
        }
    }

    @Test
    fun `invalid UTF-8 byte sequences are ProtocolExceptions`() {
        val bad = listOf(
            byteArrayOf(0xFF.toByte()),
            byteArrayOf('{'.code.toByte(), 0xC0.toByte(), 0x80.toByte(), '}'.code.toByte()), // overlong
            byteArrayOf('{'.code.toByte(), 0xED.toByte(), 0xA0.toByte(), 0x80.toByte(), '}'.code.toByte()), // CESU surrogate
            byteArrayOf('{'.code.toByte(), 0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte(), '}'.code.toByte()),
            byteArrayOf('{'.code.toByte(), 0xE2.toByte(), 0x82.toByte()), // truncated sequence
        )
        for (b in bad) assertFailsWith<ProtocolException> { ClipboardCodec.decodeBody(b) }
    }

    @Test
    fun `random mutations of valid bodies never throw anything but ProtocolException`() {
        val seeds = listOf(
            ClipboardMessage(ClipboardContent.Text("h\u00e9llo \"q\" \\ \uD83C\uDF89 $SENTINEL"), 1766400000, "android-1"),
            ClipboardMessage(ClipboardContent.Image("iVBORw0KGgo=$SENTINEL", 640, 480), 1, null),
            ClipboardMessage(ClipboardContent.Html("<b>$SENTINEL</b>", "x$SENTINEL"), 2, SENTINEL),
        ).map { ClipboardCodec.encodeBody(it) } +
            listOf(
                """{"content":{"Text":"a","x":[1,{"y":null}]},"timestamp":3,"z":{"k":[[]]},"client_id":"c"}""".toByteArray(),
                """{"content":{"Text":"a"},"timestamp":3,"$SENTINEL":[1,{"$SENTINEL":"$SENTINEL"}],"client_id":"$SENTINEL"}""".toByteArray(),
            )
        val random = Random(42)
        repeat(30_000) { iteration ->
            val original = seeds[random.nextInt(seeds.size)]
            val mutated = when (random.nextInt(5)) {
                0 -> original.copyOf(random.nextInt(original.size + 1)) // truncate
                1 -> original.copyOf().also { it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                2 -> { // insert a random byte
                    val at = random.nextInt(original.size + 1)
                    original.copyOfRange(0, at) + random.nextInt(256).toByte() + original.copyOfRange(at, original.size)
                }
                3 -> { // delete a byte
                    val at = random.nextInt(original.size)
                    original.copyOfRange(0, at) + original.copyOfRange(at + 1, original.size)
                }
                else -> { // splice in structural characters
                    val at = random.nextInt(original.size + 1)
                    val junk = "[]{}\",:\\u0".toByteArray()
                    original.copyOfRange(0, at) + junk[random.nextInt(junk.size)] + original.copyOfRange(at, original.size)
                }
            }
            assertCleanOutcome(mutated, "mutation #$iteration")
        }
    }
}
