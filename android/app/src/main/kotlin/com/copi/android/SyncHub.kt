package com.copi.android

import android.os.Handler
import android.os.Looper
import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage
import com.copi.sync.SendResult
import com.copi.sync.SyncSession
import com.copi.sync.SyncState

/**
 * Process-wide meeting point between [SyncService], the UI, the Quick Settings tile and the share target.
 *
 * - [status] and its listeners live on the main thread: the service updates it there and the Activity
 *   registers in `onStart` / unregisters in `onStop`.
 * - The running service's connection is held with the client id it was created with, as one unit that
 *   any thread can read; it is empty while the service is not running. The process holds the service and
 *   the hub together, so they die together and the hub can never claim a connection that does not exist.
 *   Messages sent from here carry that same client id, which is what makes the server's broadcast echo
 *   of them recognisable (and dropped) by [SyncSession].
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

    private class Active(val session: SyncSession, val clientId: String)

    @Volatile
    private var active: Active? = null

    /** The service calls this when it starts a session, with the client id that session was configured with. */
    fun attach(session: SyncSession, clientId: String) {
        active = Active(session, clientId)
    }

    /** The service calls this when it stops its session. */
    fun detach() {
        active = null
    }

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
     * Sends [text] to the PC through the running session as a text message stamped with the current time
     * and the session's own client id, or returns [SendResult.NotConnected] when the service is not running.
     * Blocking, like [SyncSession.send]: call it off the main thread. The text is never logged or stored.
     */
    fun sendText(text: String): SendResult {
        val current = active ?: return SendResult.NotConnected
        val message = ClipboardMessage(
            content = ClipboardContent.Text(text),
            timestamp = System.currentTimeMillis() / 1000,
            clientId = current.clientId,
        )
        return current.session.send(message)
    }
}
