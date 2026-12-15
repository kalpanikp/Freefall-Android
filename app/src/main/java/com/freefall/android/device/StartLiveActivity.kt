package com.freefall.android.device

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import com.freefall.android.ui.MainActivity

/**
 * Invisible trampoline: Android lets a foreground service use the microphone
 * only when it starts while the app is in front, so the bubble, tile and
 * accessibility button come through here.
 */
class StartLiveActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ready = FreefallAccessibility.instance != null && Prefs(this).hasKey &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ready) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else if (LiveSession.current == null) {
            startForegroundService(Intent(this, LiveService::class.java))
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
