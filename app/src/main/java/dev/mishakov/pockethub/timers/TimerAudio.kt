package dev.mishakov.pockethub.timers

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import android.util.Log
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.data.timer.TimerVolumeChannel
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerSignals.Voice

/**
 * SoundPool audio attributes are immutable. Keep one pool per selected usage,
 * and read the current preference for every cue, including service playback.
 */
object TimerAudio {
    private const val TAG = "PocketHubTimer"
    private const val MAX_STREAMS = 4

    private val pools = mutableMapOf<TimerVolumeChannel, Samples>()

    fun preload(context: Context) {
        synchronized(this) { samplesFor(context) }
    }

    fun play(context: Context, cue: TimerCue, voice: Voice? = null) {
        synchronized(this) {
            samplesFor(context).play(cue, voice)
        }
    }

    private fun samplesFor(context: Context): Samples {
        val channel = TimerSignalStore.get(context).volumeChannel()
        return pools.getOrPut(channel) { Samples(context, channel) }
    }

    private class Samples(context: Context, private val channel: TimerVolumeChannel) {
        private val usage = when (channel) {
            TimerVolumeChannel.ALARM -> AudioAttributes.USAGE_ALARM
            TimerVolumeChannel.MEDIA -> AudioAttributes.USAGE_MEDIA
        }
        private val pool = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .build()
        private val loaded = mutableSetOf<Int>()
        private val failed = mutableSetOf<Int>()
        private val pending = mutableMapOf<Int, Pair<TimerCue, Long>>()
        private val samples: Map<TimerCue, Int>

        private val voices: Map<Voice, Int>

        init {
            pool.setOnLoadCompleteListener { _, sampleId, status ->
                synchronized(TimerAudio) {
                    val request = pending.remove(sampleId)
                    if (status != 0) {
                        failed += sampleId
                        Log.w(TAG, "AUDIO_LOAD_FAILED sample=$sampleId status=$status")
                    } else {
                        loaded += sampleId
                        // A cold background service can request a cue while its sample
                        // is still loading. Do not replay it late or after a channel change.
                        if (request != null && SystemClock.elapsedRealtime() - request.second < 500 &&
                            TimerSignalStore.get(context).volumeChannel() == channel
                        ) playLoaded(sampleId, request.first)
                    }
                }
            }
            samples = mapOf(
                TimerCue.WARN to pool.load(context, R.raw.timer_warn, 1),
                TimerCue.WORK_START to pool.load(context, R.raw.timer_work_start, 1),
                TimerCue.REST_START to pool.load(context, R.raw.timer_rest_start, 1),
                TimerCue.CYCLE_REST_START to pool.load(context, R.raw.timer_cycle_start, 1),
                TimerCue.COMPLETE to pool.load(context, R.raw.timer_complete, 1)
            )
            voices = mapOf(
                Voice.WORK to pool.load(context, R.raw.tabata_dmitri_work, 1),
                Voice.REST to pool.load(context, R.raw.tabata_dmitri_rest, 1)
            )
        }

        fun play(cue: TimerCue, voice: Voice?) {
            // Only play a ready voice sample at this exact warning. Never enqueue speech.
            val speech = voice?.let { voices[it] }
            if (speech != null && speech in loaded && pool.play(speech, 1f, 1f, 1, 0, 1f) != 0) {
                Log.i(TAG, "TABATA_VOICE cue=${cue.name} voice=$voice usage=$usage")
                return
            }
            val sample = samples.getValue(cue)
            when {
                sample in loaded -> playLoaded(sample, cue)
                sample != 0 && sample !in failed -> pending[sample] = cue to SystemClock.elapsedRealtime()
            }
        }

        private fun playLoaded(sample: Int, cue: TimerCue) {
            val stream = pool.play(sample, 1f, 1f, 1, 0, 1f)
            if (stream == 0) Log.w(TAG, "AUDIO_PLAY_FAILED cue=${cue.name}")
            else Log.i(TAG, "AUDIO_PLAY cue=${cue.name} usage=$usage")
        }
    }
}
