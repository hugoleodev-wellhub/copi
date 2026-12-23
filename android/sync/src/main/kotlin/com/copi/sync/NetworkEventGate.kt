package com.copi.sync

/** What the platform's network callbacks report, as far as reconnecting is concerned. */
public enum class NetworkEvent {
    /** The default network became available (a first one, or a better one replaced the old one). */
    DEFAULT_AVAILABLE,

    /** The default network was lost and no other network took its place. */
    DEFAULT_LOST,

    /** A VPN network (Tailscale, say) came up. */
    VPN_AVAILABLE,

    /** A VPN network went down. */
    VPN_LOST,
}

/**
 * Decides which network events should [SyncSession.nudge] the session. Pure logic, no Android classes: the app
 * adapts `ConnectivityManager.NetworkCallback` events to [NetworkEvent] and calls [shouldNudge].
 *
 * **Initial replay.** Registering a network callback makes the platform report a network that already
 * exists as if it had just appeared (an `onAvailable` right after registering), and that report is not a
 * change: reconnecting because of it would drop a healthy connection. So the first [NetworkEvent.DEFAULT_AVAILABLE]
 * is ignored if a default network was present at registration ([defaultNetworkPresent]), and likewise the first
 * [NetworkEvent.VPN_AVAILABLE] if a VPN was ([vpnPresent]). When there was none (the user started sync
 * while offline, or before Tailscale was up), the first available event is a real one: the session is
 * probably sitting in a long backoff, and it is nudged at once. A "lost" event proves the network was seen,
 * so it also ends the wait for a replay.
 *
 * **Debounce.** A nudge is allowed at most once per [debounceMs] for each kind of event, counted from the last
 * nudge of that kind (events suppressed by it do not extend it). Kinds are independent: a "lost" right after
 * an "available" still nudges. The initial replay that is ignored does not count towards the debounce. A
 * burst of events therefore costs a bounded number of reconnects: at most one per kind per window.
 *
 * Thread-safe.
 *
 * @param defaultNetworkPresent a default network existed when the default-network callback was registered
 * @param vpnPresent a VPN network existed when the VPN callback was registered
 * @param clock monotonic milliseconds
 * @param debounceMs minimum time between two nudges of the same kind
 */
public class NetworkEventGate(
    defaultNetworkPresent: Boolean,
    vpnPresent: Boolean,
    private val clock: () -> Long,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    private val replayPending = mutableMapOf(
        NetworkEvent.DEFAULT_AVAILABLE to defaultNetworkPresent,
        NetworkEvent.VPN_AVAILABLE to vpnPresent,
    )
    private val lastNudge = mutableMapOf<NetworkEvent, Long>()

    /** True if the session should be nudged because of [event]. */
    @Synchronized
    public fun shouldNudge(event: NetworkEvent): Boolean {
        when (event) {
            NetworkEvent.DEFAULT_AVAILABLE, NetworkEvent.VPN_AVAILABLE ->
                if (replayPending.put(event, false) == true) return false
            NetworkEvent.DEFAULT_LOST -> replayPending[NetworkEvent.DEFAULT_AVAILABLE] = false
            NetworkEvent.VPN_LOST -> replayPending[NetworkEvent.VPN_AVAILABLE] = false
        }
        val now = clock()
        val last = lastNudge[event]
        if (last != null && now - last < debounceMs) return false
        lastNudge[event] = now
        return true
    }

    public companion object {
        public const val DEFAULT_DEBOUNCE_MS: Long = 1_000
    }
}
