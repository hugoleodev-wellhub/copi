package com.copi.sync

import com.copi.protocol.ClipboardCodec
import com.copi.protocol.ClipboardMessage
import com.copi.protocol.MessageTooLargeException
import com.copi.protocol.ProtocolException
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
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
 * @property connectTimeoutMs TCP connect timeout for one address, same as the Rust client's `CONNECT_TIMEOUT`;
 *   a host that resolves to several addresses is tried address by address within a budget of twice this
 *   (see [SyncSession])
 * @property frameTimeoutMs base allowance for a frame: once its first byte has arrived, the whole frame must
 *   arrive within this plus [frameBytesPerSecond]-scaled time for the length it announces
 * @property frameBytesPerSecond the slowest sustained rate a frame may arrive at: a frame announcing `n` bytes
 *   gets `frameTimeoutMs + n / frameBytesPerSecond` in total (10 MB: about 186 s with the defaults), so a big
 *   frame on a slow link is not lost, while a stalled or trickling peer is still cut off
 * @property healthyConnectionMs a connection that stayed up this long resets the reconnect backoff
 */
public data class SyncConfig(
    val host: String,
    val port: Int,
    val clientId: String,
    val connectTimeoutMs: Int = 10_000,
    val frameTimeoutMs: Long = 30_000,
    val frameBytesPerSecond: Long = 64_000,
    val healthyConnectionMs: Long = 10_000,
) {
    init {
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" } // 0 means "wait forever" to Socket.connect
        require(frameTimeoutMs > 0) { "frameTimeoutMs must be positive" }
        require(frameBytesPerSecond > 0) { "frameBytesPerSecond must be positive" }
    }
}

/**
 * One long-lived, self-reconnecting connection to a copi server.
 *
 * A single worker thread (`copi-sync-N`) loops: resolve the host, connect, read frames until the
 * connection ends, wait out the [Backoff], repeat. It never gives up until [stop].
 *
 * **Addresses.** A host name can resolve to several addresses (a dual-stack name may list IPv6 first while
 * the server only listens on IPv4). Each cycle resolves again and tries the addresses in the resolver's
 * order, skipping repeats (by [InetAddress] equality, which ignores an IPv6 scope id) and trying at most
 * [MAX_ADDRESSES], until one connects; the state reports the one that did. The rule that keeps dead addresses
 * from stalling a cycle: the cycle has a budget of twice [SyncConfig.connectTimeoutMs], counted from
 * the start of the first attempt (name resolution is not part of it); each attempt's timeout is
 * [SyncConfig.connectTimeoutMs] or what is left of the budget, whichever is smaller, and no new attempt starts once
 * the budget is spent. So a refused address costs nothing, one black hole costs up to the connect timeout, and
 * the whole cycle never takes more than twice that (20 s by default) however many addresses are dead. If
 * none connects, the cycle ends like a single failed attempt would, with the last failure's reason, and the
 * backoff applies. [nudge] and [stop] abort the sequence: the socket being connected is closed and no further
 * address is tried.
 *
 * **Receiving.** Frames are decoded with [ClipboardCodec] and handed to [SyncListener.onMessage], except
 * messages whose `client_id` equals [SyncConfig.clientId]: the server broadcasts every message to every
 * client including its sender, and the Rust client drops those echoes the same way. Messages without a
 * `client_id` are delivered.
 *
 * **Timeouts.** The server sends nothing when the clipboard is idle (no heartbeats), so waiting for a frame
 * to start blocks forever. Once its first byte has arrived the whole frame has to complete within
 * [SyncConfig.frameTimeoutMs] plus time proportional to the length it announces
 * ([SyncConfig.frameBytesPerSecond]), so a peer that announces a (up to 10 MB) frame and stalls cannot pin
 * a buffer and the thread, while a big frame that really is arriving, slowly, is not given up on. Because an idle half-open connection is otherwise only noticed by TCP keep-alive (hours),
 * callers should call [nudge] when the network changes.
 *
 * **Failures.** Any [IOException] ends the connection. A frame too big for the device's heap
 * ([OutOfMemoryError] while reading or decoding it, the one [Error] that is handled) ends it too, with a
 * fixed reason and no content; the memory is released and the session reconnects. After a [ProtocolException] the stream may be out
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
 * @param resolver host name to its addresses in the order to try them (`InetAddress.getAllByName` in
 *   production), called on every attempt so a failed or stale lookup is never cached; it throws
 *   [UnknownHostException] when the name does not resolve, and an empty list counts as that
 * @param clock monotonic milliseconds, used to tell healthy connections from flapping ones
 * @param readFrame reads and decodes one frame once it has started; [ClipboardCodec.readMessage] in
 *   production, replaceable so tests can simulate a frame the heap cannot hold
 */
