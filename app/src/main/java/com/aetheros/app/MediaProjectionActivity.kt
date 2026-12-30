package com.aetheros.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * On-demand only: asks the user for screen-capture consent (required every
 * session on Android 14+, the token is one-time) and hands the result to
 * [MediaProjectionService] for a single-frame QC capture. No persistent or
 * silent capture exists anywhere in AETHER-OS.
 */
class MediaProjectionActivity : ComponentActivity() {

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, MediaProjectionService::class.java).apply {
                putExtra(MediaProjectionService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MediaProjectionService.EXTRA_DATA, data)
            }
            AuditLog.record(this, "Screen capture consent granted")
            startForegroundService(serviceIntent)
        } else {
            AuditLog.record(this, "Screen capture consent declined")
            MediaProjectionService.reportResult("Consent declined")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(MediaProjectionManager::class.java)
        consentLauncher.launch(manager.createScreenCaptureIntent())
    }
}
