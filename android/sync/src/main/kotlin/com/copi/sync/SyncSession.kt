package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.protocol.ClipboardMessage
import com.copi.protocol.ProtocolException
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tunables of a [SyncSession]. The defaults are the production values; tests shrink them.
 *
 * @property host server host name or IP (a Tailscale address or MagicDNS name); resolved again on every attempt
 * @property clientId this client's id (see [ClientId]); messages carrying it are our own echoes
 * @property connectTimeoutMs TCP connect timeout, same as the Rust client's `CONNECT_TIMEOUT`
 * @property frameTimeoutMs once the first byte of a frame has arrived, the whole frame must arrive within this
 * @property healthyConnectionMs a connection that stayed up this long resets the reconnect backoff
 */
public data class SyncConfig(
    val host: String,
    val port: Int,
    val clientId: String,
    val connectTimeoutMs: Int = 10_000,
    val frameTimeoutMs: Long = 30_000,
    val healthyConnectionMs: Long = 10_000,
)

/**
 * One long-lived, self-reconnecting connection to a copi server.
 *
 * A single worker thread (`copi-sync-N`) loops: resolve the host, connect, read frames until the
 * connection ends, wait out the [Backoff], repeat. It never gives up until [stop].
 *
 * **Receiving.** Frames are decoded with [ClipboardCodec] and handed to [SyncListener.onMessage], except
 * messages whose `client_id` equals [SyncConfig.clientId]: the server broadcasts every message to every
 * client including its sender, and the Rust client drops those echoes the same way. Messages without a
 * `client_id` are delivered.
 *
 * **Timeouts.** The server sends nothing when the clipboard is idle (no heartbeats), so waiting for a frame
 * to start blocks forever. Once its first byte has arrived the whole frame has [SyncConfig.frameTimeoutMs]
 * to complete, so a peer that announces a (up to 10 MB) frame and stalls cannot pin a buffer and the
 * thread. Because an idle half-open connection is otherwise only noticed by TCP keep-alive (hours),
 * callers should call [nudge] when the network changes.
 *
 * **Failures.** Any [IOException] ends the connection. After a [ProtocolException] the stream may be out
 * of sync (a bad length), so there is no resync attempt: the socket is dropped and a new one opened.
 *
 * **Reconnecting.** Delays come from [Backoff] (1 s doubling to 60 s by default, jittered), and the
 * backoff restarts from the minimum after a connection that lasted at least
 * [SyncConfig.healthyConnectionMs], after any frame received, and after a [nudge].
 *
 * **Privacy.** Clipboard content only ever travels to [SyncListener.onMessage]; states, results and the
 * optional [logger] carry metadata only.
 *
 * Usage: [start] once, [send] from any thread, [stop] when done (idempotent). A stopped session cannot
 * be restarted; make a new one.
 *
 * @param socketFactory creates the (unconnected) socket for each attempt
 * @param resolver host name to address, called on every attempt so a failed or stale lookup is never cached
 * @param clock monotonic milliseconds, used to tell healthy connections from flapping ones
 */
