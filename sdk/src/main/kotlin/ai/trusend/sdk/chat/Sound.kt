package ai.trusend.sdk.chat

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * The two sounds of the web widget, made on the spot: [notes] are frequency in Hz, start and length in seconds. Part of
 * the system sounds, so the silent mode of the phone mutes them.
 */
internal enum class Sound(private val gain: Float, private vararg val notes: Triple<Double, Double, Double>) {
    SENT(0.18f, Triple(587.33, 0.0, 0.06), Triple(880.0, 0.05, 0.09)),
    RECEIVED(0.3f, Triple(880.0, 0.0, 0.08), Triple(659.25, 0.07, 0.16));

    private val samples: ShortArray by lazy {
        val length = notes.maxOf { it.second + it.third }
        ShortArray((length * RATE).toInt()) { index ->
            val at = index.toDouble() / RATE
            val value = notes.sumOf { (frequency, start, duration) ->
                val passed = at - start
                // A ramp at both ends of a note: without it there is a click.
                if (passed !in 0.0..duration) 0.0 else sin(2 * PI * frequency * passed) * min(1.0, min(passed, duration - passed) / RAMP)
            }
            (value.coerceIn(-1.0, 1.0) * gain * Short.MAX_VALUE).toInt().toShort()
        }
    }

    fun play() {
        try {
            val track = AudioTrack(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                samples.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            track.write(samples, 0, samples.size)
            track.notificationMarkerPosition = samples.size - 1
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(track: AudioTrack) = track.release()
                override fun onPeriodicNotification(track: AudioTrack) = Unit
            })
            track.play()
        } catch (_: RuntimeException) {
            // No free audio channel: the message is on screen anyway.
        }
    }

    private companion object {
        const val RATE = 44_100
        const val RAMP = 0.008
    }
}
