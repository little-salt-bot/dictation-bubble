package com.nacly.handset.bubble

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * A visible activity that starts the dictation service and finishes at once.
 *
 * Only used when a background start of the microphone foreground service is
 * refused: an app with a visible activity is allowed to start it, and this one
 * shows nothing.
 */
class GateActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = Intent(this, DictationService::class.java).setAction(DictationService.ACTION_TOGGLE)
        runCatching { startForegroundService(intent) }
            .onFailure { Log.e(TAG, "start failed: ${it.message}") }
        finish()
    }

    companion object {
        private const val TAG = "GateActivity"
    }
}
