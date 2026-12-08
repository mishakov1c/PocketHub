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
    private const val MAX_STREAMS = 2

    private var pool: SoundPool? = null
    private val samples = mutableMapOf<TimerCue, Int>()
    private val loaded = mutableSetOf<Int>()
    private var pending: TimerCue? = null

    fun preload(context: Context) {
        ensurePool(context)
    }

    fun play(context: Context, cue: TimerCue) {
        val soundPool = ensurePool(context) ?: return
        val sample = samples[cue] ?: return
        synchronized(this) {
            if (sample !in loaded) {
                // A cold service start can request a cue while SoundPool is still
                // decoding. Remember it and play as soon as the sample is ready.
                pending = cue
                return
            }
            soundPool.play(sample, 1f, 1f, 1, 0, 1f)
        }
        Log.i(TAG, "AUDIO_PLAY cue=${cue.name}")
    }

    fun release() {
        synchronized(this) {
            pool?.release()
            pool = null
            samples.clear()
            loaded.clear()
            pending = null
        }
    }

    private fun ensurePool(context: Context): SoundPool? = synchronized(this) {
        pool?.let { return it }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val created = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attributes)
            .build()
        created.setOnLoadCompleteListener { soundPool, sampleId, status ->
            if (status != 0) {
                Log.w(TAG, "AUDIO_LOAD_FAILED sample=$sampleId status=$status")
                return@setOnLoadCompleteListener
            }
            synchronized(this) {
                loaded += sampleId
                val wanted = pending ?: return@synchronized
                if (samples[wanted] == sampleId) {
                    pending = null
                    soundPool.play(sampleId, 1f, 1f, 1, 0, 1f)
                    Log.i(TAG, "AUDIO_PLAY cue=${wanted.name} cold=true")
                }
            }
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
