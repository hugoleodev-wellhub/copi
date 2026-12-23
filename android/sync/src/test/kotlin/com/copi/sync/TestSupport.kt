package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

const val WAIT_MS = 5_000L

/** A stand-in for the copi server on a loopback port, speaking the real codec. */
class FakeServer : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val accepted = LinkedBlockingQueue<Socket>()
    private val all = CopyOnWriteArrayList<Socket>()
    val port: Int = server.localPort

    init {
        Thread({
            try {
                while (true) {
                    val socket = server.accept()
                    all += socket
                    accepted += socket
                }
            } catch (_: IOException) {
                // server closed
            }
        }, "fake-server-accept").apply { isDaemon = true }.start()
    }

    fun awaitConnection(timeoutMs: Long = WAIT_MS): Socket =
        accepted.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("no client connected within ${timeoutMs}ms")

    /** True if a client connected (again) within [timeoutMs]. */
    fun connectionWithin(timeoutMs: Long): Boolean = accepted.poll(timeoutMs, TimeUnit.MILLISECONDS) != null

    override fun close() {
        server.close()
        all.forEach { try { it.close() } catch (_: IOException) { } }
    }
}

/** A port nothing listens on (bound, then released). */
fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

fun Socket.send(message: ClipboardMessage) = ClipboardCodec.writeMessage(getOutputStream(), message)

fun Socket.sendRaw(bytes: ByteArray) {
    getOutputStream().write(bytes)
    getOutputStream().flush()
}

/** Reads one frame the client sent. */
fun Socket.receive(timeoutMs: Int = WAIT_MS.toInt()): ClipboardMessage {
    soTimeout = timeoutMs
    return ClipboardCodec.readMessage(getInputStream())
}

fun int32(value: Long): ByteArray = ByteBuffer.allocate(4).putInt(value.toInt()).array()

fun text(text: String, clientId: String? = null, timestamp: Long = 1_766_400_000) =
    ClipboardMessage(ClipboardContent.Text(text), timestamp, clientId)

/** Collects what a session reports. */
class Recorder : SyncListener {
    val messages = LinkedBlockingQueue<ClipboardMessage>()
    val history = CopyOnWriteArrayList<SyncState>()
    private val pendingStates = LinkedBlockingQueue<SyncState>()

    @Volatile var onMessageHook: (ClipboardMessage) -> Unit = {}
    @Volatile var onStateHook: (SyncState) -> Unit = {}

    override fun onMessage(message: ClipboardMessage) {
        messages += message
        onMessageHook(message)
    }

    override fun onState(state: SyncState) {
        history += state
        pendingStates += state
        onStateHook(state)
    }

    fun nextMessage(timeoutMs: Long = WAIT_MS): ClipboardMessage =
        messages.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("no message within ${timeoutMs}ms")

    /** Consumes states in order until one matches [predicate] and returns it. */
    inline fun <reified T : SyncState> awaitState(
        timeoutMs: Long = WAIT_MS,
        crossinline predicate: (T) -> Boolean = { true },
    ): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val left = deadline - System.nanoTime()
            val state = pollState(TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(0))
                ?: error("no ${T::class.simpleName} within ${timeoutMs}ms; saw $history")
            if (state is T && predicate(state)) return state
        }
    }

    fun pollState(timeoutMs: Long): SyncState? = pendingStates.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun disconnectDelays(): List<Long> = history.filterIsInstance<SyncState.Disconnected>().map { it.willRetryInMs }
}

/** Deterministic delays for tests: exactly 10, 20, 40, 40, ... ms. */
fun fastBackoff() = Backoff(minDelayMs = 10, maxDelayMs = 40, jitterFraction = 0.0, random = { 0.0 })

fun config(
    port: Int,
    clientId: String = "android-test",
    frameTimeoutMs: Long = 30_000,
    frameBytesPerSecond: Long = 64_000,
    healthyConnectionMs: Long = 10_000,
) = SyncConfig(
    "127.0.0.1", port, clientId,
    frameTimeoutMs = frameTimeoutMs, frameBytesPerSecond = frameBytesPerSecond, healthyConnectionMs = healthyConnectionMs,
)

fun liveSyncThreads(): List<Thread> =
    Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith(SyncSession.THREAD_PREFIX) }

/** Polls [condition] until true; for assertions about thread teardown and the like. */
fun eventually(timeoutMs: Long = WAIT_MS, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        if (condition()) return true
        Thread.sleep(5)
    }
    return condition()
}
