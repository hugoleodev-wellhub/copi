package com.copi.sync

import com.copi.sync.NetworkEvent.DEFAULT_AVAILABLE
import com.copi.sync.NetworkEvent.DEFAULT_LOST
import com.copi.sync.NetworkEvent.VPN_AVAILABLE
import com.copi.sync.NetworkEvent.VPN_LOST
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkEventGateTest {
    private var now = 0L

    private fun gate(defaultPresent: Boolean = false, vpnPresent: Boolean = false) =
        NetworkEventGate(defaultPresent, vpnPresent, clock = { now })

    /** One step of a scenario: the clock moves to [atMs], [event] arrives, and the gate must answer [nudge]. */
    private data class Step(val atMs: Long, val event: NetworkEvent, val nudge: Boolean)

    private fun run(gate: NetworkEventGate, vararg steps: Step) {
        steps.forEachIndexed { i, step ->
            now = step.atMs
            assertEquals(step.nudge, gate.shouldNudge(step.event), "step $i: $step")
        }
    }

    // --- initial replay ---------------------------------------------------------------------------------

    @Test
    fun `offline at registration, the first default available is a real event`() =
        run(gate(defaultPresent = false), Step(0, DEFAULT_AVAILABLE, true))

    @Test
    fun `online at registration, the first default available is the replay and is skipped, the second nudges`() =
        run(
            gate(defaultPresent = true),
            Step(0, DEFAULT_AVAILABLE, false),
            Step(50, DEFAULT_AVAILABLE, true), // e.g. Wi-Fi replaced by cellular
        )

    @Test
    fun `a replay that is skipped does not start a debounce window`() =
        run(
            gate(defaultPresent = true),
            Step(0, DEFAULT_AVAILABLE, false),
            Step(1, DEFAULT_AVAILABLE, true), // immediately after: still a real nudge
        )

    @Test
    fun `VPN present at registration, its replay is skipped`() =
        run(gate(vpnPresent = true), Step(0, VPN_AVAILABLE, false), Step(5_000, VPN_AVAILABLE, true))

    @Test
    fun `VPN appearing later nudges at once`() =
        run(gate(vpnPresent = false), Step(30_000, VPN_AVAILABLE, true))

    @Test
    fun `the two replays are independent`() =
        run(
            gate(defaultPresent = true, vpnPresent = false),
            Step(0, VPN_AVAILABLE, true), // no VPN at registration: real
            Step(0, DEFAULT_AVAILABLE, false), // default present at registration: replay
        )

    @Test
    fun `a lost event ends the wait for a replay`() =
        run(
            gate(defaultPresent = true, vpnPresent = true),
            Step(0, DEFAULT_LOST, true),
            Step(2_000, DEFAULT_AVAILABLE, true), // the network came back: real, not a replay
            Step(2_000, VPN_LOST, true),
            Step(4_000, VPN_AVAILABLE, true),
        )

    // --- lost events ------------------------------------------------------------------------------------

    @Test
    fun `lost events nudge`() =
        run(gate(), Step(0, DEFAULT_LOST, true), Step(5_000, VPN_LOST, true))

    // --- debounce ---------------------------------------------------------------------------------------

    @Test
    fun `duplicates of one kind within 1 s are suppressed, then allowed again`() =
        run(
            gate(),
            Step(0, DEFAULT_LOST, true),
            Step(1, DEFAULT_LOST, false),
            Step(999, DEFAULT_LOST, false),
            Step(1_000, DEFAULT_LOST, true),
            Step(1_999, DEFAULT_LOST, false),
            Step(2_000, DEFAULT_LOST, true),
        )

    @Test
    fun `the window is counted from the last nudge, not from the last suppressed event`() =
        run(
            gate(),
            Step(0, VPN_AVAILABLE, true),
            Step(900, VPN_AVAILABLE, false),
            Step(1_000, VPN_AVAILABLE, true),
        )

    @Test
    fun `the debounce is per kind, not across kinds`() =
        run(
            gate(),
            Step(0, DEFAULT_AVAILABLE, true),
            Step(1, DEFAULT_LOST, true),
            Step(2, VPN_AVAILABLE, true),
            Step(3, VPN_LOST, true),
            Step(4, DEFAULT_AVAILABLE, false),
            Step(5, DEFAULT_LOST, false),
            Step(6, VPN_AVAILABLE, false),
            Step(7, VPN_LOST, false),
        )

    @Test
    fun `a burst of 50 events yields a bounded number of nudges`() {
        val gate = gate()
        val kinds = NetworkEvent.entries
        var nudges = 0
        repeat(50) { i ->
            now = i * 10L // 500 ms in total
            if (gate.shouldNudge(kinds[i % kinds.size])) nudges++
        }
        assertEquals(kinds.size, nudges, "one per kind in a 500 ms burst")

        var longer = 0
        repeat(5_000) { i -> // 10 s of events every 2 ms
            now = 10_000 + i * 2L
            if (gate.shouldNudge(kinds[i % kinds.size])) longer++
        }
        assertTrue(longer <= kinds.size * 10, "$longer nudges in 10 s")
    }

    @Test
    fun `a custom debounce is honoured`() {
        val gate = NetworkEventGate(false, false, clock = { now }, debounceMs = 100)
        now = 0
        assertTrue(gate.shouldNudge(DEFAULT_LOST))
        now = 99
        assertFalse(gate.shouldNudge(DEFAULT_LOST))
        now = 100
        assertTrue(gate.shouldNudge(DEFAULT_LOST))
    }
}
