package dev.mishakov.pockethub.timers

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.model.timers.TimerCue

/**
 * Short timer cues are played from bundled PCM files through SoundPool on the
 * alarm usage. This replaced a ToneGenerator: a raw beep on the notification
 * stream was device-dependent and often inaudible, while an explicit
 * USAGE_ALARM stream is governed by the alarm volume and survives a muted
 * notification channel. No notification-channel sound is involved, so reminders
 * and their A/B delivery path are untouched.
 */
object TimerAudio {
    private const val TAG = "PocketHubTimer"
    private const val MAX_STREAMS = 4

    private var pool: SoundPool? = null
    private val samples = mutableMapOf<TimerCue, Int>()
    private val loaded = mutableSetOf<Int>()

    fun preload(context: Context) {
        ensurePool(context)
    }

    fun play(context: Context, cue: TimerCue) {
        synchronized(this) {
            val soundPool = ensurePool(context)
            val sample = samples[cue] ?: return
            if (sample !in loaded) return
            val stream = soundPool.play(sample, 1f, 1f, 1, 0, 1f)
            if (stream == 0) Log.w(TAG, "AUDIO_PLAY_FAILED cue=${cue.name}")
            else Log.i(TAG, "AUDIO_PLAY cue=${cue.name}")
        }
    }

    private fun ensurePool(context: Context): SoundPool = synchronized(this) {
        pool?.let { return it }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val created = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attributes)
            .build()
        created.setOnLoadCompleteListener { _, sampleId, status ->
            if (status != 0) {
                Log.w(TAG, "AUDIO_LOAD_FAILED sample=$sampleId status=$status")
                return@setOnLoadCompleteListener
            }
            synchronized(this) { loaded += sampleId }
        }
        samples[TimerCue.WARN] = created.load(context, R.raw.timer_warn, 1)
        samples[TimerCue.WORK_START] = created.load(context, R.raw.timer_work_start, 1)
        samples[TimerCue.REST_START] = created.load(context, R.raw.timer_rest_start, 1)
        samples[TimerCue.CYCLE_REST_START] = created.load(context, R.raw.timer_cycle_start, 1)
        samples[TimerCue.COMPLETE] = created.load(context, R.raw.timer_complete, 1)
        pool = created
        created
    }
}