public class SyncSession(
    private val config: SyncConfig,
    private val listener: SyncListener,
    private val backoff: Backoff = Backoff(),
    private val socketFactory: () -> Socket = { Socket() },
    private val resolver: (String) -> InetAddress = { InetAddress.getByName(it) },
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val threadFactory: ThreadFactory = DaemonThreadFactory(),
    private val logger: (String) -> Unit = {},
) {
    /** What the worker, [nudge] and [stop] share; every field below is guarded by it. */
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private var started = false
    private var nudged = false
    private var current: Socket? = null

    @Volatile private var stopRequested = false

    /** Serialises listener callbacks and fences off everything after [SyncState.Stopped]. */
    private val callbackLock = ReentrantLock()
    private var finished = false

    private val writeLock = Any()

    @Volatile private var connection: Connection? = null
    private var worker: Thread? = null

    /** Starts the worker thread. No-op if already started or stopped. */
    public fun start() {
        lock.withLock {
            if (started || stopRequested) return
            started = true
            worker = threadFactory.newThread { run() }.also { it.start() }
        }
    }

    /**
     * Writes [message] to the live connection, as one frame that never interleaves with another
     * [send]. Safe from any thread but blocking: it returns once the bytes are handed to the OS, which
     * for a peer that stopped reading can take long (there is no write timeout), so call it off the UI
     * thread. Returns [SendResult.NotConnected] right away when there is no connection; nothing is queued.
     */
    public fun send(message: ClipboardMessage): SendResult = synchronized(writeLock) {
        val conn = connection ?: return SendResult.NotConnected
        try {
            ClipboardCodec.writeMessage(conn.output, message)
            SendResult.Sent
        } catch (e: ProtocolException) {
            SendResult.Failed(e.message ?: "message cannot be framed") // nothing was written
        } catch (e: IOException) {
            conn.close() // the read loop notices and reconnects
            SendResult.Failed("write failed: ${describeIo(e)}")
        }
    }

    /**
     * Tells the session the network changed (the platform's "network available" callback, in the
     * Android app). It aborts the current attempt or connection, if any, and reconnects right away
     * with a fresh backoff, which also cuts a pending backoff sleep short. This is how a half-open
     * connection on a dead network is detected without heartbeats. A "network lost" callback may call
     * it too, at the price of one failed attempt before the backoff resumes. No-op once stopped.
     */
    public fun nudge() {
        lock.withLock {
            if (!started || stopRequested) return
            nudged = true
            current.closeQuietly()
            wake.signalAll()
        }
    }

    /**
     * Stops the session: closes the socket, interrupts any connect or sleep, waits up to
     * [JOIN_TIMEOUT_MS] for the worker (it may be stuck in a DNS lookup, which cannot be interrupted; it
     * is a daemon thread and exits as soon as the lookup returns) and delivers [SyncState.Stopped]. Idempotent;
     * safe to call from a listener callback.
     */
    public fun stop() {
        val toJoin = lock.withLock {
            stopRequested = true
            current.closeQuietly()
            wake.signalAll()
            worker
        }
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            toJoin.join(JOIN_TIMEOUT_MS)
            if (toJoin.isAlive) logger("worker still busy after ${JOIN_TIMEOUT_MS}ms")
        }
        callbackLock.withLock {
            if (finished) return
            finished = true
            deliver { listener.onState(SyncState.Stopped) }
        }
    }

    // --- worker ------------------------------------------------------------------------------------

    private fun run() {
        while (!stopRequested) attempt()
    }

    /** One connect + read cycle plus the wait before the next one. */
    private fun attempt() {
        emit { listener.onState(SyncState.Connecting) }
        val state = AttemptState()
        val reason = try {
            connectAndRead(state)
        } catch (e: Exception) {
            describe(e, state.connected)
        } finally {
            connection = null
            lock.withLock {
                current.closeQuietly()
                current = null
            }
        }
        if (stopRequested) return

        if (state.connectedAt >= 0 && clock() - state.connectedAt >= config.healthyConnectionMs) backoff.reset()
        val nudgedNow = lock.withLock { nudged }
        val delay = if (nudgedNow) 0 else backoff.nextDelayMs()
        emit {
            val shown = if (nudgedNow) "network change, reconnecting" else reason
            listener.onState(SyncState.Disconnected(shown, delay))
        }
        if (sleep(delay)) backoff.reset()
    }

    private class AttemptState {
        var connected = false
        var connectedAt = -1L
    }

    /** Returns the reason the connection ended when that is not an exception; throws otherwise. */
    private fun connectAndRead(state: AttemptState): String {
        val address = resolver(config.host)
        val socket = socketFactory()
        lock.withLock {
            if (stopRequested) {
                socket.closeQuietly()
                return "stopped"
            }
            nudged = false // a nudge before this point is already satisfied by starting a fresh attempt
            current = socket
        }
        socket.connect(InetSocketAddress(address, config.port), config.connectTimeoutMs)
        socket.tcpNoDelay = true
        socket.keepAlive = true

        val conn = Connection(socket, config.frameTimeoutMs)
        connection = conn
        state.connected = true
        state.connectedAt = clock()
        emit { listener.onState(SyncState.Connected("${address.hostAddress}:${config.port}")) }

        while (conn.input.awaitFrame()) {
            val message = ClipboardCodec.readMessage(conn.input)
            backoff.reset() // the link demonstrably works
            if (message.clientId == config.clientId) continue // our own echo
            emit { listener.onMessage(message) }
        }
        return "server closed the connection"
    }

    /** Waits up to [delayMs]; returns true if cut short by [nudge]. */
    private fun sleep(delayMs: Long): Boolean = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(delayMs)
        while (!stopRequested && !nudged && remaining > 0) remaining = wake.awaitNanos(remaining)
        nudged.also { nudged = false }
    }

    // --- listener plumbing -------------------------------------------------------------------------

    /** Delivers unless the session is stopping; callbacks never overlap and never follow [SyncState.Stopped]. */
    private fun emit(block: () -> Unit) {
        callbackLock.withLock {
            if (finished || stopRequested) return
            deliver(block)
        }
    }

    private fun deliver(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            // Class only: the message of a listener's exception could quote what it was handed.
            logger("listener threw ${e.javaClass.name}")
        }
    }

    // --- failure descriptions: exception types and fixed text only -----------------------------------

    private fun describe(e: Exception, connected: Boolean): String = when (e) {
        is ProtocolException -> "protocol error: ${e.message}" // built from fixed text and numbers only
        is SocketTimeoutException ->
            if (connected) "frame not completed within ${config.frameTimeoutMs}ms" else "connect timed out"
        is EOFException -> "connection closed in the middle of a frame"
        is UnknownHostException -> "cannot resolve ${config.host}"
        is IOException -> describeIo(e)
        else -> "unexpected ${e.javaClass.simpleName}"
    }

    private fun describeIo(e: IOException): String = "${e.javaClass.simpleName}: ${e.message ?: "I/O error"}"

    private fun Socket?.closeQuietly() {
        try {
            this?.close()
        } catch (_: IOException) {
            // nothing useful to do
        }
    }

    /** The output half and the frame-aware input half of a connected socket. */
    private class Connection(val socket: Socket, frameTimeoutMs: Long) {
        val output = socket.getOutputStream()
        val input = FrameInput(socket, frameTimeoutMs)

        fun close() {
            try {
                socket.close()
            } catch (_: IOException) {
                // already gone
            }
        }
    }

    /**
     * Applies the "no timeout while idle, bounded once a frame started" rule to the socket's input without
     * touching the codec: [awaitFrame] blocks with no timeout for the first byte, then every read of
     * that frame is limited to what remains of one [frameTimeoutMs] deadline for the entire frame, so
     * a slow trickle cannot stretch it either.
     */
    private class FrameInput(private val socket: Socket, private val frameTimeoutMs: Long) : InputStream() {
        private val raw = socket.getInputStream()
        private var firstByte = -1
        private var deadlineNanos = 0L

        /** Blocks until a frame starts (true) or the peer closed the connection between frames (false). */
        fun awaitFrame(): Boolean {
            socket.soTimeout = 0
            val first = raw.read()
            if (first < 0) return false
            firstByte = first
            deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(frameTimeoutMs)
            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (firstByte >= 0) {
                buffer[offset] = firstByte.toByte()
                firstByte = -1
                return 1
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            if (remainingMs <= 0) throw SocketTimeoutException("frame deadline passed")
            socket.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return raw.read(buffer, offset, length)
        }
    }

    private class DaemonThreadFactory : ThreadFactory {
        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "$THREAD_PREFIX-${counter.incrementAndGet()}").apply { isDaemon = true }
    }

    public companion object {
        /** Name prefix of the worker thread, e.g. for leak checks. */
        public const val THREAD_PREFIX: String = "copi-sync"

        /** How long [stop] waits for the worker. */
        public const val JOIN_TIMEOUT_MS: Long = 2_000

        private const val NANOS_PER_MILLI = 1_000_000L
        private val counter = AtomicInteger()
    }
}
