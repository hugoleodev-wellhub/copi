package com.copi.sync

import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncSessionReceiveTest : SessionFixture() {
    @Test
    fun `reports Connecting then Connected with the server address`() {
        val session = session().also { it.start() }
        assertEquals(SyncState.Connecting, recorder.awaitState<SyncState.Connecting>())
        val connected = recorder.awaitState<SyncState.Connected>()
        assertEquals("127.0.0.1:${server.port}", connected.address)
        session.stop()
    }

    @Test
    fun `delivers text, html and image messages`() {
        session().start()
        val conn = server.awaitConnection()
        val messages = listOf(
            text("hello", "windows-1"),
            ClipboardMessage(ClipboardContent.Html("<b>x</b>", "x"), 1_766_400_001, "macos-2"),
            ClipboardMessage(ClipboardContent.Image("iVBORw0KGgo=", 2, 3), 1_766_400_002, "linux-3"),
        )
        messages.forEach(conn::send)
        messages.forEach { assertEquals(it, recorder.nextMessage()) }
    }

    @Test
    fun `delivers a large frame`() {
        session().start()
        val conn = server.awaitConnection()
        val big = text("x".repeat(3_000_000), "linux-1")
        conn.send(big)
        assertEquals(big, recorder.nextMessage())
    }

    @Test
    fun `drops our own echo but delivers other clients and messages without a client id`() {
        session(config(server.port, clientId = "android-me")).start()
        val conn = server.awaitConnection()
        conn.send(text("echo", "android-me"))
        conn.send(text("other", "android-other"))
        conn.send(text("anonymous", null))
        assertEquals("other", (recorder.nextMessage().content as ClipboardContent.Text).text)
        assertEquals("anonymous", (recorder.nextMessage().content as ClipboardContent.Text).text)
        assertNull(recorder.messages.poll())
    }

    @Test
    fun `server closing triggers Disconnected and a reconnect that keeps delivering`() {
        session().start()
        server.awaitConnection().close()
        val disconnected = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("server closed the connection", disconnected.reason)
        assertEquals(10, disconnected.willRetryInMs)

        val second = server.awaitConnection()
        second.send(text("after reconnect", "linux-1"))
        assertEquals(text("after reconnect", "linux-1"), recorder.nextMessage())
    }

    @Test
    fun `connection is configured with a 10 second connect timeout, no delay and keep alive`() {
        var connectTimeout = -1
        lateinit var created: Socket
        val session = session(socketFactory = {
            object : Socket() {
                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                    connectTimeout = timeout
                    super.connect(endpoint, timeout)
                }
            }.also { created = it }
        })
        session.start()
        recorder.awaitState<SyncState.Connected>()
        assertEquals(10_000, connectTimeout)
        assertTrue(created.tcpNoDelay)
        assertTrue(created.keepAlive)
        assertEquals((created.remoteSocketAddress as InetSocketAddress).port, server.port)
    }

    @Test
    fun `resolves the host on every attempt and does not cache a failed lookup`() {
        val lookups = AtomicInteger()
        session(resolver = {
            if (lookups.incrementAndGet() == 1) throw UnknownHostException(it)
            listOf(InetAddress.getByName("127.0.0.1"))
        }).start()

        val failed = recorder.awaitState<SyncState.Disconnected>()
        assertEquals("cannot resolve 127.0.0.1", failed.reason)
        recorder.awaitState<SyncState.Connected>()
        server.awaitConnection().close()
        recorder.awaitState<SyncState.Disconnected>()
        recorder.awaitState<SyncState.Connected>()
        assertTrue(lookups.get() >= 3, "looked up ${lookups.get()} times")
    }

    @Test
    fun `listener exceptions do not kill the session`() {
        recorder.onMessageHook = { throw IllegalStateException("boom from listener") }
        recorder.onStateHook = { if (it is SyncState.Connecting) throw IllegalStateException("boom") }
        session().start()
        val conn = server.awaitConnection()
        conn.send(text("one", "linux-1"))
        conn.send(text("two", "linux-1"))
        assertEquals("one", (recorder.nextMessage().content as ClipboardContent.Text).text)
        assertEquals("two", (recorder.nextMessage().content as ClipboardContent.Text).text)
        assertIs<SyncState.Connected>(recorder.history.first { it is SyncState.Connected })
    }
}
