package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.protocol.ClipboardMessage
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import kotlin.test.AfterTest

/** Base for session tests: owns a fake server and a recorder, and stops every session it created. */
abstract class SessionFixture {
    protected val server = FakeServer()
    protected val recorder = Recorder()
    private val sessions = mutableListOf<SyncSession>()

    protected fun session(
        config: SyncConfig = config(server.port),
        backoff: Backoff = fastBackoff(),
        socketFactory: () -> Socket = { Socket() },
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).asList() },
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
        readFrame: (InputStream) -> ClipboardMessage = ClipboardCodec::readMessage,
    ): SyncSession = SyncSession(
        config, recorder, backoff,
        socketFactory = socketFactory, resolver = resolver, clock = clock, readFrame = readFrame,
    ).also { sessions += it }

    @AfterTest
    fun tearDown() {
        sessions.forEach { it.stop() }
        server.close()
    }
}
