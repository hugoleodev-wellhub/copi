package com.copi.sync

import com.copi.protocol.ClipboardCodec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncSessionOutOfMemoryTest : SessionFixture() {
    private val sentinel = "SECRET-CLIPBOARD-SENTINEL-4711"

    @Test
    fun `running out of memory on a frame disconnects with a fixed reason and reconnects`() {
        val calls = AtomicInteger()
        session(readFrame = {
            if (calls.incrementAndGet() == 1) throw OutOfMemoryError("Java heap space $sentinel")
            ClipboardCodec.readMessage(it)
        }).start()

        server.awaitConnection().send(text("too big for the heap", "linux-1"))
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("frame too large for this device", disconnected.reason)
        assertFalse(disconnected.reason.contains(sentinel))

        val next = server.awaitConnection() // the socket was closed and a new one opened
        next.send(text("recovered", "linux-1"))
        assertEquals(text("recovered", "linux-1"), recorder.nextMessage())
        assertEquals(2, calls.get())
        assertTrue(recorder.history.none { it is SyncState.Stopped })
    }

    @Test
    fun `the session survives repeated out-of-memory frames`() {
        val calls = AtomicInteger()
        session(readFrame = {
            if (calls.incrementAndGet() <= 3) throw OutOfMemoryError()
            ClipboardCodec.readMessage(it)
        }).start()
        repeat(3) {
            server.awaitConnection().send(text("big $it", "linux-1"))
            assertEquals("frame too large for this device", recorder.awaitState<SyncState.Disconnected>().reason)
        }
        server.awaitConnection().send(text("fits", "linux-1"))
        assertEquals(text("fits", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `other errors are not swallowed`() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val session = SyncSession(
            config(server.port), recorder, fastBackoff(),
            threadFactory = { Thread(it, "${SyncSession.THREAD_PREFIX}-test").apply { isDaemon = true; setUncaughtExceptionHandler { _, e -> uncaught += e } } },
            readFrame = { throw AssertionError("not an out-of-memory error") },
        )
        try {
            session.start()
            server.awaitConnection().send(text("x", "linux-1"))
            assertTrue(eventually { uncaught.isNotEmpty() }, "the error should have escaped the worker")
            assertTrue(uncaught.single() is AssertionError)
        } finally {
            session.stop()
        }
    }
}
