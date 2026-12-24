package com.copi.sync

import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A host that resolves to several addresses: tried in order, within a budget, abortable. */
class SyncSessionAddressesTest : SessionFixture() {
    /** What connecting to one of the logical addresses does. */
    private sealed interface Behaviour {
        /** Fails at once, like a port nobody listens on. */
        data object Refuse : Behaviour

        /** Connects to the fake server. */
        data object Accept : Behaviour

        /** Never answers: blocks until the connect timeout, or until the socket is closed. */
        data object BlackHole : Behaviour
    }

    /** Logical addresses `10.0.0.n`; the rig decides what connecting to each of them does. */
    private fun addr(n: Int): InetAddress = InetAddress.getByAddress("host$n", byteArrayOf(10, 0, 0, n.toByte()))

    private inner class Rig(private val behaviours: Map<Int, Behaviour>) {
        /** (last octet, timeout the connect was given), in order. */
        val attempts = CopyOnWriteArrayList<Pair<Int, Int>>()

        fun octets(): List<Int> = attempts.map { it.first }

        fun socketFactory(): () -> Socket = {
            object : Socket() {
                private val closed = CountDownLatch(1)

                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    val octet = (endpoint as InetSocketAddress).address.address[3].toInt()
                    attempts += octet to timeout
                    when (behaviours.getValue(octet)) {
                        Behaviour.Refuse -> throw ConnectException("Connection refused")
                        Behaviour.Accept ->
                            super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.port), timeout)
                        Behaviour.BlackHole ->
                            if (closed.await(timeout.toLong(), TimeUnit.MILLISECONDS)) {
                                throw SocketException("Socket closed")
                            } else {
                                throw SocketTimeoutException("connect timed out")
                            }
                    }
                }

