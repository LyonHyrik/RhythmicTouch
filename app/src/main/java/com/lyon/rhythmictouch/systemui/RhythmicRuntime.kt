package com.lyon.rhythmictouch.systemui

/**
 * Cross-cutting runtime switches shared by the SystemUI engine and the native/Java hooks.
 *
 * The Xposed hooks stay installed for the lifetime of SystemUI, but when the user turns
 * "音律触感" off we must stop doing any per-audio-buffer work (FFT, interval measurement,
 * broadcast). A single volatile flag checked at the top of every hot path is much cheaper
 * than uninstalling/reinstalling hooks and avoids leaving a Visualizer/sensor running.
 */
object RhythmicRuntime {
    @Volatile
    var detectionEnabled: Boolean = true
}
