package com.copi.sync

import com.copi.protocol.ClipboardCodec
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The whole-frame deadline is `frameTimeoutMs + announced length / frameBytesPerSecond`. */
class SyncSessionDeadlineTest : SessionFixture() {
    private fun Socket.sendSlowly(bytes: ByteArray, chunk: Int, pauseMs: Long) {
        bytes.toList().chunked(chunk).forEach {
            sendRaw(it.toByteArray())
            Thread.sleep(pauseMs)
        }
    }

    private val bigFrame = ClipboardCodec.encode(text("x".repeat(400_000), "linux-1")) // about 400 KB

    @Test
    fun `a big frame arriving slowly but steadily is accepted when its length earns the time`() {
        // Base 200 ms; 400 KB at 100,000 B/s earns about 4 s more. The stream takes about 400 ms.
        session(config(server.port, frameTimeoutMs = 200, frameBytesPerSecond = 100_000)).start()
        val conn = server.awaitConnection()
        conn.sendSlowly(bigFrame, chunk = 40_000, pauseMs = 40)
        assertEquals(text("x".repeat(400_000), "linux-1"), recorder.nextMessage())
        assertTrue(recorder.history.none { it is SyncState.Disconnected }, "history: ${recorder.history}")
    }

    @Test
    fun `the same stream is cut off when the rate allows no extra time`() {
        session(config(server.port, frameTimeoutMs = 200, frameBytesPerSecond = 1_000_000_000)).start()
        val conn = server.awaitConnection()
        val sender = Thread {
            try {
                conn.sendSlowly(bigFrame, chunk = 40_000, pauseMs = 40)
            } catch (_: Exception) {
                // the client hung up
            }
        }.apply { isDaemon = true; start() }
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("frame not completed within 200ms", disconnected.reason)
        sender.join()
    }

    @Test
    fun `a stalled frame still times out, after the time its length earned`() {
        // Base 100 ms + 100,000 bytes at 100,000 B/s = 1,100 ms.
        session(config(server.port, frameTimeoutMs = 100, frameBytesPerSecond = 100_000)).start()
        val conn = server.awaitConnection()
        val sentAt = System.nanoTime()
        conn.sendRaw(int32(100_000) + byteArrayOf(1, 2, 3))
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        val elapsedMs = (System.nanoTime() - sentAt) / 1_000_000
        assertEquals("frame not completed within 1100ms", disconnected.reason)
        assertTrue(elapsedMs >= 1_000, "gave up after only ${elapsedMs}ms; the length earned 1,100 ms")
    }

    @Test
    fun `a huge announced length with no body times out after the scaled deadline, not before`() {
        // The largest valid length, 10,000,000, at 10,000,000 B/s earns 1,000 ms on top of the 100 ms base.
        session(config(server.port, frameTimeoutMs = 100, frameBytesPerSecond = 10_000_000)).start()
        val conn = server.awaitConnection()
        val sentAt = System.nanoTime()
        conn.sendRaw(int32(10_000_000))
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        val elapsedMs = (System.nanoTime() - sentAt) / 1_000_000
        assertEquals("frame not completed within 1100ms", disconnected.reason)
        assertTrue(elapsedMs >= 1_000, "gave up after only ${elapsedMs}ms")
        // and the session carries on
        server.awaitConnection().send(text("recovered", "linux-1"))
        assertEquals(text("recovered", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `a length the codec rejects earns no time and is reported at once`() {
        // 0xFFFFFFFF is above the protocol maximum: the time it could earn is capped, and the codec's own
        // error is what the session reports, immediately, without waiting for any body.
        session(config(server.port, frameTimeoutMs = 60_000, frameBytesPerSecond = 1)).start()
        server.awaitConnection().sendRaw(int32(0xFFFF_FFFFL))
        val disconnected = recorder.awaitState<SyncState.Disconnected>(timeoutMs = 2_000)
        assertTrue(disconnected.reason.startsWith("protocol error: Invalid message length"), disconnected.reason)
    }

    @Test
    fun `a stall inside the length prefix is bounded by the base time`() {
        session(config(server.port, frameTimeoutMs = 150, frameBytesPerSecond = 1)).start()
        server.awaitConnection().sendRaw(byteArrayOf(0, 0)) // half a prefix, then silence
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("frame not completed within 150ms", disconnected.reason)
    }

    @Test
    fun `a connection closed inside the length prefix is a cut-short frame`() {
        session().start()
        val conn = server.awaitConnection()
        conn.sendRaw(byteArrayOf(0, 0))
        conn.close()
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertTrue(disconnected.reason.contains("middle of a frame"), disconnected.reason)
    }

    @Test
    fun `idle time between frames never counts, however long`() {
        session(config(server.port, frameTimeoutMs = 100, frameBytesPerSecond = 100_000)).start()
        val conn = server.awaitConnection()
        conn.send(text("first", "linux-1"))
        assertEquals(text("first", "linux-1"), recorder.nextMessage())
        Thread.sleep(700) // seven base timeouts of silence after a completed frame
        conn.send(text("second", "linux-1"))
        assertEquals(text("second", "linux-1"), recorder.nextMessage())
        assertTrue(recorder.history.none { it is SyncState.Disconnected }, "history: ${recorder.history}")
    }

    @Test
    fun `a non-positive rate or base is rejected`() {
        assertFailsWith<IllegalArgumentException> { config(1, frameBytesPerSecond = 0) }
        assertFailsWith<IllegalArgumentException> { config(1, frameTimeoutMs = 0) }
    }

    @Test
    fun `a non-positive connect timeout is rejected`() {
        // Socket.connect treats 0 as "wait forever", which would defeat the per-cycle budget.
        assertFailsWith<IllegalArgumentException> { SyncConfig("127.0.0.1", 1, "c", connectTimeoutMs = 0) }
        assertFailsWith<IllegalArgumentException> { SyncConfig("127.0.0.1", 1, "c", connectTimeoutMs = -1) }
    }
}
