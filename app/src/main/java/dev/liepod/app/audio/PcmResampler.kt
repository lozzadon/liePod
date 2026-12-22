package dev.liepod.app.audio

import kotlin.math.roundToLong

/**
 * Pure-Kotlin PCM converter producing 44.1 kHz, 16-bit signed little-endian
 * stereo PCM matching `ipod_classic_i2s.c` and `qemu_audio_aaudio.c`.
 */
object PcmResampler {

    const val TARGET_SAMPLE_RATE = 44100
    const val TARGET_CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val BYTES_PER_FRAME = TARGET_CHANNELS * BYTES_PER_SAMPLE

    private const val MAX_OUTPUT_FRAMES = Int.MAX_VALUE / BYTES_PER_FRAME

    /**
     * Converts interleaved 16-bit signed PCM frames at [srcRate] Hz and
     * [srcChannels] channels into interleaved little-endian stereo s16 PCM
     * at [TARGET_SAMPLE_RATE] Hz.
     *
     * Returns an empty array if [src] has no complete frames, [srcRate] or
     * [srcChannels] is non-positive, or the resampled length would overflow.
     */
    fun toStereo44100(src: ShortArray, srcRate: Int, srcChannels: Int): ByteArray {
        if (src.isEmpty() || srcRate <= 0 || srcChannels <= 0) {
            return ByteArray(0)
        }

        val srcFrames = src.size / srcChannels
        if (srcFrames <= 0) {
            return ByteArray(0)
        }

        if (srcRate == TARGET_SAMPLE_RATE) {
            return convertSameRate(src, srcFrames, srcChannels)
        }

        val outFramesLong = (srcFrames.toLong() * TARGET_SAMPLE_RATE.toLong() + (srcRate.toLong() / 2L)) /
            srcRate.toLong()
        if (outFramesLong <= 0L || outFramesLong > MAX_OUTPUT_FRAMES.toLong()) {
            return ByteArray(0)
        }

        val outFrames = outFramesLong.toInt()
        val out = ByteArray(outFrames * BYTES_PER_FRAME)
        val ratio = srcRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val lastFrame = srcFrames - 1

        var outPos = 0
        for (i in 0 until outFrames) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastFrame)
            val idx1 = if (idx0 < lastFrame) idx0 + 1 else lastFrame
            val frac = (srcPos - idx0).coerceIn(0.0, 1.0)

            val base0 = idx0 * srcChannels
            val base1 = idx1 * srcChannels

            val l0 = src[base0].toDouble()
            val l1 = src[base1].toDouble()
            val leftSample = doubleToS16(l0 + (l1 - l0) * frac)

            val rightSample = if (srcChannels == 1) {
                leftSample
            } else {
                val r0 = src[base0 + 1].toDouble()
                val r1 = src[base1 + 1].toDouble()
                doubleToS16(r0 + (r1 - r0) * frac)
            }

            outPos = writeShortLe(out, outPos, leftSample)
            outPos = writeShortLe(out, outPos, rightSample)
        }

        return out
    }

    private fun convertSameRate(src: ShortArray, srcFrames: Int, srcChannels: Int): ByteArray {
        if (srcFrames > MAX_OUTPUT_FRAMES) {
            return ByteArray(0)
        }
        val out = ByteArray(srcFrames * BYTES_PER_FRAME)
        var outPos = 0
        if (srcChannels == 1) {
            for (i in 0 until srcFrames) {
                val sample = src[i]
                outPos = writeShortLe(out, outPos, sample)
                outPos = writeShortLe(out, outPos, sample)
            }
        } else {
            for (i in 0 until srcFrames) {
                val base = i * srcChannels
                outPos = writeShortLe(out, outPos, src[base])
                outPos = writeShortLe(out, outPos, src[base + 1])
            }
        }
        return out
    }

    private fun doubleToS16(sample: Double): Short {
        if (!sample.isFinite()) return 0
        return sample.roundToLong()
            .coerceIn(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
            .toShort()
    }

    private fun writeShortLe(dst: ByteArray, offset: Int, value: Short): Int {
        val bits = value.toInt()
        dst[offset] = (bits and 0xFF).toByte()
        dst[offset + 1] = ((bits ushr 8) and 0xFF).toByte()
        return offset + 2
    }
}
