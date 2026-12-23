package com.copi.sync

import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncSessionStopTest : SessionFixture() {
    private fun assertStoppedCleanly(session: SyncSession) {
        val started = System.nanoTime()
        session.stop()
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(tookMs < 1_000, "stop() took ${tookMs}ms")
        assertEquals(1, recorder.history.count { it == SyncState.Stopped })
        assertEquals(SyncState.Stopped, recorder.history.last())
        assertTrue(eventually(1_000) { liveSyncThreads().isEmpty() }, "leaked: ${liveSyncThreads()}")
    }

    @Test
    fun `stop while reading is prompt, emits Stopped once and silences the listener`() {
        val session = session()
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        assertStoppedCleanly(session)

        val seen = recorder.history.size
        try { conn.send(text("too late", "linux-1")) } catch (_: java.io.IOException) { }
        session.stop() // idempotent
        session.nudge() // inert
        Thread.sleep(100)
        assertEquals(seen, recorder.history.size)
        assertTrue(recorder.messages.isEmpty())
    }

    @Test
    fun `stop while sleeping in the backoff is prompt`() {
        val longBackoff = Backoff(minDelayMs = 60_000, maxDelayMs = 60_000, jitterFraction = 0.0, random = { 0.0 })
        val session = session(config(closedPort()), backoff = longBackoff)
        session.start()
        recorder.awaitState<SyncState.Disconnected>()
        assertStoppedCleanly(session)
        assertTrue(recorder.history.none { it is SyncState.Connected })
    }

    @Test
    fun `stop while connecting is prompt`() {
        val entered = CountDownLatch(1)
        val session = session(socketFactory = {
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    entered.countDown()
                    while (!isClosed) Thread.sleep(5) // a connect that never completes, until closed
                    throw SocketException("Socket closed")
                }
            }
        })
        session.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertStoppedCleanly(session)
    }

    @Test
    fun `stop without start still reports Stopped once`() {
        val session = session()
        session.stop()
        session.stop()
        session.start() // too late
        assertEquals(listOf<SyncState>(SyncState.Stopped), recorder.history.toList())
        assertTrue(liveSyncThreads().isEmpty())
    }

    @Test
    fun `stop from inside a listener callback does not deadlock`() {
        val session = session()
        recorder.onMessageHook = { session.stop() }
        session.start()
        server.awaitConnection().send(text("stop now", "linux-1"))
        assertTrue(eventually { recorder.history.contains(SyncState.Stopped) })
        assertEquals(1, recorder.history.count { it == SyncState.Stopped })
        assertTrue(eventually(1_000) { liveSyncThreads().isEmpty() })
    }

    @Test
    fun `start twice runs a single worker`() {
        val session = session()
        session.start()
        session.start()
        recorder.awaitState<SyncState.Connected>()
        assertEquals(1, liveSyncThreads().size)
    }
}
