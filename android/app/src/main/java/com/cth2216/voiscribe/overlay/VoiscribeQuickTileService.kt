package com.cth2216.voiscribe.overlay

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile allowing instant manual show/hide of the floating dictation icon
 * even in apps whose custom inputs don't report `isEditable`.
 */
class VoiscribeQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        OverlayCoordinator.toggleManualOverlay(applicationContext)
        refreshTileState()
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val visible = OverlayCoordinator.overlayVisible.value
        tile.state = if (visible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (visible) "voiscribe 켜짐" else "voiscribe 아이콘"
        tile.updateTile()
    }
}
