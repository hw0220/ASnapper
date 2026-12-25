package com.asnapper.app.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.asnapper.app.ASnapperApp

class ASnapperTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (ASnapperApp.from(this@ASnapperTileService).isLSPosedReady()) {
                Tile.STATE_ACTIVE
            } else {
                Tile.STATE_INACTIVE
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val app = ASnapperApp.from(this)
        app.dismissNotificationShade()
        app.triggerScreenshot(extraDelayMs = 420L)
    }
}
