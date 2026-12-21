package app.opensky.android

import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Control Center / Quick Settings Tile ("浮光助手") so HyperOS 4 users can summon or dismiss
 * Opensky 浮光 with a single swipe-and-tap from any app.
 */
class OpenskyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (OverlayService.isRunning) {
            stopService(Intent(this, OverlayService::class.java))
        } else if (Settings.canDrawOverlays(this)) {
            val svc = Intent(this, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        } else {
            val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivityAndCollapse(intent)
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        tile.label = getString(R.string.qs_tile_label)
        tile.state = if (OverlayService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (OverlayService.isRunning) "待命中" else "点击唤起"
        }
        tile.updateTile()
    }
}
