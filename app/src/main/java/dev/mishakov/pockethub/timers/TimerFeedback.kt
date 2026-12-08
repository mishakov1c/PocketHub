package dev.mishakov.pockethub.timers

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Short transition sounds and vibration; no notification-channel sound is used. */
object TimerFeedback {
    fun transition(context: Context) {
        tone(ToneGenerator.TONE_PROP_BEEP, 180)
        vibrate(context, longArrayOf(0, 120), -1)
    }

    fun completed(context: Context) {
        tone(ToneGenerator.TONE_PROP_ACK, 400)
        vibrate(context, longArrayOf(0, 200, 120, 320), -1)
    }

    private fun tone(tone: Int, durationMs: Int) {
        var generator: ToneGenerator? = null
        try {
            generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
            generator.startTone(tone, durationMs)
        } catch (_: Exception) {
            generator?.release()
            return
        }
        // Release after the tone finishes without keeping a background timer.
        Thread {
            try {
                Thread.sleep(durationMs.toLong() + 100L)
            } catch (_: InterruptedException) {
            }
            generator.release()
        }.start()
    }

    private fun vibrate(context: Context, pattern: LongArray, repeat: Int) {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, repeat))
        } catch (_: Exception) {
            // Vibration is best-effort; a missing permission must not break a timer.
        }
    }
}
