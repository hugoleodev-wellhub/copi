package com.copi.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BackoffTest {
    @Test
    fun `doubles from one second up to the sixty second cap and stays there`() {
        val backoff = Backoff(random = { 0.0 })
        val delays = List(9) { backoff.nextDelayMs() }
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000), delays)
    }

    @Test
    fun `jitter only shortens a delay, by at most the jitter fraction`() {
        val longest = Backoff(random = { 0.0 })
        val shortest = Backoff(random = { 0.999999 })
        repeat(10) {
            val max = longest.nextDelayMs()
            val min = shortest.nextDelayMs()
            assertTrue(min in (max * 0.8).toLong()..max, "$min should be within 20% below $max")
            assertTrue(max <= Backoff.DEFAULT_MAX_DELAY_MS)
        }
    }

    @Test
    fun `reset goes back to the minimum`() {
        val backoff = Backoff(random = { 0.0 })
        repeat(4) { backoff.nextDelayMs() }
        backoff.reset()
        assertEquals(1_000, backoff.nextDelayMs())
        assertEquals(2_000, backoff.nextDelayMs())
    }

    @Test
    fun `default random stays within bounds`() {
        val backoff = Backoff()
        repeat(100) {
            val delay = backoff.nextDelayMs()
            assertTrue(delay in 800..60_000, "delay $delay")
        }
    }

    @Test
    fun `rejects nonsensical parameters`() {
        assertFailsWith<IllegalArgumentException> { Backoff(minDelayMs = 0) }
        assertFailsWith<IllegalArgumentException> { Backoff(minDelayMs = 10, maxDelayMs = 5) }
        assertFailsWith<IllegalArgumentException> { Backoff(jitterFraction = 1.5) }
    }
}
