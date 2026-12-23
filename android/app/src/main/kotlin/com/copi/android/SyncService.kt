package com.copi.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.copi.protocol.ClipboardMessage
import com.copi.sync.ClientId
import com.copi.sync.ClipWrite
import com.copi.sync.Endpoint
import com.copi.sync.LatestWins
import com.copi.sync.NetworkEvent
import com.copi.sync.NetworkEventGate
import com.copi.sync.SyncConfig
import com.copi.sync.SyncListener
import com.copi.sync.SyncSession
import com.copi.sync.SyncState
import com.copi.sync.isImage
import com.copi.sync.toClipWrite

/**
 * Keeps one [SyncSession] alive and writes what the server sends to the phone's clipboard.
 *
 * **Foreground service type: `specialUse`.** Sync holds one TCP connection open for as long as the user
 * wants it, which can be days. `dataSync` is the nearest named type, but Android 15 caps it at about 6
 * hours per 24 and calls `onTimeout`, after which the service must stop; that would silently end sync
 * every day. No other type fits (`remoteMessaging` is for messaging apps, `connectedDevice` for
 * Bluetooth/NFC/USB peripherals). `specialUse` has no timeout and needs no runtime prerequisite; its
 * cost is a justification reviewed by Google Play, which does not matter for a sideloaded app. On API
 * 34+ the type is passed to `startForeground`; on 29-33 the manifest declaration is used.
 *
 * **Restart policy: [START_NOT_STICKY].** Starting a foreground service from the background is forbidden
 * on Android 12+ and fails with `ForegroundServiceStartNotAllowedException`; the platform docs do not
 * list the system's own sticky restart as an exemption, and a crash loop of failed restarts is worse than
 * a stopped service. If the system kills the service the user opens the app and taps Start again.
 *
 * **Threads.** [SyncListener] callbacks arrive on the session's worker thread; everything that touches
 * the clipboard, the notification or [SyncHub] is posted to the main thread first. Clipboard content is
 * never logged, only its kind and length, at debug level.
 *
 * **Backpressure.** Clipboard writes go through a [LatestWins]: at most one write runnable is ever queued
 * on the main thread and it carries only the newest clip, so a burst (or a hostile peer, the server port has
 * no authentication) cannot queue up many runnables that each pin a frame of up to 10 MB. Clips that were
 * overtaken before the main thread got to them are dropped, which is what a one-item clipboard does anyway.
 *
 * **Security.** The service is not exported and reads the server address only from [Settings]; start
 * intents carry no data.
 */