                override fun close() {
                    closed.countDown()
                    super.close()
                }
            }
        }
    }

    private fun sessionFor(
        rig: Rig,
        addresses: () -> List<InetAddress>,
        connectTimeoutMs: Int = 10_000,
        backoff: Backoff = fastBackoff(),
        socketFactory: () -> Socket = rig.socketFactory(),
    ) = session(
        config = SyncConfig("example.test", server.port, "android-test", connectTimeoutMs = connectTimeoutMs),
        backoff = backoff,
        socketFactory = socketFactory,
        resolver = { addresses() },
    )

    @Test
    fun `first address refuses, the second accepts - connects to the second and reports it`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.Accept))
        sessionFor(rig, { listOf(addr(1), addr(2)) }).start()

        val connected = recorder.awaitState<SyncState.Connected>()
        assertEquals("10.0.0.2:${server.port}", connected.address)
        server.awaitConnection()
        assertEquals(listOf(1, 2), rig.octets())
    }

    @Test
    fun `first address accepts - the second is never tried`() {
        val rig = Rig(mapOf(1 to Behaviour.Accept, 2 to Behaviour.Accept))
        sessionFor(rig, { listOf(addr(1), addr(2)) }).start()

        assertEquals("10.0.0.1:${server.port}", recorder.awaitState<SyncState.Connected>().address)
        server.awaitConnection()
        Thread.sleep(100)
        assertEquals(listOf(1), rig.octets())
    }

    @Test
    fun `a dead IPv6 address listed first does not block the IPv4 one`() {
        // The server listens on IPv4 only, like the Rust default bind; a resolver that lists IPv6 first must still get through.
        val ipv6 = InetAddress.getByName("::1")
        val ipv4 = InetAddress.getByName("127.0.0.1")
        session(resolver = { listOf(ipv6, ipv4) }).start()

        val connected = recorder.awaitState<SyncState.Connected>()
        assertEquals("127.0.0.1:${server.port}", connected.address)
        server.awaitConnection()
    }

    @Test
    fun `all addresses refuse - ordinary backoff, and a fresh resolution every cycle`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.Refuse, 3 to Behaviour.Accept))
        val lookups = AtomicInteger()
        sessionFor(rig, {
            // the third lookup finally returns something reachable: failed lookups are not cached
            if (lookups.incrementAndGet() < 3) listOf(addr(1), addr(2)) else listOf(addr(2), addr(3))
        }).start()

        val first = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("ConnectException: Connection refused", first.reason) // the last failure, nothing more
        assertEquals(10, first.willRetryInMs)
        assertEquals(20, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
        assertEquals("10.0.0.3:${server.port}", recorder.awaitState<SyncState.Connected>().address)
        assertEquals(listOf(1, 2, 1, 2, 2, 3), rig.octets())
        assertEquals(3, lookups.get())
    }

    @Test
    fun `at most four addresses are tried per cycle`() {
        val rig = Rig((1..6).associateWith { Behaviour.Refuse })
        sessionFor(rig, { (1..6).map(::addr) }).start()

        repeat(2) { recorder.awaitState<SyncState.Disconnected>() }
        assertEquals(listOf(1, 2, 3, 4, 1, 2, 3, 4), rig.octets().take(8))
    }

    @Test
    fun `a duplicate in the resolution does not use up the cap or the budget`() {
        // [A, A, B] with A a black hole: without de-duplication A is tried twice and the budget is gone before B.
        val timeoutMs = 300
        val rig = Rig(mapOf(1 to Behaviour.BlackHole, 2 to Behaviour.Accept))
        sessionFor(rig, { listOf(addr(1), addr(1), addr(2)) }, connectTimeoutMs = timeoutMs).start()

        assertEquals("10.0.0.2:${server.port}", recorder.awaitState<SyncState.Connected>().address)
        assertEquals(listOf(1, 2), rig.octets())
    }

    @Test
    fun `an empty resolution counts as an unresolvable host`() {
        val lookups = AtomicInteger()
        sessionFor(Rig(mapOf(1 to Behaviour.Accept)), {
            if (lookups.incrementAndGet() == 1) emptyList() else listOf(addr(1))
        }).start()

        assertEquals("cannot resolve example.test", recorder.awaitState<SyncState.Disconnected>().reason)
        recorder.awaitState<SyncState.Connected>()
    }

    // --- the budget ---------------------------------------------------------------------------------------

    @Test
    fun `four black holes cost two connect timeouts, not four`() {
        val timeoutMs = 200
        val rig = Rig((1..4).associateWith { Behaviour.BlackHole })
        val startedAt = AtomicLong()
        val cycleMs = CopyOnWriteArrayList<Long>()
        recorder.onStateHook = {
            if (it is SyncState.Connecting) startedAt.set(System.nanoTime())
            if (it is SyncState.Disconnected) cycleMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt.get())
        }
        sessionFor(rig, { (1..4).map(::addr) }, connectTimeoutMs = timeoutMs).start()

        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("connect timed out", disconnected.reason)
        assertTrue(eventually { rig.octets().drop(1).contains(1) }, "a second cycle follows: ${rig.octets()}")
        val firstCycle = rig.attempts.take(rig.octets().drop(1).indexOf(1) + 1) // up to where the next cycle begins
        assertTrue(firstCycle.size in 2..3, "attempts in a cycle: $firstCycle")
        assertTrue(firstCycle.all { it.second in 1..timeoutMs }, "no attempt gets more than the connect timeout: $firstCycle")
        assertTrue(firstCycle.sumOf { it.second } <= 2 * timeoutMs + 2, "timeouts add up to the budget at most: $firstCycle")
        assertTrue(cycleMs[0] < 2 * timeoutMs + 300, "the cycle took ${cycleMs[0]}ms, budget ${2 * timeoutMs}ms (+ slack)")
        assertTrue(cycleMs[0] >= timeoutMs, "and it did wait out the first address: ${cycleMs[0]}ms")
    }

    @Test
    fun `a slow first address leaves the rest of the budget to the second`() {
        val timeoutMs = 300
        val rig = Rig(mapOf(1 to Behaviour.BlackHole, 2 to Behaviour.Accept))
        sessionFor(rig, { listOf(addr(1), addr(2)) }, connectTimeoutMs = timeoutMs).start()

        assertEquals("10.0.0.2:${server.port}", recorder.awaitState<SyncState.Connected>().address)
        assertEquals(timeoutMs, rig.attempts[0].second)
        assertTrue(rig.attempts[1].second in 1..timeoutMs, "second attempt: ${rig.attempts[1]}")
    }

    // --- aborting -------------------------------------------------------------------------------------------

    @Test
    fun `nudge in the middle of the sequence aborts it and starts a new cycle at once`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.BlackHole, 3 to Behaviour.Refuse, 4 to Behaviour.Refuse))
        val lookups = AtomicInteger()
        val longBackoff = Backoff(minDelayMs = 60_000, maxDelayMs = 60_000, jitterFraction = 0.0, random = { 0.0 })
        val session = sessionFor(rig, { lookups.incrementAndGet(); (1..4).map(::addr) }, backoff = longBackoff)
        session.start()
        assertTrue(eventually { rig.attempts.size == 2 }, "blocked on the black hole: ${rig.octets()}")

        val startedNanos = System.nanoTime()
        session.nudge()
        assertTrue(eventually(1_000) { lookups.get() == 2 && rig.attempts.size >= 3 }, "a new cycle: ${rig.octets()}")
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        assertTrue(tookMs < 1_000, "took ${tookMs}ms")
        assertEquals(listOf(1, 2, 1), rig.octets().take(3)) // addresses 3 and 4 of the aborted cycle were skipped
        assertEquals(0, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
    }

    @Test
    fun `stop in the middle of the sequence is prompt and tries nothing more`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.BlackHole, 3 to Behaviour.Refuse, 4 to Behaviour.Refuse))
        val session = sessionFor(rig, { (1..4).map(::addr) })
        session.start()
        assertTrue(eventually { rig.attempts.size == 2 }, "blocked on the black hole: ${rig.octets()}")

        val startedNanos = System.nanoTime()
        session.stop()
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        assertTrue(tookMs < 1_000, "stop() took ${tookMs}ms")
        assertTrue(eventually(1_000) { liveSyncThreads().isEmpty() }, "leaked: ${liveSyncThreads()}")
        Thread.sleep(100)
        assertEquals(listOf(1, 2), rig.octets())
        assertEquals(SyncState.Stopped, recorder.history.last())
        assertFalse(recorder.history.any { it is SyncState.Connected })
    }

    // --- aborting between two attempts (not during one) ----------------------------------------------------

    /**
     * A socket factory that runs [action] when it is asked for its [call]th socket: that is after the previous
     * address failed and before the next attempt's check of the abort flags, the one window the other abort
     * tests (which hit a connect in progress) never reach.
     */
    private fun factoryRunning(rig: Rig, call: Int, action: () -> Unit): () -> Socket {
        val base = rig.socketFactory()
        val calls = AtomicInteger()
        return {
            if (calls.incrementAndGet() == call) action()
            base()
        }
    }

    @Test
    fun `nudge between two attempts skips the rest of the cycle and restarts it at once`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.BlackHole, 3 to Behaviour.Refuse))
        val lookups = AtomicInteger()
        val longBackoff = Backoff(minDelayMs = 60_000, maxDelayMs = 60_000, jitterFraction = 0.0, random = { 0.0 })
        val sessionRef = AtomicReference<SyncSession>()
        val session = sessionFor(
            rig, { lookups.incrementAndGet(); (1..3).map(::addr) }, backoff = longBackoff,
            socketFactory = factoryRunning(rig, call = 2) { sessionRef.get().nudge() },
        )
        sessionRef.set(session)
        session.start()

        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals(0, disconnected.willRetryInMs) // nudge semantics, not the 60 s backoff
        assertEquals("network change, reconnecting", disconnected.reason)
        assertTrue(eventually(1_000) { rig.attempts.size >= 2 }, "the next cycle: ${rig.octets()}")
        // Address 2 was skipped: the cycle restarted at address 1 (it would be [1, 2] if address 2 were still tried).
        assertEquals(listOf(1, 1), rig.octets().take(2))
        assertEquals(2, lookups.get()) // resolved again for the new cycle
        assertFalse(recorder.history.any { it is SyncState.Connected })
    }

    @Test
    fun `stop between two attempts tries nothing more and stops once`() {
        val rig = Rig(mapOf(1 to Behaviour.Refuse, 2 to Behaviour.BlackHole, 3 to Behaviour.Refuse))
        val sessionRef = AtomicReference<SyncSession>()
        val session = sessionFor(
            rig, { (1..3).map(::addr) }, connectTimeoutMs = 500,
            socketFactory = factoryRunning(rig, call = 2) { sessionRef.get().stop() },
        )
        sessionRef.set(session)
        session.start()

        assertTrue(eventually(1_000) { liveSyncThreads().isEmpty() }, "leaked: ${liveSyncThreads()}")
        Thread.sleep(100)
        assertEquals(listOf(1), rig.octets()) // address 2 was never attempted
        assertEquals(1, recorder.history.count { it == SyncState.Stopped })
        assertFalse(recorder.history.any { it is SyncState.Connected })
        assertFalse(recorder.history.any { it is SyncState.Disconnected }, "no reconnect scheduled: ${recorder.history}")
    }
}
