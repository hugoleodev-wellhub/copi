package com.copi.sync

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LatestWinsTest {
    /** A "main thread" that only runs what the test tells it to, and counts what was scheduled on it. */
    private class ManualExecutor {
        val queue = ArrayDeque<Runnable>()
        var scheduled = 0

        @Synchronized
        fun execute(runnable: Runnable) {
            scheduled++
            queue.addLast(runnable)
        }

        @Synchronized
        fun runNext(): Boolean {
            val next = queue.removeFirstOrNull() ?: return false
            next.run()
            return true
        }

        @Synchronized
        fun runAll() {
            while (runNext()) Unit
        }

        @Synchronized
        fun pending(): Int = queue.size
    }

    private val executor = ManualExecutor()
    private val consumed = CopyOnWriteArrayList<Int>()
    private val coalescer = LatestWins<Int>(executor::execute) { consumed += it }

    @Test
    fun `a thousand values while the consumer is blocked schedule one drain and the last wins`() {
        repeat(1_000) { coalescer.offer(it) }
        assertEquals(1, executor.scheduled)
        assertEquals(1, executor.pending())
        assertTrue(consumed.isEmpty())

        executor.runAll()
        assertEquals(listOf(999), consumed.toList())
        assertEquals(1, executor.scheduled)
    }

    @Test
    fun `nothing is consumed or scheduled before the first offer, and an empty drain is harmless`() {
        executor.runAll()
        assertEquals(0, executor.scheduled)
        assertTrue(consumed.isEmpty())
    }

    @Test
    fun `a value offered after a drain schedules a new one`() {
        coalescer.offer(1)
        executor.runAll()
        coalescer.offer(2)
        assertEquals(2, executor.scheduled)
        executor.runAll()
        assertEquals(listOf(1, 2), consumed.toList())
    }

    @Test
    fun `a value arriving while the consumer runs is not lost and schedules another drain`() {
        val seen = CopyOnWriteArrayList<Int>()
        lateinit var reentrant: LatestWins<Int>
        reentrant = LatestWins(executor::execute) {
            seen += it
            if (it == 1) {
                reentrant.offer(2) // a producer racing with the running drain
                reentrant.offer(3)
            }
        }
        reentrant.offer(1)
        assertEquals(1, executor.scheduled)

        executor.runNext()
        assertEquals(listOf(1), seen.toList())
        assertEquals(1, executor.pending(), "the arrival during the drain must schedule exactly one more")

        executor.runAll()
        assertEquals(listOf(1, 3), seen.toList())
        assertEquals(2, executor.scheduled)
    }

    @Test
    fun `a value offered right after the drain took its own is not stranded`() {
        // Pins the order inside the drain: the flag must be reset BEFORE the value is taken. If it were
        // reset after, a producer offering in between would see the flag still set, schedule nothing, and
        // its value would sit unconsumed until some later offer.
        val seen = CopyOnWriteArrayList<Int>()
        lateinit var racing: LatestWins<Int>
        var injected = false
        racing = LatestWins(executor::execute, { seen += it }, afterTake = {
            if (!injected) {
                injected = true
                racing.offer(2) // the producer that slips in between the drain's take and its consume
            }
        })

        racing.offer(1)
        executor.runAll()

        assertEquals(listOf(1, 2), seen.toList(), "the value offered after the take was stranded")
        assertEquals(2, executor.scheduled, "the late offer must have scheduled its own drain")
    }

    @Test
    fun `a consumer that throws ends that drain only`() {
        val calls = AtomicInteger()
        val failing = LatestWins<Int>(executor::execute) {
            if (calls.incrementAndGet() == 1) error("boom")
        }
        failing.offer(1)
        assertFailsWith<IllegalStateException> { executor.runAll() }
        failing.offer(2)
        executor.runAll()
        assertEquals(2, calls.get())
    }

    @Test
    fun `an executor that refuses is not remembered as scheduled`() {
        var refuse = true
        val flaky = LatestWins<Int>({ if (refuse) throw IllegalStateException("looper gone") else executor.execute(it) }) {
            consumed += it
        }
        assertFailsWith<IllegalStateException> { flaky.offer(1) }
        refuse = false
        flaky.offer(2)
        executor.runAll()
        assertEquals(listOf(2), consumed.toList())
    }

    @Test
    fun `clear drops a pending value`() {
        coalescer.offer(1)
        coalescer.clear()
        executor.runAll()
        assertTrue(consumed.isEmpty())
    }

    @Test
    fun `concurrent producers never lose the final value and never reorder one producer's values`() {
        val producers = 8
        val perProducer = 20_000
        val stride = 1_000_000
        val last = producers * stride // offered after everyone else, from this thread

        val single = Executors.newSingleThreadExecutor { Thread(it, "fake-main").apply { isDaemon = true } }
        val seen = CopyOnWriteArrayList<Int>()
        val drains = AtomicInteger()
        val coalesced = LatestWins<Int>({ drains.incrementAndGet(); single.execute(it) }) { seen += it }
        try {
            val start = CountDownLatch(1)
            val done = CountDownLatch(producers)
            repeat(producers) { p ->
                Thread {
                    start.await()
                    // Producer p offers p*stride+1 .. p*stride+perProducer, increasing.
                    for (i in 1..perProducer) coalesced.offer(p * stride + i)
                    done.countDown()
                }.apply { isDaemon = true; start() }
            }
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS), "producers did not finish")
            coalesced.offer(last)

            // Drain the "main thread": a marker task runs after every drain scheduled before it.
            val barrier = CountDownLatch(1)
            single.execute { barrier.countDown() }
            assertTrue(barrier.await(30, TimeUnit.SECONDS))

            assertEquals(last, seen.last(), "the final value was lost: saw ${seen.takeLast(3)}")
            for (p in 0 until producers) {
                val mine = seen.filter { it != last && it / stride == p }
                assertEquals(mine.sorted(), mine, "producer $p's values were consumed out of order")
            }
            assertTrue(drains.get() >= 1)
        } finally {
            single.shutdownNow()
        }
    }
}
