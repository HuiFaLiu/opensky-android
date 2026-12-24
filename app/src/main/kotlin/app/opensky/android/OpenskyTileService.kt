package app.opensky.android

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Control Center / Quick Settings Tile ("Sora") so HyperOS 4 users can summon or dismiss
 * Sora with a single swipe-and-tap from any app.
 */
class OpenskyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        var optimisticRunning = OverlayService.isRunning
        if (OverlayService.isRunning) {
            runCatching { stopService(Intent(this, OverlayService::class.java)) }
            optimisticRunning = false
        } else if (Settings.canDrawOverlays(this)) {
            val svc = Intent(this, OverlayService::class.java)
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            }.isSuccess
            optimisticRunning = started
        } else {
            val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = PendingIntent.getActivity(
                        this,
                        0,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            }
        }
        syncTileState(optimisticRunning)
    }

    private fun syncTileState(running: Boolean = OverlayService.isRunning) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.qs_tile_label)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "待命中" else "点击唤起"
        }
        tile.updateTile()
    }
}
