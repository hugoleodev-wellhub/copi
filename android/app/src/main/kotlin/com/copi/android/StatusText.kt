package com.copi.android

import android.content.Context
import com.copi.sync.SyncState
import kotlin.math.ceil

/** Turns sync state into the user-facing lines shown on the main screen and in the notification. */
internal object StatusText {
    /** Platform exception messages can run long (addresses, ports); keep the status readable. */
    private fun shorten(reason: String): String =
        if (reason.length <= MAX_REASON) reason else reason.take(MAX_REASON - 1).trimEnd() + "…"

    private const val MAX_REASON = 80

    /** One line for the connection state; [state] null means a session that has not reported yet. */
    fun state(context: Context, state: SyncState?): String = when (state) {
        null, SyncState.Connecting -> context.getString(R.string.status_connecting)
        is SyncState.Connected -> context.getString(R.string.status_connected, state.address)
        is SyncState.Disconnected ->
            if (state.willRetryInMs <= 0) {
                context.getString(R.string.status_reconnecting_now, shorten(state.reason))
            } else {
                val seconds = ceil(state.willRetryInMs / 1000.0).toInt()
                context.getString(R.string.status_reconnecting, seconds, shorten(state.reason))
            }
        SyncState.Stopped -> context.getString(R.string.status_stopped)
    }

    /** The main screen's status line: the state, or why nothing runs, plus the images and failed-write counters. */
    fun screen(context: Context, status: SyncHub.Status): String {
        val first = when {
            status.running -> state(context, status.state)
            status.failure == SyncHub.Failure.INVALID_ADDRESS -> context.getString(R.string.status_failure_address)
            status.failure == SyncHub.Failure.START_NOT_ALLOWED -> context.getString(R.string.status_failure_start)
            else -> context.getString(R.string.status_not_running)
        }
        val lines = mutableListOf(first)
        if (status.imagesIgnored > 0) {
            lines += context.resources.getQuantityString(R.plurals.status_images_ignored, status.imagesIgnored, status.imagesIgnored)
        }
        if (status.writeFailures > 0) {
            lines += context.resources.getQuantityString(R.plurals.status_write_failures, status.writeFailures, status.writeFailures)
        }
        return lines.joinToString("\n")
    }
}
