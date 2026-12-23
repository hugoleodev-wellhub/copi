package com.copi.sync

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hands values from any number of producer threads to one consumer context (the Android main thread)
 * without queueing them: only the latest value is kept, and at most one drain is scheduled at a time.
 *
 * A clipboard only holds one item, so when a burst arrives while the consumer is busy only the newest
 * clip matters. Posting one runnable per message instead would let a fast or hostile peer queue any
 * number of runnables, each pinning a frame of up to 10 MB, until the process runs out of memory.
 *
 * - [offer] stores the value, replacing an older one that has not been consumed yet, and asks [execute]
 *   to run a drain unless one is already scheduled.
 * - The drain takes the latest value and passes it to [consume]. A value that arrives while [consume]
 *   runs schedules another drain, so the last value offered is always consumed (never lost).
 *
 * Thread-safe, lock-free, and not tied to Android: [execute] is whatever runs a [Runnable] on the target
 * thread (`handler.post(it)` in the app, a hand-driven queue in tests). [consume] runs wherever [execute]
 * runs it.
 *
 * @param execute schedules a runnable on the consumer thread; must not run it inline while holding locks
 *   that [offer] callers hold
 * @param consume receives the latest offered value; an exception it throws ends that drain only
 * @param afterTake internal test seam, run by each drain right after it has taken the pending value and
 *   before it calls [consume]; lets a test place an [offer] in the narrow window that the drain's
 *   reset-the-flag-before-taking order exists to protect
 */
public class LatestWins<T : Any> internal constructor(
    private val execute: (Runnable) -> Unit,
    private val consume: (T) -> Unit,
    private val afterTake: () -> Unit,
) {
    public constructor(execute: (Runnable) -> Unit, consume: (T) -> Unit) : this(execute, consume, {})

    private val pending = AtomicReference<T?>(null)
    private val drainScheduled = AtomicBoolean(false)
    private val drain = Runnable {
        // Reset first: a value offered from here on must be able to schedule a new drain, because the
        // value taken below may already have been consumed by the time it is stored.
        drainScheduled.set(false)
        val value = pending.getAndSet(null)
        afterTake() // test seam: lets a test offer at exactly this point, between taking the value and consuming it
        value?.let(consume)
    }

    /** Stores [value] as the one to consume next and makes sure a drain is scheduled. Never blocks. */
    public fun offer(value: T) {
        pending.set(value)
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                execute(drain)
            } catch (e: Throwable) {
                drainScheduled.set(false) // nothing is scheduled; let the next offer try again
                throw e
            }
        }
    }

    /** Drops a value that has not been consumed yet (for example on shutdown, to release a large string). */
    public fun clear() {
        pending.set(null)
    }
}