class SyncService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var session: SyncSession? = null
    private val networkCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var closed = false
    private var stateText = ""
    private var imagesIgnored = 0
    private var writeFailures = 0
    private val clipWrites = LatestWins<ClipWrite>(execute = { main.post(it) }, consume = ::writeClipboard)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // A startForegroundService() call must be answered with startForeground() within seconds, so
        // do that first, whatever happens next.
        stateText = StatusText.state(this, null)
        if (!enterForeground()) {
            fail(SyncHub.Failure.START_NOT_ALLOWED)
            return START_NOT_STICKY
        }
        if (closed) {
            shutdown() // a start that raced with a stop: nothing to run
            return START_NOT_STICKY
        }
        if (session != null) return START_NOT_STICKY // already running; a second Start changes nothing

        val endpoint = Settings.endpoint(this)
        if (endpoint == null) {
            fail(SyncHub.Failure.INVALID_ADDRESS)
            return START_NOT_STICKY
        }
        startSession(endpoint)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    // --- lifecycle -----------------------------------------------------------------------------------

    private fun startSession(endpoint: Endpoint) {
        val clientId = ClientId.generate()
        val sync = SyncSession(
            SyncConfig(host = endpoint.host, port = endpoint.port, clientId = clientId),
            Listener(),
            logger = { Log.d(TAG, it) },
        )
        session = sync
        SyncHub.attach(sync, clientId)
        SyncHub.update { SyncHub.Status(running = true, state = SyncState.Connecting) }
        registerNetworkCallbacks()
        sync.start()
    }

    /** Stops everything and removes the notification. Safe to call more than once. */
    private fun shutdown() {
        cleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(failure: SyncHub.Failure) {
        cleanup()
        SyncHub.update { SyncHub.Status(failure = failure) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Releases the session and the network callback; idempotent, also called from [onDestroy]. */
    private fun cleanup() {
        if (closed) return
        closed = true
        val connectivity = getSystemService(ConnectivityManager::class.java)
        networkCallbacks.forEach {
            try {
                connectivity.unregisterNetworkCallback(it)
            } catch (_: IllegalArgumentException) {
                // not registered (registration failed); nothing to undo
            }
        }
        networkCallbacks.clear()
        main.removeCallbacksAndMessages(null) // drop queued clipboard writes and state updates
        clipWrites.clear() // release a clip that was waiting for the main thread
        val sync = session
        session = null
        SyncHub.detach()
        if (sync != null) {
            // stop() joins the worker for up to two seconds (a DNS lookup cannot be interrupted); keep that off the main thread.
            Thread({ sync.stop() }, "copi-stop").start()
        }
        SyncHub.update { it.copy(running = false, state = null, imagesIgnored = 0, writeFailures = 0) }
    }

    // --- foreground + notification -------------------------------------------------------------------

    private fun enterForeground(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.notification_channel_description)
                setSound(null, null)
                setShowBadge(false)
            },
        )
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            true
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (a background start on Android 12+) and
            // SecurityException/ForegroundServiceTypeNotAllowedException both land here.
            Log.w(TAG, "startForeground refused: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, SyncService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(stateText)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_action_stop), stop).build())
            .build()
    }

    private fun showState(state: SyncState) {
        stateText = StatusText.state(this, state)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        SyncHub.update { it.copy(running = true, state = state) }
    }

    // --- network changes -----------------------------------------------------------------------------

    /**
     * Two callbacks feed one [NetworkEventGate], which decides what nudges the session (see its docs for
     * the replay and debounce rules). The default-network callback sees Wi-Fi/cellular switches and, since
     * the default network can be a VPN, often a VPN coming up too; the VPN callback is there because it is
     * not guaranteed to (a VPN that does not become the default network is invisible to the first one), and
     * the connection target is usually a Tailscale address. Both run on the main thread.
     *
     * Whether the platform replays an already-present network as an `onAvailable` right after registering is
     * not stated in the API reference; it is observed behaviour, handled by telling the gate what existed at
     * registration so it can skip that replay and no more.
     */
    private fun registerNetworkCallbacks() {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val gate = NetworkEventGate(
            defaultNetworkPresent = hasDefaultNetwork(connectivity),
            vpnPresent = hasVpnNetwork(connectivity),
            clock = SystemClock::elapsedRealtime,
        )
        register("default", { connectivity.registerDefaultNetworkCallback(it, main) }, gate,
            NetworkEvent.DEFAULT_AVAILABLE, NetworkEvent.DEFAULT_LOST)
        // A request for the VPN transport only matches a VPN network if NOT_VPN, which every new
        // NetworkRequest.Builder requires by default, is dropped.
        val vpnRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        register("vpn", { connectivity.registerNetworkCallback(vpnRequest, it, main) }, gate,
            NetworkEvent.VPN_AVAILABLE, NetworkEvent.VPN_LOST)
    }

    private fun register(
        name: String,
        registration: (ConnectivityManager.NetworkCallback) -> Unit,
        gate: NetworkEventGate,
        available: NetworkEvent,
        lost: NetworkEvent,
    ) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkEvent(name, gate, available)

            override fun onLost(network: Network) = onNetworkEvent(name, gate, lost)
        }
        try {
            registration(callback)
            networkCallbacks += callback
        } catch (e: RuntimeException) {
            Log.w(TAG, "$name network callback not registered: ${e.javaClass.simpleName}") // sync still works, just slower to notice changes
        }
    }

    private fun onNetworkEvent(name: String, gate: NetworkEventGate, event: NetworkEvent) {
        val nudge = gate.shouldNudge(event)
        Log.d(TAG, "network event $event ($name): ${if (nudge) "reconnecting now" else "ignored"}")
        if (nudge) session?.nudge()
    }

    private fun hasDefaultNetwork(connectivity: ConnectivityManager): Boolean = try {
        connectivity.activeNetwork != null
    } catch (_: RuntimeException) {
        true // unknown: assume the replay will come, the cost of being wrong is one ignored event
    }

    // getAllNetworks() is deprecated (API 31) for apps that need per-network detail; here it is only asked whether
    // any VPN exists right now, once, and works on every API level this app supports.
    @Suppress("DEPRECATION")
    private fun hasVpnNetwork(connectivity: ConnectivityManager): Boolean = try {
        connectivity.allNetworks.any {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: RuntimeException) {
        true
    }

    // --- what the session reports ---------------------------------------------------------------------

    private inner class Listener : SyncListener {
        // Worker thread: decide here, touch Android state on the main thread.
        override fun onMessage(message: ClipboardMessage) {
            val write = message.toClipWrite()
            val image = message.isImage
            if (write == null && !image) {
                Log.d(TAG, "ignored a message with nothing to write")
                return
            }
            if (image) main.post { onImageIgnored() }
            if (write != null) clipWrites.offer(write) // coalesced: only the newest pending clip is kept
        }

        override fun onState(state: SyncState) {
            main.post { if (!closed) showState(state) }
        }
    }

    private fun onImageIgnored() {
        if (closed) return
        imagesIgnored++
        SyncHub.update { it.copy(imagesIgnored = imagesIgnored) }
        Log.d(TAG, "ignored an image (not supported yet)")
    }

    /** Main thread, from [clipWrites]. */
    private fun writeClipboard(write: ClipWrite) {
        if (closed) return
        val (clip, kind, length) = when (write) {
            is ClipWrite.PlainText -> Triple(ClipData.newPlainText(CLIP_LABEL, write.text), "text", write.text.length)
            is ClipWrite.Html -> Triple(ClipData.newHtmlText(CLIP_LABEL, write.text, write.html), "html", write.html.length)
        }
        try {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            Log.d(TAG, "clipboard written: $kind, $length chars")
        } catch (e: RuntimeException) {
            // e.g. TransactionTooLargeException for a very large clip. Class only: never the content.
            Log.w(TAG, "clipboard write failed: $kind, ${e.javaClass.simpleName}")
            writeFailures++
            SyncHub.update { it.copy(writeFailures = writeFailures) }
        }
    }

    companion object {
        private const val TAG = "copi"
        private const val CHANNEL_ID = "copi_sync"
        private const val NOTIFICATION_ID = 1
        private const val CLIP_LABEL = "copi"
        private const val ACTION_STOP = "com.copi.android.action.STOP"

        /** Starts sync from the saved address. Call while the app is visible; may throw [IllegalStateException]. */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, SyncService::class.java))
        }

        /** Asks a running service to stop; harmless when none runs. */
        fun stop(context: Context) {
            context.startService(Intent(context, SyncService::class.java).setAction(ACTION_STOP))
        }
    }
}
