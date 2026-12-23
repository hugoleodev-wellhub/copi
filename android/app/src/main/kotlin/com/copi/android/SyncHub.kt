package com.copi.android

import android.os.Handler
import android.os.Looper
import com.copi.protocol.ClipboardMessage
import com.copi.sync.SendResult
import com.copi.sync.SyncSession
import com.copi.sync.SyncState

/**
 * Process-wide meeting point between [SyncService], the UI and, in a later PR, the Quick Settings tile
 * and the share target.
 *
 * - [status] and its listeners live on the main thread: the service updates it there and the Activity
 *   registers in `onStart` / unregisters in `onStop`.
 * - [session] is the running service's connection, readable from any thread. It is null while the
 *   service is not running. The process holds the service and the hub together, so they die together
 *   and the hub can never claim a connection that does not exist.
 */
internal object SyncHub {
    /** Why the service could not (keep) run, for the status line. */
    enum class Failure { INVALID_ADDRESS, START_NOT_ALLOWED }

    data class Status(
        val running: Boolean = false,
        val state: SyncState? = null,
        val imagesIgnored: Int = 0,
        /** Clips received but not written because the system refused them (typically too large). */
        val writeFailures: Int = 0,
        val failure: Failure? = null,
    )

    fun interface Listener {
        fun onStatus(status: Status)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<Listener>()

    @Volatile
    var session: SyncSession? = null
        internal set

    /** Main thread only. */
    var status: Status = Status()
        private set

    /** Main thread only. */
    fun update(change: (Status) -> Status) {
        check(Looper.myLooper() === main.looper) { "SyncHub.update must run on the main thread" }
        status = change(status)
        for (listener in listeners.toList()) listener.onStatus(status)
    }

    /** Main thread only. The listener is called right away with the current status. */
    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStatus(status)
    }

    /** Main thread only. */
    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Seam for the phone to PC direction (tile, share target): sends through the running session, or
     * returns [SendResult.NotConnected] when the service is not running. Blocking, like
     * [SyncSession.send]: call it off the main thread.
     */
    fun send(message: ClipboardMessage): SendResult = session?.send(message) ?: SendResult.NotConnected
}
