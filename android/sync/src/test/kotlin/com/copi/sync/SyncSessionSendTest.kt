package com.copi.sync

import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SyncSessionSendTest : SessionFixture() {
    @Test
    fun `send before start and after a disconnect says not connected`() {
        val session = session()
        assertEquals(SendResult.NotConnected, session.send(text("nope")))

        val port = closedPort()
        val offline = SyncSession(config(port), recorder, fastBackoff())
        offline.start()
        recorder.awaitState<SyncState.Disconnected>()
        assertEquals(SendResult.NotConnected, offline.send(text("nope")))
        offline.stop()
    }

    @Test
    fun `send while connected arrives decoded at the server`() {
        val session = session(config(server.port, clientId = "android-me"))
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        val html = ClipboardMessage(ClipboardContent.Html("<i>é</i>", "é"), 1_766_400_005, "android-me")
        assertEquals(SendResult.Sent, session.send(html))
        assertEquals(html, conn.receive())
    }

    @Test
    fun `concurrent sends produce intact, non interleaved frames`() {
        val session = session(config(server.port, clientId = "android-me"))
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()

        val threads = 8
        val perThread = 20
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { t ->
                pool.execute {
                    start.await()
                    repeat(perThread) { i ->
                        // Big enough to span several TCP segments, distinct per message.
                        val payload = "$t-$i-" + "x".repeat(50_000 + t * 1_000 + i)
                        assertIs<SendResult.Sent>(session.send(text(payload, "android-me")))
                    }
                }
            }
            start.countDown()
            val seen = HashSet<String>()
            repeat(threads * perThread) {
                val text = (conn.receive().content as ClipboardContent.Text).text
                val (t, i, rest) = text.split("-", limit = 3)
                assertEquals("x".repeat(50_000 + t.toInt() * 1_000 + i.toInt()), rest)
                assertTrue(seen.add("$t-$i"), "duplicate $t-$i")
            }
            assertEquals(threads * perThread, seen.size)
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `a message too large for the protocol fails without dropping the connection`() {
        val session = session()
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        assertEquals(SendResult.TooLarge, session.send(text("y".repeat(10_000_001))))
        assertEquals(SendResult.Sent, session.send(text("small")))
        assertEquals(text("small"), conn.receive())
        assertTrue(recorder.history.none { it is SyncState.Disconnected })
    }

    @Test
    fun `a text under the char limit whose UTF-8 is over it is TooLarge and the connection survives`() {
        val session = session()
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        // 4 million euro signs: 4 million chars, so SendPolicy.precheck lets it through, but 12 MB as UTF-8.
        val euros = "\u20AC".repeat(4_000_000)
        assertEquals(null, SendPolicy.precheck(euros))
        val result = session.send(text(euros))
        assertEquals(SendResult.TooLarge, result)
        assertEquals(SendOutcome.TOO_LARGE, SendPolicy.outcome(result))
        assertEquals(SendResult.Sent, session.send(text("next one")))
        assertEquals(text("next one"), conn.receive()) // nothing of the rejected frame was written before it
        assertTrue(recorder.history.none { it is SyncState.Disconnected })
    }

    @Test
    fun `a message that cannot be framed for another reason is Failed, not TooLarge`() {
        val session = session()
        session.start()
        server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        assertIs<SendResult.Failed>(session.send(text("x", timestamp = -1)))
    }

    @Test
    fun `a broken connection makes send fail and the session reconnects`() {
        val session = session()
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        conn.setSoLinger(true, 0)
        conn.close() // RST
        recorder.awaitState<SyncState.Disconnected>()
        server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        assertEquals(SendResult.Sent, session.send(text("again")))
    }
}
