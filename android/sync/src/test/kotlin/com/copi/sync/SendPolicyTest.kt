package com.copi.sync

import com.copi.protocol.ClipboardCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SendPolicyTest {
    private val max = ClipboardCodec.MAX_FRAME_LENGTH

    @Test
    fun `precheck decides from the text alone`() {
        val table = listOf<Pair<CharSequence?, SendOutcome?>>(
            null to SendOutcome.EMPTY,
            "" to SendOutcome.EMPTY,
            "   " to SendOutcome.EMPTY,
            "\n\t \r\n" to SendOutcome.EMPTY,
            "\u00A0\u2003" to SendOutcome.EMPTY, // no-break and em space are blank too
            "a" to null,
            " a " to null,
            "\n" + "x" to null,
            "a".repeat(max) to null, // the exact frame limit is not provably too large
            "a".repeat(max + 1) to SendOutcome.TOO_LARGE,
        )
        for ((text, expected) in table) {
            assertEquals(expected, SendPolicy.precheck(text), "text of length ${text?.length}")
        }
    }

    @Test
    fun `precheck counts UTF-16 chars, not code points`() {
        // 5 million emoji are 10 million chars (and 20 MB of UTF-8): just at the limit by chars
        assertNull(SendPolicy.precheck("\uD83C\uDF89".repeat(max / 2)))
        assertEquals(SendOutcome.TOO_LARGE, SendPolicy.precheck("\uD83C\uDF89".repeat(max / 2 + 1)))
    }

    @Test
    fun `precheck accepts any CharSequence without copying it`() {
        val huge = object : CharSequence {
            override val length: Int = max + 1
            override fun get(index: Int): Char = 'a'
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = throw UnsupportedOperationException()
            override fun toString(): String = throw UnsupportedOperationException("must not be copied")
        }
        assertEquals(SendOutcome.TOO_LARGE, SendPolicy.precheck(huge))
    }

    @Test
    fun `every send result maps to an outcome`() {
        val table = listOf(
            SendResult.Sent to SendOutcome.SENT,
            SendResult.NotConnected to SendOutcome.NOT_CONNECTED,
            SendResult.TooLarge to SendOutcome.TOO_LARGE,
            SendResult.Failed("write failed: SocketException") to SendOutcome.FAILED,
            SendResult.Failed("") to SendOutcome.FAILED,
        )
        for ((result, expected) in table) assertEquals(expected, SendPolicy.outcome(result), result.toString())
    }
}
