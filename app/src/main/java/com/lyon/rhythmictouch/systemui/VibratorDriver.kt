package com.lyon.rhythmictouch.systemui

import android.util.Log
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import com.lyon.rhythmictouch.RhythmicConstants
import com.lyon.rhythmictouch.config.VibrationParams
import java.util.LinkedList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VibratorDriver(private val vibrator: Vibrator?, private val analyzer: BeatAnalyzer) {

    companion object {
        private const val TAG = "RhythmicVib"
        private const val HISTORY_SIZE = 200
        private const val BASELINE_UPDATE_INTERVAL = 30
        // One Visualizer frame is ~33ms; keep the gate at or below that so we never drop a whole
        // frame just because of the global interval. The real per-mode pacing lives elsewhere.
        private const val MIN_VIBRATE_INTERVAL_MS = 33L
        private const val MIN_PROBE_MS = 15L
        private const val MAX_PROBE_MS = 200L
    }

    @Volatile
    private var lastVibrateMs = 0L
    private var prevTotalEnergy = 0f
    private var prevLowEnergy = 0f
    private var prevMidEnergy = 0f
    var currentMode: String = "安静"
        private set

    @Volatile
    private var params: VibrationParams = VibrationParams.defaults()

    @Volatile
    private var delayMs: Long = 0L

    @Volatile
    var effectiveMinIntervalMs = MIN_VIBRATE_INTERVAL_MS
        private set

    @Volatile
    var flatPaused = false

    private val vibrateHandler = Handler(Looper.getMainLooper())
    private val pendingRunnables = java.util.Collections.synchronizedSet(mutableSetOf<Runnable>())
    private val lastModeMs = java.util.Collections.synchronizedMap(HashMap<String, Long>())

    fun updateParams(newParams: VibrationParams) {
        if (newParams == params) return
        params = newParams
        RhythmicLog.d(TAG, "🎛️ [PARAMS] updated: heavyLong=${params.ampOf(VibrationParams.KEY_HEAVY_LONG)}%/${params.durOf(VibrationParams.KEY_HEAVY_LONG)}ms softTick=${params.ampOf(VibrationParams.KEY_SOFT_TICK)}%/${params.durOf(VibrationParams.KEY_SOFT_TICK)}ms")
    }

    fun updateDelayMs(newDelayMs: Long) {
        val coerced = newDelayMs.coerceIn(0L, 1000L)
        if (coerced == delayMs) return
        delayMs = coerced
        RhythmicLog.d(TAG, "⏱️ [DELAY] updated: ${delayMs}ms")
    }

    fun calibrate(ctx: android.content.Context? = null, onResult: ((Long) -> Unit)? = null) {
        if (vibrator == null || !vibrator.hasVibrator()) {
            RhythmicLog.x(TAG, "🎯 calibrate() SKIPPED: vibrator=${vibrator != null}")
            return
        }
        // Reuse the previously measured minimum interval instead of firing ~100 probe pulses on
        // every SystemUI restart. The value only depends on the hardware, not on session state.
        if (ctx != null) {
            try {
                val prefs = ctx.getSharedPreferences("vibrator_cal", android.content.Context.MODE_PRIVATE)
                val cached = prefs.getLong("effectiveMinIntervalMs", 0L)
                val cachedVersion = prefs.getInt("cal_version", 0)
                if (cached in MIN_PROBE_MS..MAX_PROBE_MS &&
                    cachedVersion == RhythmicConstants.VIBRATOR_CAL_VERSION
                ) {
                    effectiveMinIntervalMs = cached
                    onResult?.invoke(cached)
                    RhythmicLog.x(TAG, "🎯 calibrate() using cached value: ${cached}ms (v$cachedVersion)")
                    return
                }
                RhythmicLog.x(TAG, "🎯 stale calibration cache (${cached}ms, v$cachedVersion) → re-measuring")
            } catch (_: Throwable) {}
        }
        RhythmicLog.x(TAG, "🎯 calibrate() ENTERED")
        val calThread = HandlerThread("vibrator-calibrate").apply { start() }
        val calHandler = Handler(calThread.looper)
        calHandler.post {
            try {
                // Ascending: the FIRST interval that keeps timing is the smallest usable gap, so
                // stop there. The old code kept the last passing one (=80ms on fast hardware),
                // which throttled dense short pulses far more than the device actually needed.
                val testIntervals = longArrayOf(33, 40, 50, 60, 70, 80)
                var result = testIntervals.last()
                var probesDone = 0

                for (interval in testIntervals) {
                    val count = 10
                    val executionTimes = mutableListOf<Long>()
                    val latch = CountDownLatch(count)

                    for (i in 0 until count) {
                        vibrateHandler.postDelayed({
                            try {
                                vibrator.vibrate(VibrationEffect.createOneShot(5, 80))
                            } catch (_: Exception) {}
                            synchronized(executionTimes) { executionTimes.add(SystemClock.elapsedRealtime()) }
                            latch.countDown()
                        }, i * interval)
                    }

                    latch.await(3, TimeUnit.SECONDS)
                    probesDone++
                    val size = synchronized(executionTimes) { executionTimes.size }

                    if (size < 3) continue

                    val actualIntervals = synchronized(executionTimes) {
                        executionTimes.zipWithNext().map { (a, b) -> b - a }
                    }
                    val avgActual = actualIntervals.average().toLong()
                    val maxActual = actualIntervals.maxOrNull() ?: 0L

                    if (avgActual <= interval * 1.3 && maxActual <= interval * 2.0) {
                        result = interval
                        break
                    }

                    Thread.sleep(100)
                }

                effectiveMinIntervalMs = result
                onResult?.invoke(result)
                if (ctx != null) {
                    ctx.getSharedPreferences("vibrator_cal", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putLong("effectiveMinIntervalMs", result)
                        .putInt("cal_version", RhythmicConstants.VIBRATOR_CAL_VERSION)
                        .putInt("probesDone", probesDone)
                        .putLong("timestamp", System.currentTimeMillis())
                        .apply()
                }
            } catch (e: Throwable) {
                if (ctx != null) {
                    ctx.getSharedPreferences("vibrator_cal", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putString("error", e.message)
                        .putLong("timestamp", System.currentTimeMillis())
                        .apply()
                }
            } finally {
                calThread.quitSafely()
            }
        }
    }

    fun testVibration(modeKey: String) {
        if (vibrator == null || !vibrator.hasVibrator()) return
        if (!params.modes.containsKey(modeKey)) return
        val dur = modeDur(modeKey)
        val amp = modeAmp(modeKey)
        RhythmicLog.d(TAG, "🧪 [TEST] mode=$modeKey dur=${dur}ms amp=${"%.0f".format(amp * 100)}% delay=${delayMs}ms")

        scheduleVibration(VibrationEffect.createOneShot(dur, (amp * 255).toInt()))
    }

    private fun modeAmp(key: String): Float = (params.ampOf(key) / 100f).coerceIn(0f, 1f)

    private fun modeDur(key: String): Long = params.durOf(key).toLong().coerceIn(10L, 500L)

    private fun modeEnabled(key: String): Boolean = params.ampOf(key) > 0

    private fun bandEnergy(bands: FloatArray, key: String): Float {
        val active = params.activeBandsOf(key)
        if (active != null) {
            if (active.isEmpty()) return 0f
            val total = active.filter { it in bands.indices }.sumOf { bands[it].toDouble() }.toFloat()
            return total / active.size
        }
        val start = params.bandStartOf(key).coerceIn(0, bands.size - 1)
        val end = params.bandEndOf(key).coerceIn(0, bands.size - 1)
        if (start > end) return 0f
        val slice = bands.sliceArray(start..end)
        return if (slice.isEmpty()) 0f else slice.average().toFloat()
    }

    private val historyBuffer = LinkedList<FloatArray>()
    private var dynamicBaseline = floatArrayOf(0f, 0f, 0f)
    private var adaptiveThresholds = floatArrayOf(0.16f, 0.38f, 0.22f, 0.14f)
    private var sampleCount = 0

    private var recentDominantBand = -1
    private var dominanceSmoothed = 0f
    private var dominantLowRatio = 0f
    private var dominantMidRatio = 0f

    private var lowWeight = 2.5f
    private var midWeight = 1.5f
    private var highWeight = 0.6f

    fun stop() {
        currentMode = "安静"
        historyBuffer.clear()
        sampleCount = 0
        dominanceSmoothed = 0f
        lastModeMs.clear()
        lastVibrateMs = 0L
        synchronized(pendingRunnables) {
            pendingRunnables.forEach { vibrateHandler.removeCallbacks(it) }
            pendingRunnables.clear()
        }
    }

    /**
     * Cancel vibration that is scheduled (delay) or currently playing. Called when the module is
     * turned off / a quiet period starts / the current app becomes blocked, so no stray pulse is
     * felt after the fact.
     */
    fun cancelPending() {
        synchronized(pendingRunnables) {
            pendingRunnables.forEach { vibrateHandler.removeCallbacks(it) }
            pendingRunnables.clear()
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastVibrateMs < 400L) {
            try {
                vibrator?.cancel()
            } catch (_: Throwable) {}
        }
        lastModeMs.clear()
    }

    fun resetAdaptiveContext() {
        RhythmicLog.d(TAG, "🔄 [ADAPTIVE-RESET] Clearing all learned context for fresh start!")
        historyBuffer.clear()
        sampleCount = 0
        dynamicBaseline = floatArrayOf(0f, 0f, 0f)
        adaptiveThresholds = floatArrayOf(0.16f, 0.38f, 0.22f, 0.14f)
        dominanceSmoothed = 0f
        dominantLowRatio = 0f
        dominantMidRatio = 0f
        lowWeight = 2.5f
        midWeight = 1.5f
        highWeight = 0.6f
        prevTotalEnergy = 0f
        prevLowEnergy = 0f
        prevMidEnergy = 0f
        RhythmicLog.d(TAG, "✅ [ADAPTIVE-RESET] Context fully reset! Ready to relearn Phira's audio characteristics.")
    }

    private var currentIntensity = 1.0f

    fun onAnalysis(analysis: AnalysisResult, intensity: Float, nowMs: Long) {
        RhythmicLog.vibrationFrame = false
        RhythmicLog.d(TAG, "🔧 DRIVER ENTERED: vibrator=${if (vibrator != null) "✅" else "❌ NULL"}, hasVibrator=${if (vibrator?.hasVibrator() == true) "✅" else "❌"}, intensity=$intensity")

        if (vibrator == null || !vibrator.hasVibrator()) {
            RhythmicLog.d(TAG, "❌ EARLY RETURN: No vibrator available!")
            return
        }
        if (intensity <= 0.05f) {
            RhythmicLog.d(TAG, "❌ EARLY RETURN: intensity too low ($intensity <= 0.05)")
            return
        }
        if (flatPaused) {
            RhythmicLog.d(TAG, "❌ EARLY RETURN: flat detected, vibration paused")
            return
        }

        currentIntensity = intensity.coerceIn(0.05f, 1.0f)

        val bands = analysis.bands
        if (bands.isEmpty()) {
            RhythmicLog.d(TAG, "❌ EARLY RETURN: bands empty!")
            return
        }

        RhythmicLog.d(TAG, "✅ DRIVER PASSED all checks! Processing ${bands.size} bands...")

        val lowEnergy = bands.sliceArray(0..minOf(7, bands.size - 1)).average().toFloat()
        val midEnergy = bands.sliceArray(minOf(8, bands.size - 1)..minOf(18, bands.size - 1)).average().toFloat()
        val highEnergy = bands.sliceArray(minOf(19, bands.size - 1)..minOf(bands.size - 1, 31)).average().toFloat()

        updateHistory(lowEnergy, midEnergy, highEnergy, bands)

        val currentDominant = findDominantBand(bands)
        smoothDominance(currentDominant, lowEnergy, midEnergy, highEnergy)

        val lowAttack = (lowEnergy - prevLowEnergy).coerceAtLeast(0f)
        val midAttack = (midEnergy - prevMidEnergy).coerceAtLeast(0f)
        val totalEnergy = (lowEnergy * lowWeight + midEnergy * midWeight + highEnergy * highWeight) / (lowWeight + midWeight + highWeight)

        val dominantLow = lowEnergy > midEnergy && lowEnergy > highEnergy
        // A rising *attack*, not a slowly building level. The old "total energy grew 15%" clause
        // fired during fades/held notes, which felt like hitting blindly on sustained sound.
        val isRising = lowAttack > 0.05f || midAttack > 0.06f

        val effectiveThresholds = calculateEffectiveThresholds(totalEnergy)

        RhythmicLog.d(TAG, "🎵 [ADAPTIVE] L=${"%.2f".format(lowEnergy)}(↑${"%.2f".format(lowAttack)}) M=${"%.2f".format(midEnergy)} H=${"%.2f".format(highEnergy)} total=${"%.2f".format(totalEnergy)} beat=${analysis.beat} rising=$isRising dom=#$currentDominant(${"%.2f".format(dominanceSmoothed)})")

        when {
            modeEnabled(VibrationParams.KEY_HEAVY_LONG) && analysis.beat && lowEnergy > effectiveThresholds[0] && (dominantLow || lowAttack > 0.04f) && dominanceSmoothed < 0.4f && bandEnergy(bands, VibrationParams.KEY_HEAVY_LONG) > 0.03f -> {
                currentMode = "💥 重长振"
                RhythmicLog.vibrationFrame = true
                val dur = modeDur(VibrationParams.KEY_HEAVY_LONG)
                val finalAmp = (modeAmp(VibrationParams.KEY_HEAVY_LONG) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "💥 HEAVY-LONG-PULSE (beat+low) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ✓BEAT")
                vibrateOnce(dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_HEAVY_SHORT) && analysis.beat && midEnergy > effectiveThresholds[1] * 0.88f && totalEnergy > effectiveThresholds[2] * 1.05f && bandEnergy(bands, VibrationParams.KEY_HEAVY_SHORT) > 0.03f -> {
                currentMode = "💢 重短振"
                RhythmicLog.vibrationFrame = true
                val dur = modeDur(VibrationParams.KEY_HEAVY_SHORT)
                val finalAmp = (modeAmp(VibrationParams.KEY_HEAVY_SHORT) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "💢 HEAVY-SHORT-HIT (beat+mid) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ✓BEAT")
                vibrateOnceSmart(VibrationParams.KEY_HEAVY_SHORT, dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_MID_TAP) && analysis.beat && midEnergy > effectiveThresholds[1] * 0.85f && totalEnergy > effectiveThresholds[2] * 0.9f && bandEnergy(bands, VibrationParams.KEY_MID_TAP) > 0.03f -> {
                val dur = modeDur(VibrationParams.KEY_MID_TAP)
                currentMode = "🎵 中敲击"
                RhythmicLog.vibrationFrame = true
                val finalAmp = (modeAmp(VibrationParams.KEY_MID_TAP) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "🎵 MID-TAP (beat+mid) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ✓BEAT")
                vibrateOnceSmart(VibrationParams.KEY_MID_TAP, dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_MEDIUM_HIT) && analysis.beat && totalEnergy > effectiveThresholds[3] * 1.3f && bandEnergy(bands, VibrationParams.KEY_MEDIUM_HIT) > 0.03f -> {
                currentMode = "⚡ 中等击打"
                RhythmicLog.vibrationFrame = true
                val dur = modeDur(VibrationParams.KEY_MEDIUM_HIT)
                val finalAmp = (modeAmp(VibrationParams.KEY_MEDIUM_HIT) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "⚡ MEDIUM-HIT (beat only) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ✓BEAT")
                vibrateOnceSmart(VibrationParams.KEY_MEDIUM_HIT, dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_RISING_TAP) && analysis.beat && totalEnergy > effectiveThresholds[2] * 0.9f && isRising && bandEnergy(bands, VibrationParams.KEY_RISING_TAP) > 0.03f -> {
                currentMode = "🎶 上升轻击"
                RhythmicLog.vibrationFrame = true
                val dur = modeDur(VibrationParams.KEY_RISING_TAP)
                val finalAmp = (modeAmp(VibrationParams.KEY_RISING_TAP) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "🎶 RISING-TAP (beat+attack) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ✓BEAT")
                vibrateOnceSmart(VibrationParams.KEY_RISING_TAP, dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_LONG_PULSE) && !analysis.beat && lowEnergy > effectiveThresholds[0] * 1.3f && lowAttack > 0.05f && bandEnergy(bands, VibrationParams.KEY_LONG_PULSE) > 0.03f -> {
                val dur = modeDur(VibrationParams.KEY_LONG_PULSE)
                currentMode = "🔊 长脉动"
                RhythmicLog.vibrationFrame = true
                val finalAmp = (modeAmp(VibrationParams.KEY_LONG_PULSE) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "🔊 LONG-PULSE (sustain bass) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ○SUSTAIN")
                vibrateOnce(dur, finalAmp, nowMs)
            }

            modeEnabled(VibrationParams.KEY_EMOTION_PULSE) && !analysis.beat && totalEnergy > effectiveThresholds[2] * 1.15f && (lowAttack > 0.03f || midAttack > 0.04f) && bandEnergy(bands, VibrationParams.KEY_EMOTION_PULSE) > 0.03f -> {
                val dur = modeDur(VibrationParams.KEY_EMOTION_PULSE)
                currentMode = "🔄 情感脉动"
                RhythmicLog.vibrationFrame = true
                val finalAmp = (modeAmp(VibrationParams.KEY_EMOTION_PULSE) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "🔄 EMOTION-PULSE (sustain strong) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ○SUSTAIN")
                vibrateOnce(dur, finalAmp, nowMs)
            }

            // The light detail tick must be a *proportionally* meaningful attack, not any tiny FFT
            // wobble. In uniform/sustained passages the frame-to-frame rise is only a few percent of
            // the current energy, and the old absolute-only gate (0.025/0.03 with a 60ms gap) fired
            // several ticks in a row with no real beat accent. Requiring the rise to also exceed ~20%
            // of the current band energy, plus a wider pacing gap, keeps genuine accents while
            // silencing the "several quick ticks in a flat section" case.
            modeEnabled(VibrationParams.KEY_SOFT_TICK) && !analysis.beat && totalEnergy > effectiveThresholds[3] * 1.5f &&
                ((lowAttack > 0.04f && lowAttack > lowEnergy * 0.20f) || (midAttack > 0.05f && midAttack > midEnergy * 0.20f)) &&
                nowMs - lastVibrateMs > 100L && bandEnergy(bands, VibrationParams.KEY_SOFT_TICK) > 0.03f -> {
                currentMode = "✨ 柔和细节"
                RhythmicLog.vibrationFrame = true
                val dur = modeDur(VibrationParams.KEY_SOFT_TICK)
                val finalAmp = (modeAmp(VibrationParams.KEY_SOFT_TICK) * currentIntensity).coerceIn(0.05f, 1.0f)
                RhythmicLog.d(TAG, "✨ SOFT-TICK (sustain light) dur=${dur}ms amp=${"%.2f".format(finalAmp)} [intensity=${"%.0f".format(currentIntensity*100)}%] ○SUSTAIN [gap=${nowMs-lastVibrateMs}ms]")
                vibrateOnceSmart(VibrationParams.KEY_SOFT_TICK, dur, finalAmp, nowMs)
            }

            else -> {
                currentMode = "安静"
                RhythmicLog.d(TAG, "... quiet")
            }
        }

        prevTotalEnergy = totalEnergy
        prevLowEnergy = lowEnergy
        prevMidEnergy = midEnergy
    }

    private fun updateHistory(lowEnergy: Float, midEnergy: Float, highEnergy: Float, bands: FloatArray) {
        historyBuffer.addLast(floatArrayOf(lowEnergy, midEnergy, highEnergy))
        if (historyBuffer.size > HISTORY_SIZE) historyBuffer.removeFirst()

        sampleCount++

        if (sampleCount % BASELINE_UPDATE_INTERVAL == 0 && historyBuffer.size >= 30) {
            dynamicBaseline[0] = historyBuffer.map { it[0] }.average().toFloat()
            dynamicBaseline[1] = historyBuffer.map { it[1] }.average().toFloat()
            dynamicBaseline[2] = historyBuffer.map { it[2] }.average().toFloat()

            val totalBaseline = dynamicBaseline[0] + dynamicBaseline[1] + dynamicBaseline[2]
            if (totalBaseline > 0.01f) {
                dominantLowRatio = dynamicBaseline[0] / totalBaseline
                dominantMidRatio = dynamicBaseline[1] / totalBaseline

                lowWeight = (1.5f + dominantLowRatio * 2.5f).coerceIn(1.5f, 4.0f)
                midWeight = (1.0f + dominantMidRatio * 1.8f).coerceIn(1.0f, 2.8f)
                highWeight = (0.4f + (1f - dominantLowRatio - dominantMidRatio) * 0.6f).coerceIn(0.3f, 1.0f)

                val baseAvg = dynamicBaseline.sum() / 3f

                var threshL = dynamicBaseline[0] * 1.3f
                var threshM = dynamicBaseline[1] * 1.1f
                var threshT = baseAvg * 1.0f
                var threshS = baseAvg * 0.65f

                if (dominantLowRatio < 0.25f) {
                    threshL *= 0.75f
                    threshM *= 0.9f
                }

                if (dynamicBaseline[2] > dynamicBaseline[0] * 2.5f) {
                    threshL *= 0.7f
                    threshM *= 0.85f
                    threshT *= 1.05f
                }

                adaptiveThresholds[0] = threshL.coerceIn(0.12f, 0.24f)
                adaptiveThresholds[1] = threshM.coerceIn(0.30f, 0.45f)
                adaptiveThresholds[2] = threshT.coerceIn(0.16f, 0.30f)
                adaptiveThresholds[3] = threshS.coerceIn(0.08f, 0.18f)
            }

            RhythmicLog.d(TAG, "📊 [BASELINE] L=${"%.3f".format(dynamicBaseline[0])} M=${"%.3f".format(dynamicBaseline[1])} H=${"%.3f".format(dynamicBaseline[2])} | weights: L=${"%.2f".format(lowWeight)} M=${"%.2f".format(midWeight)} H=${"%.2f".format(highWeight)} | thresholds: [${"%.2f".format(adaptiveThresholds[0])}, ${"%.2f".format(adaptiveThresholds[1])}, ${"%.2f".format(adaptiveThresholds[2])}, ${"%.2f".format(adaptiveThresholds[3])}]")
        }
    }

    private fun findDominantBand(bands: FloatArray): Int {
        return if (bands.isNotEmpty()) {
            bands.indices.maxByOrNull { bands[it] } ?: -1
        } else -1
    }

    private fun smoothDominance(dominantBand: Int, lowE: Float, midE: Float, highE: Float) {
        recentDominantBand = dominantBand

        when {
            dominantBand in 0..7 -> {
                val target = (lowE / maxOf(lowE + midE + highE, 0.001f)).coerceIn(0f, 1f)
                dominanceSmoothed = dominanceSmoothed * 0.85f + target * 0.15f
            }
            dominantBand in 8..18 -> {
                val target = (midE / maxOf(lowE + midE + highE, 0.001f)).coerceIn(0f, 1f)
                dominanceSmoothed = dominanceSmoothed * 0.85f + target * 0.15f
            }
            dominantBand in 19..31 -> {
                val target = (highE / maxOf(lowE + midE + highE, 0.001f)).coerceIn(0f, 1f)
                dominanceSmoothed = dominanceSmoothed * 0.85f + target * (-0.3f)
            }
            else -> {
                dominanceSmoothed *= 0.9f
            }
        }

        dominanceSmoothed = dominanceSmoothed.coerceIn(-0.3f, 1.0f)
    }

    private fun calculateEffectiveThresholds(currentTotalEnergy: Float): FloatArray {
        val energyFactor = when {
            currentTotalEnergy > 0.40f -> 1.15f
            currentTotalEnergy > 0.30f -> 1.05f
            currentTotalEnergy > 0.20f -> 0.95f
            else -> 0.85f
        }

        return floatArrayOf(
            adaptiveThresholds[0] * energyFactor,
            adaptiveThresholds[1] * energyFactor,
            adaptiveThresholds[2] * energyFactor,
            adaptiveThresholds[3] * energyFactor
        )
    }

    /**
     * Only the lightest detail tick keeps an extra gap. Beat-driven short pulses are paced by
     * [effectiveMinIntervalMs] alone — stacking another 90-120ms per-mode cooldown on top dropped
     * roughly half of the short vibrations in dense passages. The detail tick is intentionally paced
     * out more, because in near-uniform passages it should not rattle off several times in a row.
     */
    private fun modeCooldownMs(modeKey: String): Long = when (modeKey) {
        VibrationParams.KEY_SOFT_TICK -> 120L
        else -> 0L
    }

    private fun vibrateOnceSmart(modeKey: String, durationMs: Long, amplitude: Float, nowMs: Long) {
        val cooldown = modeCooldownMs(modeKey)
        if (cooldown > 0L) {
            // Do NOT use Long.MIN_VALUE as "never": nowMs - Long.MIN_VALUE overflows to a negative
            // value, which made every first call look like it was still cooling down. Because the
            // timestamp was only recorded on success, the mode then never fired at all.
            val last = lastModeMs[modeKey]
            if (last != null && nowMs - last < cooldown) return
        }
        if (vibrateOnce(durationMs, amplitude, nowMs)) {
            lastModeMs[modeKey] = nowMs
        }
    }

    private fun vibrateOnce(durationMs: Long, amplitude: Float, nowMs: Long): Boolean {
        if (nowMs - lastVibrateMs < effectiveMinIntervalMs) return false

        return try {
            scheduleVibration(
                VibrationEffect.createOneShot(
                    durationMs,
                    (amplitude * 255).toInt()
                )
            )
            lastVibrateMs = nowMs
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun scheduleVibration(effect: VibrationEffect) {
        val runnable = object : Runnable {
            override fun run() {
                pendingRunnables.remove(this)
                try {
                    vibrator?.vibrate(effect)
                } catch (_: Exception) {}
            }
        }
        pendingRunnables.add(runnable)
        if (delayMs > 0) {
            vibrateHandler.postDelayed(runnable, delayMs)
        } else {
            vibrateHandler.post(runnable)
        }
    }
}
