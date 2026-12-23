package com.copi.sync

import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncSessionFramingTest : SessionFixture() {
    private val sentinel = "SECRET-CLIPBOARD-SENTINEL-4711"

    private fun assertReconnectsAndRecovers(reasonCheck: (String) -> Unit) {
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        reasonCheck(disconnected.reason)
        assertFalse(disconnected.reason.contains(sentinel), "reason leaks content: ${disconnected.reason}")
        val next = server.awaitConnection()
        next.send(text("recovered", "linux-1"))
        assertEquals(text("recovered", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `a stalled frame times out, disconnects and reconnects`() {
        session(config(server.port, frameTimeoutMs = 200)).start()
        val conn = server.awaitConnection()
        conn.sendRaw(int32(100) + byteArrayOf(1, 2, 3)) // length prefix and a few bytes, then silence
        // base 200 ms + 100 announced bytes at the default 64,000 B/s (1 ms, rounded down)
        assertReconnectsAndRecovers { assertEquals("frame not completed within 201ms", it) }
    }

    @Test
    fun `a slow trickle cannot stretch the whole-frame deadline`() {
        session(config(server.port, frameTimeoutMs = 300)).start()
        val conn = server.awaitConnection()
        conn.sendRaw(int32(1_000))
        val trickler = Thread {
            try {
                repeat(1_000) {
                    conn.sendRaw(byteArrayOf(0x20))
                    Thread.sleep(50) // each read finishes well inside 300 ms; the frame as a whole does not
                }
            } catch (_: Exception) {
                // the client hung up
            }
        }.apply { isDaemon = true; start() }
        // base 300 ms + 1,000 announced bytes at 64,000 B/s (15 ms, rounded down)
        assertReconnectsAndRecovers { assertEquals("frame not completed within 315ms", it) }
        trickler.join()
    }

    @Test
    fun `an idle connection with no bytes never times out`() {
        session(config(server.port, frameTimeoutMs = 100)).start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        Thread.sleep(600) // six frame timeouts of silence
        assertTrue(recorder.history.none { it is SyncState.Disconnected }, "history: ${recorder.history}")
        conn.send(text("late but fine", "linux-1"))
        assertEquals(text("late but fine", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `a frame that arrives in pieces within the deadline is accepted`() {
        session(config(server.port, frameTimeoutMs = 2_000)).start()
        val conn = server.awaitConnection()
        val body = """{"content":{"Text":"pieces"},"timestamp":1,"client_id":null}""".toByteArray()
        val frame = int32(body.size.toLong()) + body
        frame.toList().chunked(7).forEach {
            conn.sendRaw(it.toByteArray())
            Thread.sleep(20)
        }
        assertEquals(text("pieces", null, 1), recorder.nextMessage())
    }

    @Test
    fun `zero length disconnects and reconnects`() {
        session().start()
        server.awaitConnection().sendRaw(int32(0))
        assertReconnectsAndRecovers { assertTrue(it.contains("Invalid message length: 0"), it) }
    }

    @Test
    fun `oversized length disconnects and reconnects without allocating it`() {
        session().start()
        server.awaitConnection().sendRaw(int32(10_000_001))
        assertReconnectsAndRecovers { assertTrue(it.contains("10000001"), it) }
    }

    @Test
    fun `garbage body disconnects and its content never reaches the reason`() {
        session().start()
        val body = """{"content":{"$sentinel":"$sentinel"},"timestamp":"$sentinel"}""".toByteArray(StandardCharsets.UTF_8)
        server.awaitConnection().sendRaw(int32(body.size.toLong()) + body)
        assertReconnectsAndRecovers { assertTrue(it.startsWith("protocol error"), it) }
    }

    @Test
    fun `a frame cut short by the server disconnects and reconnects`() {
        session().start()
        val conn = server.awaitConnection()
        conn.sendRaw(int32(50) + byteArrayOf(1, 2, 3))
        conn.close()
        assertReconnectsAndRecovers { assertTrue(it.contains("middle of a frame"), it) }
    }
}
