package com.nacly.handset.bubble

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nacly.handset.R

/**
 * Quick Settings tile. Tap to start a take, tap again to stop it and transcribe.
 *
 * Works with no accessibility grant at all: with the service off the text goes to
 * the clipboard, because Android has no other cross-app typing path.
 */
class DictationTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, DictationService::class.java).setAction(DictationService.ACTION_TOGGLE)
        runCatching { startForegroundService(intent) }.onFailure {
            // Android 15 may refuse a microphone foreground start from a tile.
            // A visible activity is allowed, so the gate does the start.
            startGate()
        }
        updateTile()
    }

    private fun startGate() {
        val intent = Intent(this, GateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val state = DictationBus.state
        tile.state = if (state == BubbleState.Idle) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_dictation)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                BubbleState.Idle -> "Tap to dictate"
                BubbleState.Recording -> "Listening"
                BubbleState.Busy -> "Transcribing"
            }
        }
        tile.updateTile()
    }

    companion object {
        /** Ask the system to call onStartListening again so the icon matches the state. */
        fun refresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, DictationTileService::class.java))
            }
        }
    }
}
