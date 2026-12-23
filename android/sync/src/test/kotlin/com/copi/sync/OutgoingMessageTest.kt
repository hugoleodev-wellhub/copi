package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.protocol.ClipboardContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class OutgoingMessageTest : SessionFixture() {
    @Test
    fun `a text message carries the text, the client id and the timestamp as given`() {
        val m = OutgoingMessage.text("héllo\nworld", "android-0123456789abcdef", 1_766_400_123)
        assertEquals(ClipboardContent.Text("héllo\nworld"), m.content)
        assertEquals("android-0123456789abcdef", m.clientId)
        assertEquals(1_766_400_123L, m.timestamp) // seconds, not milliseconds
    }

    @Test
    fun `the message survives the wire with its client id and seconds timestamp`() {
        val m = OutgoingMessage.text("x", "android-me", 1_766_400_123)
        val json = String(ClipboardCodec.encodeBody(m), Charsets.UTF_8)
        assertEquals("""{"content":{"Text":"x"},"timestamp":1766400123,"client_id":"android-me"}""", json)
        assertEquals(m, ClipboardCodec.decodeBody(json.toByteArray()))
    }

    @Test
    fun `the server's echo of a message built with the session's id is dropped`() {
        val session = session(config(server.port, clientId = "android-me"))
        session.start()
        val conn = server.awaitConnection()
        recorder.awaitState<SyncState.Connected>()
        assertEquals(SendResult.Sent, session.send(OutgoingMessage.text("mine", "android-me", 1)))
        val sent = conn.receive()
        assertIs<ClipboardContent.Text>(sent.content)
        conn.send(sent) // what the real server does: broadcast to everyone, the sender included
        conn.send(text("from the pc", clientId = "tray")) // a different client, must be delivered
        assertEquals("from the pc", (recorder.nextMessage().content as ClipboardContent.Text).text)
        assertEquals(0, recorder.messages.size)
    }
}
