package com.lyon.rhythmictouch.systemui

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import com.lyon.rhythmictouch.LiveState
import com.lyon.rhythmictouch.RhythmicConstants
import com.lyon.rhythmictouch.config.DeviceVibrationConfig
import com.lyon.rhythmictouch.config.VibrationParams

class RhythmicEngine(context: Context) {
    private val appContext = context.applicationContext
    private val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
    }
    private val analyzer = BeatAnalyzer()
    private val driver = VibratorDriver(vibrator, analyzer)
    private val configBridge = ConfigBridge(appContext)
    private val activeTracker = ActiveAppTracker(appContext)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val flatDetector = FlatDetector(appContext, configBridge)
    private val statusThread = HandlerThread("rhythmic-status").apply { start() }
    private val statusHandler = Handler(statusThread.looper)

    @Volatile
    private var capturer: AudioCapturer? = null

    // Observing is tracked separately per source: the monitor screen (app) and the quick-settings
    // tile. Either one alone is enough to keep status broadcasts flowing, and stopping one must
    // not silence the other.
    @Volatile
    private var appObserving = false

    @Volatile
    private var tileObserving = false

    private val observing: Boolean
        get() = appObserving || tileObserving

    /** When false the engine does no capture / analysis / vibration work at all. */
    @Volatile
    private var detectionActive = false

    @Volatile
    private var wasBlocked = false

    @Volatile
    private var lastDeviceQueryMs = 0L

    @Volatile
    private var cachedDeviceAddress = "speaker"

    @Volatile
    private var lastStatusMs = 0L

    @Volatile
    private var lastProbeMs = 0L

    @Volatile
    private var attachedSession = Int.MIN_VALUE

    @Volatile
    private var attachFailed = false

    @Volatile
    private var lastAttachTryMs = 0L

    @Volatile
    private var phiraActive = false

    @Volatile
    private var lastPhiraDataTimeMs = 0L

    @Volatile
    private var lastGlobalFftTimeMs = 0L

    @Volatile
    private var detectedGlobalIntervalMs = 100L

    @Volatile
    private var lastHeartbeatMs = 0L

    fun start() {
        log("engine.start()")
        stop()
        val cap = AudioCapturer.create()
        capturer = cap
        cap.setFftListener(::onFftData)
        // Capture is only attached when detection is enabled and something is playing. The engine
        // itself stays "loaded" regardless — engineActive tracks module/engine liveness, not
        // current audio availability.
        LiveState.engineActive = true
        val initial = configBridge.refresh(force = true)
        log("engineActive=true, detectionEnabled=${initial.enabled}, samplingRate=${cap.samplingRate}, captureSize=${cap.captureSize}")
        DaemonManager.start(appContext)

        flatDetector.onStateChanged = { paused ->
            driver.flatPaused = paused
            if (paused) driver.cancelPending()
            log("Flat detector: paused=$paused")
        }

        if (initial.enabled) {
            driver.calibrate(appContext) { minMs ->
                try {
                    val bundle = android.os.Bundle().apply { putLong("vibrator_min_ms", minMs) }
                    val result = appContext.contentResolver.call(
                        android.net.Uri.parse("content://${RhythmicConstants.PROVIDER_AUTHORITY}"),
                        "set_vibrator_calibration", null, bundle
                    )
                    XposedBridge.log("[RhythmicTouch] 🎯 Calibration result sent to app: minMs=$minMs, providerResult=$result")
                } catch (e: Throwable) {
                    XposedBridge.log("[RhythmicTouch] ❌ Calibration ContentProvider call failed: ${e.message}")
                }
            }
        }
        applyDetectionEnabled(initial.enabled)
        startSessionWatcher()
    }

    /**
     * Turns detection on/off. When off we release the Visualizer and stop the sensor so the
     * module is completely idle (the hooks remain installed but every hot path early-returns).
     */
    private fun applyDetectionEnabled(enabled: Boolean) {
        if (!enabled) {
            if (detectionActive) log("Detection disabled → releasing capture/sensors")
            detectionActive = false
            RhythmicRuntime.detectionEnabled = false
            wasBlocked = false
            try {
                capturer?.detach()
            } catch (_: Throwable) {}
            flatDetector.stop()
            driver.cancelPending()
            driver.stop()
            driver.resetAdaptiveContext()
            attachedSession = ActiveAppTracker.NO_SESSION
            attachFailed = false
            return
        }

        val wasInactive = !detectionActive
        detectionActive = true
        RhythmicRuntime.detectionEnabled = true
        if (wasInactive) {
            log("Detection enabled → resuming")
            attachedSession = ActiveAppTracker.NO_SESSION
            attachFailed = false
            lastAttachTryMs = 0L
            flatDetector.refreshEnabled()
        }
    }

    private fun startSessionWatcher() {
        statusHandler.post(object : Runnable {
            override fun run() {
                val e = capturer ?: return

                val now = SystemClock.elapsedRealtime()

                if (!detectionActive) {
                    // No capture work while disabled; just keep the heartbeat/observe path alive
                    // and poll slowly in case an enable broadcast was missed.
                    broadcastHeartbeat()
                    statusHandler.postDelayed(this, DISABLED_WATCH_MS)
                    return
                }

                if (phiraActive && now - lastPhiraDataTimeMs > PHIRA_TIMEOUT_MS) {
                    phiraActive = false
                    log("Phira timeout (${PHIRA_TIMEOUT_MS}ms), resuming Global Visualizer")
                }

                activeTracker.refresh()
                activeTracker.daemonUids = DaemonManager.refresh()
                val session = activeTracker.primarySessionId()
                val needRetry = attachFailed && now - lastAttachTryMs >= ATTACH_RETRY_MS

                if (session != attachedSession || needRetry) {
                    lastAttachTryMs = now
                    log("Session switch: $attachedSession -> $session")
                    attachedSession = session
                    attachFailed = false

                    when {
                        session == ActiveAppTracker.NO_SESSION -> {
                            // Nothing is playing: release the Visualizer so we don't keep a
                            // paused app's audio focus alive or hold a silent capture open.
                            e.detach()
                            log("No playing session → Visualizer detached")
                        }
                        session == ActiveAppTracker.AAUDIO_SESSION -> {
                            attachFailed = !e.attachToSession(0)
                            log("AAudio → Global Visualizer: ${if (!attachFailed) "✅" else "❌"}")
                        }
                        session == 0 -> {
                            if (e.attachToSession(0)) {
                                attachFailed = false
                                log("Global Visualizer: ✅")
                            } else {
                                // Global mix may be unavailable (e.g. disabled on some A13
                                // builds). Fall back to a concrete playing session.
                                val fb = activeTracker.fallbackSessionId()
                                if (fb > 0 && e.attachToSession(fb)) {
                                    attachFailed = false
                                    log("Global Visualizer failed → fallback session $fb ✅")
                                } else {
                                    attachFailed = true
                                    log("Global Visualizer: ❌ (fallback=$fb)")
                                }
                            }
                        }
                        session > 0 -> {
                            attachFailed = !e.attachToSession(session)
                            log("Player session $session: ${if (!attachFailed) "✅" else "❌"}")
                        }
                    }

                    if (attachFailed) {
                        log("Attachment FAILED for session=$session! Will retry in ${ATTACH_RETRY_MS}ms")
                    }
                }

                if (session != ActiveAppTracker.NO_SESSION && !phiraActive) {
                    e.getFftSnapshot()?.let { onFftData(it, e.samplingRate) }
                }
                broadcastHeartbeat()
                statusHandler.postDelayed(this, SESSION_WATCH_MS)
            }
        })
    }

    /**
     * Keeps the app-side "module loaded" indicator alive while no audio is flowing.
     * The AudioRecord fallback is disabled (it hijacks the BT output route), so while idle
     * there are no FFT frames and therefore no ACTION_LIVE_STATUS broadcasts at all. Without
     * this heartbeat the UI would report "module not running" simply because nothing is playing.
     */
    private fun broadcastHeartbeat() {
        val now = SystemClock.elapsedRealtime()
        if (!observing) return
        if (now - lastHeartbeatMs < HEARTBEAT_INTERVAL_MS) return
        lastHeartbeatMs = now
        LiveState.markEngineAlive()
        statusHandler.post {
            try {
                val intent = Intent(RhythmicConstants.ACTION_LIVE_STATUS).apply {
                    setPackage(RhythmicConstants.MODULE_PACKAGE)
                    putExtra(RhythmicConstants.EXTRA_ACTIVE, true)
                    putExtra(RhythmicConstants.EXTRA_ENGINE_ALIVE, true)
                    putExtra(RhythmicConstants.EXTRA_LEVEL, LiveState.level)
                    putExtra(RhythmicConstants.EXTRA_BASS, LiveState.bass)
                    putExtra(RhythmicConstants.EXTRA_MID, LiveState.mid)
                    putExtra(RhythmicConstants.EXTRA_TREBLE, LiveState.treble)
                    putExtra(RhythmicConstants.EXTRA_BEAT, LiveState.beat)
                    putExtra(RhythmicConstants.EXTRA_BLOCKED, LiveState.blocked)
                    putExtra(RhythmicConstants.EXTRA_ACTIVE_APP, activeTracker.primaryApp() ?: LiveState.activeApp)
                    putExtra(RhythmicConstants.EXTRA_VIBRATION_MODE, driver.currentMode)
                }
                appContext.sendBroadcast(intent)
            } catch (t: Throwable) {
                log("heartbeat broadcast failed: $t")
            }
        }
    }

    fun stop() {
        LiveState.engineActive = false
        detectionActive = false
        RhythmicRuntime.detectionEnabled = false
        capturer?.stop()
        capturer?.release()
        capturer = null
        flatDetector.stop()
        driver.cancelPending()
        driver.stop()
    }

    fun setObserving(value: Boolean, fromTile: Boolean = false) {
        if (fromTile) tileObserving = value else appObserving = value
        LiveState.observing = observing
        log("setObserving(fromTile=$fromTile) -> app=$appObserving tile=$tileObserving")
    }

    fun refreshConfig(): com.lyon.rhythmictouch.config.RhythmicConfig {
        val config = configBridge.refresh(force = true)
        RhythmicLog.mode = config.logMode
        driver.updateParams(config.vibrationParams)
        driver.updateDelayMs(config.vibrationDelay.toLong())
        applyDetectionEnabled(config.enabled)
        if (detectionActive) flatDetector.refreshEnabled()
        log("refreshConfig: enabled=${config.enabled}, delay=${config.vibrationDelay}ms flatDetection=${config.flatDetection}")
        return config
    }

    private fun getCurrentOutputDeviceAddress(): String {
        // getDevices() is a binder call; the FFT path runs every ~33ms, so cache it briefly.
        val now = SystemClock.elapsedRealtime()
        if (now - lastDeviceQueryMs < DEVICE_QUERY_INTERVAL_MS) return cachedDeviceAddress
        lastDeviceQueryMs = now
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Throwable) {
            emptyArray()
        }
        for (device in devices) {
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> {
                    val addr = device.address
                    if (addr.isNotBlank() && addr != "00:00:00:00:00:00") {
                        cachedDeviceAddress = addr
                        return addr
                    }
                }
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> {
                    cachedDeviceAddress = "headphone"
                    return "headphone"
                }
            }
        }
        cachedDeviceAddress = "speaker"
        return "speaker"
    }

    private fun getDeviceOverride(config: com.lyon.rhythmictouch.config.RhythmicConfig, deviceAddress: String): Pair<Int, Int>? {
        val match = config.deviceConfigs.find { it.deviceAddress == deviceAddress && it.enabled }
        return if (match != null) match.intensity to match.vibrationDelay else null
    }

    fun testVibration(modeKey: String) {
        log("🧪 testVibration: modeKey=$modeKey")
        driver.testVibration(modeKey)
    }

    fun dispose() {
        setObserving(false)
        stop()
        statusThread.quitSafely()
    }

    fun onExternalFftData(fft: ByteArray, samplingRate: Int) {
        if (!detectionActive || !RhythmicRuntime.detectionEnabled) return
        phiraActive = true
        lastPhiraDataTimeMs = SystemClock.elapsedRealtime()
        log("📥 onExternalFftData called: size=${fft.size}, rate=$samplingRate")
        onFftData(fft, samplingRate, isPhira = true)
        log("📤 onExternalFftData completed")
    }

    private fun onFftData(fft: ByteArray, samplingRate: Int, isPhira: Boolean = false) {
        if (!detectionActive || !RhythmicRuntime.detectionEnabled) return
        // While an external FFT source (Phira's Oboe hook or the MediaProjection capture) is
        // streaming, ignore the Visualizer listener so the two sources are not analyzed twice.
        if (!isPhira && phiraActive) return
        val now = SystemClock.elapsedRealtime()
        
        if (!isPhira) {
            val delta = now - lastGlobalFftTimeMs
            if (delta in 10L..500L) {
                val smoothed = (detectedGlobalIntervalMs * 0.7f + delta * 0.3f).toLong()
                if (kotlin.math.abs(smoothed - detectedGlobalIntervalMs) >= 2L) {
                    detectedGlobalIntervalMs = smoothed.coerceIn(33L, 300L)
                    val config = configBridge.config
                    if (config.syncAaudioWithAudioTrack) {
                        try {
                            val intent = Intent(RhythmicConstants.ACTION_SYNC_AAUDIO_INTERVAL).apply {
                                putExtra(RhythmicConstants.EXTRA_AAUDIO_INTERVAL_MS, detectedGlobalIntervalMs.toInt())
                                setPackage(RhythmicConstants.SYSTEMUI_PACKAGE)
                            }
                            appContext.sendBroadcast(intent)
                            log("📡 Synced interval to Phira: ${detectedGlobalIntervalMs}ms (was ${delta}ms)")
                        } catch (_: Throwable) {}
                    }
                }
            }
            lastGlobalFftTimeMs = now
        }
        
        val result = analyzer?.analyze(fft, samplingRate, now)
        
        if (result == null) {
            log("⚠️ analyzer returned NULL! Skipping FFT processing")
            return
        }
        
        log("✅ analyze() success: level=${"%.2f".format(result.level)}, source=${if (isPhira) "🎮Phira" else "🌐Global"}")

        if (now - lastProbeMs >= PROBE_INTERVAL_MS) {
            lastProbeMs = now
            log("fft level=${"%.2f".format(result.level)} bands=${result.bandCount} peakBand=#${result.peakBand} beat=${result.beat} top3=${result.bandSummary()}")
        }

        activeTracker.refresh()
        val config = configBridge.refresh()
        RhythmicLog.mode = config.logMode

        // Prefer the identity of the session we are actually capturing: primaryApp() reads the
        // momentary active-playback snapshot, which lags the first audible frame.
        val foregroundApp = activeTracker.packageForSession(attachedSession)
            ?: activeTracker.primaryApp()
        val matchedProfile = if (foregroundApp != null) {
            config.profiles.firstOrNull { it.scopeApps.isNotEmpty() && foregroundApp in it.scopeApps }
        } else null
        val effectiveParams = matchedProfile?.params ?: config.vibrationParams
        val allScopeApps = config.profiles.filter { it.scopeApps.isNotEmpty() }.flatMap { it.scopeApps }.toSet()
        val effectiveScopeApps = allScopeApps.ifEmpty { config.excludedApps }

        driver.updateParams(effectiveParams)
        val deviceAddr = getCurrentOutputDeviceAddress()
        val deviceOverride = getDeviceOverride(config, deviceAddr)
        val effectiveIntensity = deviceOverride?.first ?: config.intensity
        val effectiveDelay = deviceOverride?.second ?: config.vibrationDelay
        driver.updateDelayMs(effectiveDelay.toLong())
        val blocked = !config.enabled ||
            activeTracker.isBlocked(config.whitelistMode, effectiveScopeApps, attachedSession) ||
            config.quietPeriods.any { it.isActiveNow() }

        val triggeredToday = config.quietPeriods.filter { !it.repeatDaily && it.isActiveNow() && it.lastTriggeredDate != todayString() }
        if (triggeredToday.isNotEmpty()) {
            val updated = config.copy(quietPeriods = config.quietPeriods.map { q ->
                if (triggeredToday.any { it.id == q.id }) q.markTriggered() else q
            })
            configBridge.writeCache(updated)
        }

        log("🔍 DEBUG: enabled=${config.enabled}, whitelistMode=${config.whitelistMode}, scopeApps=$effectiveScopeApps, blocked=$blocked, level=${"%.2f".format(result.level)}, foreground=$foregroundApp, matchedProfile=${matchedProfile?.name ?: "默认"}")

        // If we just became blocked, drop any vibration that was scheduled with a delay so the
        // user does not feel a stray pulse after (for example) switching to a blacklisted app.
        if (blocked && !wasBlocked) driver.cancelPending()
        wasBlocked = blocked

        LiveState.level = result.level
        LiveState.bass = result.bass()
        LiveState.mid = result.mid()
        LiveState.treble = result.treble()
        LiveState.beat = result.beat
        LiveState.peakBandIndex = result.peakBand
        LiveState.bands = result.bands.mapIndexed { idx, value ->
            val (start, end) = analyzer!!.getBandFrequencyRange(idx)
            SpectrumBand(index = idx, value = value, freqStart = start, freqEnd = end)
        }
        LiveState.markUpdated()

        if (blocked) {
            log("❌ Vibration blocked (enabled=${config.enabled}, app=$foregroundApp)")
        } else {
            driver.onAnalysis(result, effectiveIntensity.toFloat() / 100f, now)
        }

        if (observing) {
            if (now - lastStatusMs >= STATUS_INTERVAL_MS) {
                lastStatusMs = now
                val app = activeTracker.primaryApp()
                statusHandler.post {
                    try {
                        val intent = Intent(RhythmicConstants.ACTION_LIVE_STATUS).apply {
                            setPackage(RhythmicConstants.MODULE_PACKAGE)
                            putExtra(RhythmicConstants.EXTRA_ACTIVE, true)
                            putExtra(RhythmicConstants.EXTRA_LEVEL, result.level)
                            putExtra(RhythmicConstants.EXTRA_BASS, result.bass())
                            putExtra(RhythmicConstants.EXTRA_MID, result.mid())
                            putExtra(RhythmicConstants.EXTRA_TREBLE, result.treble())
                            putExtra(RhythmicConstants.EXTRA_BEAT, result.beat)
                            putExtra(RhythmicConstants.EXTRA_ACTIVE_APP, app)
                            putExtra(RhythmicConstants.EXTRA_BLOCKED, blocked)
                            putExtra(RhythmicConstants.EXTRA_BANDS, result.bands)
                            putExtra(RhythmicConstants.EXTRA_PEAK_BAND_INDEX, result.peakBand)
                            putExtra(RhythmicConstants.EXTRA_VIBRATION_MODE, driver.currentMode)
                        }
                        appContext.sendBroadcast(intent)
                    } catch (t: Throwable) {
                        log("sendBroadcast failed: $t")
                    }
                }
            }
        }
    }

    private fun log(msg: String) {
        RhythmicLog.x(TAG, msg)
    }

    private fun todayString(): String {
        val now = java.util.Calendar.getInstance()
        return "%04d-%02d-%02d".format(now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH) + 1, now.get(java.util.Calendar.DAY_OF_MONTH))
    }

    private companion object {
        const val STATUS_INTERVAL_MS = 100L
        const val HEARTBEAT_INTERVAL_MS = 1000L
        const val PROBE_INTERVAL_MS = 5000L
        const val SESSION_WATCH_MS = 100L
        const val DISABLED_WATCH_MS = 1500L
        const val ATTACH_RETRY_MS = 2000L
        const val PHIRA_TIMEOUT_MS = 2000L
        const val DEVICE_QUERY_INTERVAL_MS = 2000L
        const val TAG = "RhythmicTouch"
    }
}