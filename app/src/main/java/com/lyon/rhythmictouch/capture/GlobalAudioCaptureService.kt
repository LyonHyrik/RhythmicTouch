package com.lyon.rhythmictouch.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.lyon.rhythmictouch.R
import com.lyon.rhythmictouch.RhythmicConstants
import com.lyon.rhythmictouch.config.ConfigStore

/**
 * Optional compatibility path for devices where the global Visualizer(0) is unavailable
 * (notably Android 13+). Captures the media playback mix through a user-granted MediaProjection
 * + AudioPlaybackCapture, computes the same FFT format the engine already understands, and
 * broadcasts it to SystemUI.
 *
 * This runs in the module app process (not SystemUI): the MediaProjection token cannot be passed
 * across processes, and a foreground service is required to keep the projection alive.
 */
class GlobalAudioCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "rhythmic_global_capture"
        private const val NOTIF_ID = 0x5254
        private const val SAMPLE_RATE = 44100
        private const val CAPTURE_INTERVAL_MS = 40L

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, GlobalAudioCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GlobalAudioCaptureService::class.java))
        }
    }

    private val configStore by lazy { ConfigStore(applicationContext) }

    @Volatile
    private var captureRunning = false

    private var recordThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var projection: MediaProjection? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A mediaProjection foreground service must enter the foreground before
        // getMediaProjection() is called (enforced on Android 14+).
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (captureRunning || resultCode == 0 || data == null) {
            if (!captureRunning) stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // AudioPlaybackCapture requires Android 10+.
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (manager == null) {
            stopSelf()
            return
        }

        val mp = try {
            manager.getMediaProjection(resultCode, data)
        } catch (_: Throwable) {
            null
        }
        if (mp == null) {
            stopSelf()
            return
        }
        projection = mp
        try {
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {}

        val captureConfig = try {
            AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (_: Throwable) {
            null
        }
        if (captureConfig == null) {
            stopSelf()
            return
        }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, 8192)

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (_: Throwable) {
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record?.release()
            } catch (_: Throwable) {}
            stopSelf()
            return
        }

        audioRecord = record
        captureRunning = true
        isRunning = true
        broadcastState(true)

        recordThread = Thread {
            val buffer = ByteArray(4096)
            try {
                record.startRecording()
                var lastBroadcast = 0L
                while (captureRunning) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) continue

                    // When the module is toggled off we keep draining the buffer (so it does not
                    // overflow) but skip FFT + broadcast to stay idle.
                    if (!configStore.read().enabled) continue

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBroadcast < CAPTURE_INTERVAL_MS) continue
                    lastBroadcast = now

                    val fft = PcmFft.compute(buffer, 0, read) ?: continue
                    try {
                        val intent = Intent(RhythmicConstants.ACTION_EXTERNAL_FFT_DATA).apply {
                            setPackage(RhythmicConstants.SYSTEMUI_PACKAGE)
                            putExtra(RhythmicConstants.EXTRA_FFT_DATA, fft)
                            putExtra(RhythmicConstants.EXTRA_SAMPLING_RATE, SAMPLE_RATE)
                            putExtra(RhythmicConstants.EXTRA_SOURCE_APP, "global-capture")
                        }
                        sendBroadcast(intent)
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    record.stop()
                } catch (_: Throwable) {}
                try {
                    record.release()
                } catch (_: Throwable) {}
            }
        }.apply {
            name = "rhythmic-global-capture"
            start()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.capture_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startInForeground(): Boolean {
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.capture_notification_title))
            .setContentText(getString(R.string.capture_notification_desc))
            .setSmallIcon(R.drawable.ic_qs_rhythmic_on)
            .setOngoing(true)
            .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun broadcastState(running: Boolean) {
        try {
            sendBroadcast(Intent(RhythmicConstants.ACTION_GLOBAL_CAPTURE_STATE).apply {
                setPackage(RhythmicConstants.MODULE_PACKAGE)
                putExtra(RhythmicConstants.EXTRA_CAPTURE_RUNNING, running)
            })
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        captureRunning = false
        isRunning = false
        recordThread?.interrupt()
        recordThread = null
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {}
        try {
            audioRecord?.release()
        } catch (_: Throwable) {}
        audioRecord = null
        try {
            projection?.stop()
        } catch (_: Throwable) {}
        projection = null
        broadcastState(false)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
