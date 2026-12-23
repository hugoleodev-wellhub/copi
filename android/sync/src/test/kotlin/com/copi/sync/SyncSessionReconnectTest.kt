package com.copi.sync

import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncSessionReconnectTest : SessionFixture() {
    @Test
    fun `never gives up on a closed port, backing off 10, 20, 40, 40 ms`() {
        val session = session(config(closedPort()))
        session.start()
        repeat(6) { recorder.awaitState<SyncState.Disconnected>() }
        session.stop()
        assertEquals(listOf(10L, 20, 40, 40, 40, 40), recorder.disconnectDelays().take(6))
        assertTrue(recorder.history.count { it is SyncState.Connecting } >= 6)
        assertTrue(recorder.history.none { it is SyncState.Connected })
    }

    @Test
    fun `keeps retrying and connects once the server appears`() {
        val port = closedPort()
        session(config(port)).start()
        recorder.awaitState<SyncState.Disconnected>()
        val late = java.net.ServerSocket(port, 1, java.net.InetAddress.getLoopbackAddress())
        late.use { recorder.awaitState<SyncState.Connected>() }
    }

    @Test
    fun `backoff restarts from the minimum after a healthy connection`() {
        val now = AtomicLong()
        session(clock = now::get, config = config(server.port, healthyConnectionMs = 10_000)).start()
        server.awaitConnection().close()
        assertEquals(10, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
        server.awaitConnection().close()
        assertEquals(20, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)

        val third = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>() // the third connection is up (connectedAt = 0)
        now.addAndGet(10_000)
        third.close()
        assertEquals(10, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
    }

    @Test
    fun `backoff restarts from the minimum after any received frame`() {
        session().start()
        server.awaitConnection().close()
        assertEquals(10, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
        server.awaitConnection().close()
        assertEquals(20, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)

        val third = server.awaitConnection()
        third.send(text("frame", "linux-1"))
        recorder.nextMessage()
        third.close()
        assertEquals(10, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
    }

    @Test
    fun `echoed frames also count as a working connection`() {
        session(config(server.port, clientId = "android-me")).start()
        server.awaitConnection().close()
        recorder.awaitState<SyncState.Disconnected>()
        server.awaitConnection().close()
        assertEquals(20, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
        val third = server.awaitConnection()
        third.send(text("echo", "android-me")) // read (and dropped) before the close is seen
        third.close()
        assertEquals(10, recorder.awaitState<SyncState.Disconnected>().willRetryInMs)
    }

    @Test
    fun `nudge while connected closes the connection and reconnects at once`() {
        val longBackoff = Backoff(minDelayMs = 60_000, maxDelayMs = 60_000, jitterFraction = 0.0, random = { 0.0 })
        val session = session(backoff = longBackoff)
        session.start()
        val first = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()

        session.nudge()
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals(0, disconnected.willRetryInMs)
        assertTrue(disconnected.reason.contains("network change"))
        val second = server.awaitConnection(2_000) // far below the 60 s backoff
        assertFalse(first === second)
        recorder.awaitState<SyncState.Connected>()
        second.send(text("still works", "linux-1"))
        assertEquals(text("still works", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `nudge while sleeping reconnects at once`() {
        val port = closedPort()
        val longBackoff = Backoff(minDelayMs = 60_000, maxDelayMs = 60_000, jitterFraction = 0.0, random = { 0.0 })
        val session = session(config(port), backoff = longBackoff)
        session.start()
        recorder.awaitState<SyncState.Disconnected>()
        val connectingBefore = recorder.history.count { it is SyncState.Connecting }
        session.nudge()
        assertTrue(eventually(2_000) { recorder.history.count { it is SyncState.Connecting } > connectingBefore })
    }
}
