package com.copi.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.copi.sync.SyncState

/**
 * The "Send clipboard" Quick Settings tile.
 *
 * A tile cannot read the clipboard (Android 10+ allows that only to the focused app), so a click opens the
 * transparent [SendClipboardActivity], which reads and sends it. The activity is started with
 * `startActivityAndCollapse`: the `PendingIntent` overload on Android 14+ (the `Intent` one is deprecated
 * there and throws for apps targeting 14+), the `Intent` overload on Android 10-13. On a locked device the
 * click first asks the user to unlock.
 *
 * The tile is ACTIVE while the sync session is connected and INACTIVE otherwise (subtitle "Connected" / "Not
 * connected"). It follows [SyncHub] while it is listening, that is while the panel is visible. It never
 * starts the service: a foreground service cannot be started from the background on Android 12+. When not
 * connected the click still opens the activity, which says so.
 *
 * The service is exported because the platform binds to it; the `BIND_QUICK_SETTINGS_TILE` permission, held
 * only by the system, is what keeps other apps from calling it.
 */
class SendTileService : TileService() {
    private val statusListener = SyncHub.Listener { refresh(it) }

    override fun onStartListening() {
        super.onStartListening()
        SyncHub.addListener(statusListener) // also delivers the current status right away
    }

    override fun onStopListening() {
        SyncHub.removeListener(statusListener)
        super.onStopListening()
    }

    override fun onDestroy() {
        SyncHub.removeListener(statusListener)
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openSender() } else openSender()
    }

    private fun openSender() {
        val intent = Intent(this, SendClipboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startActivityAndCollapse(pending)
        } else {
            // Reached only below API 34, where the PendingIntent overload does not exist and the Intent one works;
            // lint flags every call because it does not follow the version check above.
            @SuppressLint("StartActivityAndCollapseDeprecated")
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh(status: SyncHub.Status) {
        val tile = qsTile ?: return
        val connected = status.running && status.state is SyncState.Connected
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.subtitle = getString(if (connected) R.string.tile_connected else R.string.tile_not_connected)
        tile.updateTile()
    }
}
