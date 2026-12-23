package com.pinsnap.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.pinsnap.app.PinSnapApp

class PinSnapTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (PinSnapApp.from(this@PinSnapTileService).isAccessibilityReady()) {
                Tile.STATE_ACTIVE
            } else {
                Tile.STATE_INACTIVE
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        ScreenshotAccessibilityService.instance?.dismissNotificationShade()
        PinSnapApp.from(this).triggerScreenshot(extraDelayMs = 420L)
    }
}
