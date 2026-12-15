package com.freefall.android.device

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: tap to start or stop Live. */
class LiveTile : TileService() {
    private val update: () -> Unit = { refresh() }

    override fun onStartListening() {
        State.listen(update)
        refresh()
    }

    override fun onStopListening() {
        State.unlisten(update)
    }

    private fun refresh() {
        qsTile?.apply {
            state = if (LiveSession.current != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (LiveSession.current != null) "Listening" else "Off"
            updateTile()
        }
    }

    override fun onClick() {
        if (LiveSession.current != null) {
            LiveSession.current?.end(null)
            return
        }
        val i = Intent(this, StartLiveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}
