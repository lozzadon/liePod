package dev.liepod.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PcmResamplerTest {

    @Test
    fun test_passthrough_44100_stereo() {
        val src = shortArrayOf(
            0x0102.toShort(),
            (-32768).toShort(),
            32767.toShort(),
            (-1).toShort(),
        )

        val actual = PcmResampler.toStereo44100(src, srcRate = 44100, srcChannels = 2)

        val expected = byteArrayOf(
            0x02, 0x01,             // 0x0102 LE
            0x00, 0x80.toByte(),    // -32768 LE
            0xFF.toByte(), 0x7F,    // 32767 LE
            0xFF.toByte(), 0xFF.toByte(), // -1 LE
        )
        assertArrayEquals(expected, actual)
    }

    @Test
    fun test_mono_to_stereo_duplicates_samples() {
        val src = shortArrayOf(100, -200)

        val actual = PcmResampler.toStereo44100(src, srcRate = 44100, srcChannels = 1)

        val expected = byteArrayOf(
            100, 0,                 // L = 100
            100, 0,                 // R = 100
            0x38, 0xFF.toByte(),    // L = -200 (0xFF38)
            0x38, 0xFF.toByte(),    // R = -200 (0xFF38)
        )
        assertArrayEquals(expected, actual)
    }

    @Test
    fun test_48000_to_44100_preserves_duration_and_sine_smoothness() {
        val srcRate = 48000
        val srcFrames = 4800 // 100 ms
        val freqHz = 440.0
        val amp = 16000.0
        val src = ShortArray(srcFrames * 2)
        for (i in 0 until srcFrames) {
            val sample = (amp * sin(2.0 * PI * freqHz * i / srcRate)).roundToInt().toShort()
            src[i * 2] = sample
            src[i * 2 + 1] = (-sample).toShort()
        }

        val pcm = PcmResampler.toStereo44100(src, srcRate = srcRate, srcChannels = 2)

        assertEquals("Expected 4 bytes per stereo frame", 0, pcm.size % 4)
        val outFrames = pcm.size / 4
        assertTrue("Expected ~4410 frames, got $outFrames", abs(outFrames - 4410) <= 2)

        val outRate = 44100
        var prevLeft = 0
        var maxStep = 0
        var maxAbsErr = 0.0
        for (i in 0 until outFrames) {
            val loL = pcm[i * 4].toInt() and 0xFF
            val hiL = pcm[i * 4 + 1].toInt()
            val left = ((hiL shl 8) or loL).toShort().toInt()

            val loR = pcm[i * 4 + 2].toInt() and 0xFF
            val hiR = pcm[i * 4 + 3].toInt()
            val right = ((hiR shl 8) or loR).toShort().toInt()

            // Stereo channels stay anti-phase and never clip.
            assertEquals("Frame $i L/R symmetry", -left, right)
            assertTrue("Frame $i within safe amplitude", abs(left) <= 16050)

            val expectedLeft = amp * sin(2.0 * PI * freqHz * i / outRate)
            val err = abs(left - expectedLeft)
            if (err > maxAbsErr) maxAbsErr = err

            if (i > 0) {
                val step = abs(left - prevLeft)
                if (step > maxStep) maxStep = step
            }
            prevLeft = left
        }

        // Max analytical step of 440 Hz sine @ 44.1 kHz with amp 16000 is ~1003.
        assertTrue("Expected smooth sine transitions, maxStep=$maxStep", maxStep < 1200)
        // Linear interpolation error on 440 Hz @ 48 kHz is small (<< 1% of full scale).
        assertTrue("Expected accurate resampled sine, maxAbsErr=$maxAbsErr", maxAbsErr < 150.0)
    }

    @Test
    fun test_empty_or_invalid_rate_returns_empty() {
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(), 44100, 2).size)
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(10, 20), 0, 2).size)
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(10, 20), -44100, 2).size)
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(10, 20), 44100, 0).size)
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(10, 20), 44100, -1).size)
        // Truncated partial stereo frame (1 short with 2 channels) has 0 complete frames.
        assertEquals(0, PcmResampler.toStereo44100(shortArrayOf(10), 44100, 2).size)
    }
}
