package com.copi.sync

import java.util.concurrent.ThreadLocalRandom

/**
 * Exponential reconnect delay: [minDelayMs], doubling on every [nextDelayMs] up to [maxDelayMs], until
 * [reset].
 *
 * The jitter only ever shortens a delay (by up to [jitterFraction] of it), so the cap is a hard
 * upper bound and a fleet of clients that lost the server together does not retry in lockstep.
 * [random] returns values in `[0, 1)`; tests inject a constant to get exact delays.
 */
public class Backoff(
    private val minDelayMs: Long = DEFAULT_MIN_DELAY_MS,
    private val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    private val jitterFraction: Double = DEFAULT_JITTER_FRACTION,
    private val random: () -> Double = { ThreadLocalRandom.current().nextDouble() },
) {
    private var nextBaseMs = minDelayMs

    init {
        require(minDelayMs in 1..maxDelayMs) { "need 1 <= minDelayMs <= maxDelayMs" }
        require(jitterFraction in 0.0..1.0) { "jitterFraction must be in 0..1" }
    }

    /** The delay to wait before the next attempt; the following call returns the next step. */
    @Synchronized
    public fun nextDelayMs(): Long {
        val base = nextBaseMs
        nextBaseMs = minOf(base * 2, maxDelayMs)
        return base - (base * jitterFraction * random()).toLong()
    }

    /** Back to [minDelayMs]: the connection proved healthy, or the network changed. */
    @Synchronized
    public fun reset() {
        nextBaseMs = minDelayMs
    }

    public companion object {
        public const val DEFAULT_MIN_DELAY_MS: Long = 1_000
        public const val DEFAULT_MAX_DELAY_MS: Long = 60_000
        public const val DEFAULT_JITTER_FRACTION: Double = 0.2
    }
}
