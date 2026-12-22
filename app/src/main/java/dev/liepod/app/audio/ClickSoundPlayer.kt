package dev.liepod.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Plays a mathematically synthesized ~4 ms iPod-style click sound using
 * `AudioTrack` in `MODE_STATIC` (zero external audio assets or temp files).
 *
 * Audio initialization and playback failures are ignored gracefully so
 * headless, muted, or restricted devices never crash.
 */
class ClickSoundPlayer(@Suppress("UNUSED_PARAMETER") context: Context) {

    private val lock = Any()
    private var track: AudioTrack? = null
    private var hasPlayed = false
    private var released = false

    init {
        track = createStaticClickTrack()
    }

    fun playClick() {
        synchronized(lock) {
            if (released) return
            val activeTrack = track ?: return
            try {
                if (hasPlayed) {
                    if (activeTrack.playState != AudioTrack.PLAYSTATE_STOPPED) {
                        activeTrack.stop()
                    }
                    activeTrack.reloadStaticData()
                }
                activeTrack.play()
                hasPlayed = true
            } catch (_: IllegalStateException) {
                // Ignore playback errors on headless/muted/interrupted audio stacks.
            } catch (_: UnsupportedOperationException) {
                // Ignore when static AudioTrack playback is unsupported.
            }
        }
    }

    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            val activeTrack = track
            track = null
            if (activeTrack != null) {
                try {
                    if (activeTrack.playState != AudioTrack.PLAYSTATE_STOPPED) {
                        activeTrack.stop()
                    }
                } catch (_: RuntimeException) {
                    // Ignore stop failure so release() still runs.
                }
                try {
                    activeTrack.release()
                } catch (_: RuntimeException) {
                    // Ignore release failure.
                }
            }
        }
    }

    private fun createStaticClickTrack(): AudioTrack? {
        val samples = synthesizeClickPcm(SAMPLE_RATE, DURATION_MS)
        val bufferSizeBytes = samples.size * PcmResampler.BYTES_PER_SAMPLE
        var candidate: AudioTrack? = null
        return try {
            candidate = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (candidate.state != AudioTrack.STATE_INITIALIZED) {
                candidate.release()
                return null
            }

            val written = candidate.write(samples, 0, samples.size)
            if (written != samples.size) {
                candidate.release()
                return null
            }

            candidate
        } catch (_: RuntimeException) {
            try {
                candidate?.release()
            } catch (_: RuntimeException) {
                // Ignore cleanup failure.
            }
            null
        }
    }

    companion object {
        const val SAMPLE_RATE = 44100
        const val DURATION_MS = 4.0

        private const val PRIMARY_FREQ_HZ = 2400.0
        private const val HARMONIC_FREQ_HZ = 4150.0
        private const val BODY_DECAY_SEC = 0.00085
        private const val TRANSIENT_DECAY_SEC = 0.00028
        private const val PEAK_AMPLITUDE = 0.60 * Short.MAX_VALUE
        private const val ATTACK_SAMPLES = 3
        private const val FADE_OUT_SAMPLES = 12

        /**
         * Synthesizes a damped woody/plastic click waveform (~176 samples at
         * 44.1 kHz, 4 ms) with deterministic transient shaping and zero-crossing ends.
         */
        internal fun synthesizeClickPcm(
            sampleRate: Int = SAMPLE_RATE,
            durationMs: Double = DURATION_MS,
        ): ShortArray {
            if (sampleRate <= 0 || durationMs <= 0.0) {
                return ShortArray(0)
            }
            val sampleCount = ((sampleRate * durationMs) / 1000.0).roundToInt().coerceAtLeast(1)
            val pcm = ShortArray(sampleCount)
            var rngState = 0x5DEECE66DuL

            for (i in 0 until sampleCount) {
                val t = i.toDouble() / sampleRate.toDouble()

                // Deterministic LCG noise in [-1.0, 1.0] for crisp tactile onset.
                rngState = rngState * 6364136223846793005uL + 1442695040888963407uL
                val noise = (((rngState shr 33).toInt() and 0xFFFF) / 32767.5) - 1.0

                val attack = if (i < ATTACK_SAMPLES) {
                    (i + 1).toDouble() / (ATTACK_SAMPLES + 1).toDouble()
                } else {
                    1.0
                }
                val fadeOut = if (i >= sampleCount - FADE_OUT_SAMPLES) {
                    val remaining = (sampleCount - 1 - i).toDouble() / FADE_OUT_SAMPLES.toDouble()
                    0.5 * (1.0 - cos(PI * remaining.coerceIn(0.0, 1.0)))
                } else {
                    1.0
                }

                val body = 0.68 * cos(2.0 * PI * PRIMARY_FREQ_HZ * t) +
                    0.22 * cos(2.0 * PI * HARMONIC_FREQ_HZ * t)
                val transient = 0.35 * noise * exp(-t / TRANSIENT_DECAY_SEC)
                val envelope = attack * fadeOut * exp(-t / BODY_DECAY_SEC)

                val value = (body * envelope + transient * attack * fadeOut) * PEAK_AMPLITUDE
                pcm[i] = value.roundToLong()
                    .coerceIn(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
                    .toShort()
            }

            return pcm
        }
    }
}
