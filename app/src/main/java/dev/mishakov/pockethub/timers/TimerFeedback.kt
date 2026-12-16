package dev.mishakov.pockethub.timers

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerSignalSettings

/**
 * Central playback point for timer feedback. Sound and vibration are evaluated
 * independently at call time, so muting one never suppresses the other and a
 * preference change applies to an already running session.
 */
object TimerFeedback {
    private const val TAG = "PocketHubTimer"

    fun play(context: Context, cue: TimerCue, settings: TimerSignalSettings,
        voice: dev.mishakov.pockethub.model.timers.TimerSignals.Voice? = null) {
        if (!settings.hasFeedback) return
        Log.i(
            TAG,
            "FEEDBACK cue=${cue.name} sound=${settings.soundEnabled} vibration=${settings.vibrationEnabled}"
        )
        if (settings.soundEnabled) {
            try {
                TimerAudio.play(context.applicationContext, cue, voice)
            } catch (error: Exception) {
                // Audio must never break the timer state machine.
                Log.w(TAG, "AUDIO_ERROR cue=${cue.name}", error)
            }
        }
        if (settings.vibrationEnabled) vibrate(context, cue)
    }

    private fun vibrate(context: Context, cue: TimerCue) {
        val effect = when (cue) {
            TimerCue.WARN -> VibrationEffect.createOneShot(45L, 140)
            TimerCue.WORK_START -> VibrationEffect.createWaveform(longArrayOf(0, 70, 60, 70), -1)
            TimerCue.REST_START -> VibrationEffect.createOneShot(130L, 110)
            TimerCue.CYCLE_REST_START -> VibrationEffect.createWaveform(longArrayOf(0, 100, 70, 100), -1)
            TimerCue.COMPLETE -> VibrationEffect.createWaveform(longArrayOf(0, 140, 90, 140, 90, 220), -1)
        }
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(effect)
        } catch (error: Exception) {
            Log.w(TAG, "VIBRATION_ERROR cue=${cue.name}", error)
        }
    }
}
