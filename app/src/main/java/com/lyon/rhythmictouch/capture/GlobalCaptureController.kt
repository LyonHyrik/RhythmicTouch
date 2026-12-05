package com.lyon.rhythmictouch.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build

/**
 * Thin wrapper around the MediaProjection consent flow and [GlobalAudioCaptureService].
 *
 * The projection token is bound to this process, so everything here runs in the module app
 * process. SystemUI only ever receives the computed FFT frames over the existing broadcast.
 */
object GlobalCaptureController {

    /** AudioPlaybackCapture requires Android 10 (API 29). */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** Whether the capture foreground service is currently running in this process. */
    fun isRunning(): Boolean = GlobalAudioCaptureService.isRunning

    /** Build the system consent dialog intent, or null when unsupported. */
    fun createRequestIntent(context: Context): Intent? {
        if (!isSupported()) return null
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return null
        return try {
            manager.createScreenCaptureIntent()
        } catch (_: Throwable) {
            null
        }
    }

    /** Start capture from a successful consent result. */
    fun start(context: Context, resultCode: Int, data: Intent?): Boolean {
        if (!isSupported() || data == null || resultCode != Activity.RESULT_OK) return false
        return try {
            GlobalAudioCaptureService.start(context.applicationContext, resultCode, data)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun stop(context: Context) {
        try {
            GlobalAudioCaptureService.stop(context.applicationContext)
        } catch (_: Throwable) {
        }
    }
}
