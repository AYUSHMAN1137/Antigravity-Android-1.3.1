package dev.agentic.workspace.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.agentic.workspace.MainActivity

/**
 * Android Quick Settings tile for starting/stopping the Antigravity keep-alive
 * service or jumping straight into the workspace.
 */
class BackendQuickSettingsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (BackendKeepAliveService.isServiceRunning) {
            BackendKeepAliveService.stop(this)
            refreshTile(forceActive = false)
        } else {
            BackendKeepAliveService.start(this)
            refreshTile(forceActive = true)
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    10,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launchIntent)
            }
        }
    }

    private fun refreshTile(forceActive: Boolean? = null) {
        val tile = qsTile ?: return
        val active = forceActive ?: BackendKeepAliveService.isServiceRunning
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Running" else "Stopped"
        }
        tile.updateTile()
    }
}