public class SyncSession(
    private val config: SyncConfig,
    private val listener: SyncListener,
    private val backoff: Backoff = Backoff(),
    private val socketFactory: () -> Socket = { Socket() },
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).asList() },
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val threadFactory: ThreadFactory = DaemonThreadFactory(),
    private val logger: (String) -> Unit = {},
    private val readFrame: (InputStream) -> ClipboardMessage = ClipboardCodec::readMessage,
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
     * thread. Returns [SendResult.NotConnected] right away when there is no connection (nothing is queued) and
     * [SendResult.TooLarge] for a message that does not fit in a frame (the connection stays up).
     */
    public fun send(message: ClipboardMessage): SendResult = synchronized(writeLock) {
        val conn = connection ?: return SendResult.NotConnected
        try {
            ClipboardCodec.writeMessage(conn.output, message)
            SendResult.Sent
        } catch (_: MessageTooLargeException) {
            SendResult.TooLarge // nothing was written, the connection is fine
        } catch (e: ProtocolException) {
            SendResult.Failed(e.message ?: "message cannot be framed") // nothing was written
        } catch (e: IOException) {
            conn.close() // the read loop notices and reconnects
            SendResult.Failed("write failed: ${describeIo(e)}")
        }
    }

    /**
     * Tells the session the network changed (the platform's "network available" or "VPN up" callbacks, in the
     * Android app). It aborts the current attempt or connection, if any (including the rest of a multi-address
     * sequence), and reconnects right away with a fresh backoff, which also cuts a pending backoff sleep
     * short. This is how a half-open connection on a dead network is detected without heartbeats. A "network
     * lost" callback may call it too, at the price of one failed attempt before the backoff resumes. No-op
     * once stopped.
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
            describe(e, state)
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
        var input: FrameInput? = null
    }

    /** Returns the reason the connection ended when that is not an exception; throws otherwise. */
    private fun connectAndRead(state: AttemptState): String {
        val addresses = resolver(config.host)
        if (addresses.isEmpty()) throw UnknownHostException(config.host)
        val (socket, address) = connectToFirstReachable(addresses.distinct().take(MAX_ADDRESSES)) ?: return "stopped"
        socket.tcpNoDelay = true
        socket.keepAlive = true

        val conn = Connection(socket, config)
        connection = conn
        state.input = conn.input
        state.connected = true
        state.connectedAt = clock()
        emit { listener.onState(SyncState.Connected("${address.hostAddress}:${config.port}")) }

        while (conn.input.awaitFrame()) {
            val message = try {
                readFrame(conn.input)
            } catch (_: OutOfMemoryError) {
                // Only this allocation-heavy step is covered: a frame of up to 10 MB is held as bytes, as
                // text and as parsed strings at once. Its references are gone once this unwinds, the
                // socket is closed by the caller, and the next attempt starts clean.
                logger("out of memory while reading a frame")
                return FRAME_TOO_LARGE
            }
            backoff.reset() // the link demonstrably works
            if (message.clientId == config.clientId) continue // our own echo
            emit { listener.onMessage(message) }
        }
        return "server closed the connection"
    }

    /**
     * Connects to the first of [addresses] that accepts, within the per-cycle budget described on the class.
     * Returns null if the session was stopped meanwhile (the socket is closed); throws the last failure when
     * none connected, or the failure that [nudge] or [stop] caused, which the caller reads as an abort.
     */
    private fun connectToFirstReachable(addresses: List<InetAddress>): Pair<Socket, InetAddress>? {
        val startNanos = System.nanoTime()
        val budgetMs = config.connectTimeoutMs.toLong() * CYCLE_BUDGET_FACTOR
        var lastFailure: IOException? = null
        for ((index, address) in addresses.withIndex()) {
            val leftMs = budgetMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            if (index > 0 && leftMs <= 0) break
            val timeoutMs = if (index == 0) config.connectTimeoutMs else minOf(config.connectTimeoutMs.toLong(), leftMs).toInt()
            val socket = socketFactory()
            lock.withLock {
                if (stopRequested) {
                    socket.closeQuietly()
                    return null
                }
                if (index == 0) {
                    nudged = false // a nudge before this point is already satisfied by starting a fresh attempt
                } else if (nudged) {
                    socket.closeQuietly()
                    throw checkNotNull(lastFailure) // a nudge during the previous address: abort the sequence
                }
                current = socket
            }
            try {
                socket.connect(InetSocketAddress(address, config.port), timeoutMs)
                return socket to address
            } catch (e: IOException) {
                socket.closeQuietly()
                // Closing the socket is how nudge() and stop() interrupt a connect: that is an abort, not a
                // dead address, so do not go on to the next one.
                if (lock.withLock { stopRequested || nudged }) throw e
                lastFailure = e
            }
        }
        throw checkNotNull(lastFailure)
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

    private fun describe(e: Exception, state: AttemptState): String = when (e) {
        is ProtocolException -> "protocol error: ${e.message}" // built from fixed text and numbers only
        is SocketTimeoutException ->
            if (state.connected) "frame not completed within ${state.input?.allowedMs ?: config.frameTimeoutMs}ms" else "connect timed out"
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
    private class Connection(val socket: Socket, config: SyncConfig) {
        val output = socket.getOutputStream()
        val input = FrameInput(socket, config.frameTimeoutMs, config.frameBytesPerSecond)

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
     * touching the codec's rules.
     *
     * [awaitFrame] blocks with no timeout for the first byte. Then it reads the rest of the 4-byte length
     * prefix itself (within the base allowance) to learn how long the frame is, sets one deadline for the
     * entire frame, `base + length / rate` (so a slow trickle cannot stretch it, and a big frame gets time
     * to arrive), and replays the prefix to the codec, which still decides whether the length is valid:
     * for a length it rejects it throws before reading anything else, so the deadline never applies.
     */
    private class FrameInput(
        private val socket: Socket,
        private val baseTimeoutMs: Long,
        private val bytesPerSecond: Long,
    ) : InputStream() {
        private val raw = socket.getInputStream()
        private val prefix = ByteArray(PREFIX_SIZE)
        private var replayed = PREFIX_SIZE // how much of [prefix] the codec has been given; all of it: nothing to replay
        private var deadlineNanos = 0L

        /** What the current frame was given in total, for the failure reason. */
        @Volatile var allowedMs: Long = baseTimeoutMs
            private set

        /** Blocks until a frame starts (true) or the peer closed the connection between frames (false). */
        fun awaitFrame(): Boolean {
            socket.soTimeout = 0
            val first = raw.read()
            if (first < 0) return false
            val startedNanos = System.nanoTime()
            allowedMs = baseTimeoutMs
            deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(baseTimeoutMs)
            prefix[0] = first.toByte()
            var have = 1
            while (have < PREFIX_SIZE) {
                val n = readWithinDeadline(prefix, have, PREFIX_SIZE - have)
                if (n < 0) throw EOFException("Stream ended after $have of $PREFIX_SIZE bytes of length prefix")
                have += n
            }
            // The bound only limits how much time a length can earn; whether it is valid is the codec's call.
            val announced = ByteBuffer.wrap(prefix).getInt().toLong() and U32_MAX
            val earned = announced.coerceAtMost(ClipboardCodec.MAX_FRAME_LENGTH.toLong())
            allowedMs = (baseTimeoutMs + earned * MILLIS_PER_SECOND / bytesPerSecond).coerceAtMost(MAX_FRAME_ALLOWANCE_MS)
            deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(allowedMs)
            replayed = 0
            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (replayed < PREFIX_SIZE) {
                val n = minOf(length, PREFIX_SIZE - replayed)
                System.arraycopy(prefix, replayed, buffer, offset, n)
                replayed += n
                return n
            }
            return readWithinDeadline(buffer, offset, length)
        }

        private fun readWithinDeadline(buffer: ByteArray, offset: Int, length: Int): Int {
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

        /** The most addresses one cycle tries; the rest of a longer list is ignored. */
        public const val MAX_ADDRESSES: Int = 4

        /** A cycle's connect budget, in multiples of [SyncConfig.connectTimeoutMs]. */
        private const val CYCLE_BUDGET_FACTOR = 2

        /** How long [stop] waits for the worker. */
        public const val JOIN_TIMEOUT_MS: Long = 2_000

        /** The reason shown when a frame does not fit in memory. Fixed text: the frame is never described. */
        private const val FRAME_TOO_LARGE = "frame too large for this device"

        private const val NANOS_PER_MILLI = 1_000_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val PREFIX_SIZE = 4

        /** Ceiling for any one frame's allowance, whatever the configuration, so the deadline arithmetic cannot overflow. */
        private val MAX_FRAME_ALLOWANCE_MS = TimeUnit.HOURS.toMillis(1)
        private const val U32_MAX = 0xFFFF_FFFFL
        private val counter = AtomicInteger()
    }
}
