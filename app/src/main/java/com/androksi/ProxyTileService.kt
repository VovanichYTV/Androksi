package com.androksi

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick-settings tile: one tap starts the proxy, another stops it.
 */
class ProxyTileService : TileService() {

    override fun onClick() {
        super.onClick()
        if (ProxyManager.isRunning()) {
            startService(
                Intent(this, ProxyService::class.java).setAction(ProxyService.ACTION_STOP)
            )
        } else if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(
                Intent(this, ProxyService::class.java).setAction(ProxyService.ACTION_START)
            )
        } else {
            startService(
                Intent(this, ProxyService::class.java).setAction(ProxyService.ACTION_START)
            )
        }
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    private fun refreshTile() {
        val running = ProxyManager.isRunning()
        qsTile?.let { t ->
            t.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (running) "работает" else "остановлен"
            t.updateTile()
        }
    }
}