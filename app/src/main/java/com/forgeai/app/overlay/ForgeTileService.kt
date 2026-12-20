package com.forgeai.app.overlay

import android.service.quicksettings.TileService

/**
 * Quick Settings tile ("FORGE") so you can wake the floating "Yes sir?" HUD
 * from anywhere by pulling down the notification shade.
 */
class ForgeTileService : TileService() {
    override fun onClick() {
        super.onClick()
        ForgeOverlayService.wakeHud(applicationContext)
    }
}
