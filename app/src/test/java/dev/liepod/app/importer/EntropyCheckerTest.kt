package dev.liepod.app.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

class EntropyCheckerTest {

    @Test
    fun uniformRandom16KbReportsEncryptedWithEmCoreGuidance() {
        val randomBytes = Random(42L).nextBytes(0x4000)

        val result = EntropyChecker.analyze(randomBytes)

        assertTrue("Expected bitsPerByte > 7.9, got ${result.bitsPerByte}", result.bitsPerByte > 7.9)
        assertEquals(EntropyVerdict.ENCRYPTED, result.verdict)
        assertNotNull(result.message)
        assertTrue(
            "Expected emCORE decryption guidance in message: ${result.message}",
            result.message!!.contains("emCORE"),
        )
    }

    @Test
    fun elevatedEntropyBetween7_5And7_9ReportsLikelyEncrypted() {
        // Uniformly cycle through 192 distinct byte values -> log2(192) ~= 7.585 bits/byte.
        val bytes = ByteArray(0x4000) { idx -> (idx % 192).toByte() }

        val result = EntropyChecker.analyze(bytes)

        assertTrue(
            "Expected bitsPerByte in [7.5, 7.9), got ${result.bitsPerByte}",
            result.bitsPerByte >= 7.5 && result.bitsPerByte < 7.9,
        )
        assertEquals(EntropyVerdict.LIKELY_ENCRYPTED, result.verdict)
        assertNotNull(result.message)
        assertTrue(result.message!!.contains("emCORE"))
    }

    @Test
    fun decryptedBufferWithKnownStringsReportsOk() {
        val banner = "RTXC v3.2b\u0000Copyright 2001-2008 Apple Inc.\u0000Now Playing\u0000Cover Flow\u0000"
        val buf = ByteArray(0x4000)
        val bannerBytes = banner.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bannerBytes, 0, buf, 0x100, bannerBytes.size)

        val result = EntropyChecker.analyze(buf)

        assertEquals(EntropyVerdict.OK, result.verdict)
        assertTrue("Expected bitsPerByte < 7.5, got ${result.bitsPerByte}", result.bitsPerByte < 7.5)
        assertTrue(result.asciiStringHits.contains("RTXC"))
        assertTrue(result.asciiStringHits.contains("Copyright"))
        assertTrue(result.asciiStringHits.contains("Apple"))
        assertTrue(result.asciiStringHits.contains("Now Playing"))
        assertTrue(result.asciiStringHits.contains("Cover Flow"))
    }

    @Test
    fun emptyAndTinyBuffersReportEmptyOrTooSmall() {
        val emptyResult = EntropyChecker.analyze(ByteArray(0))
        assertEquals(EntropyVerdict.EMPTY_OR_TOO_SMALL, emptyResult.verdict)
        assertEquals(0.0, emptyResult.bitsPerByte, 0.0)

        val tinyResult = EntropyChecker.analyze(ByteArray(8) { 0x41 })
        assertEquals(EntropyVerdict.EMPTY_OR_TOO_SMALL, tinyResult.verdict)
    }

    @Test
    fun ipswZipHeaderRejectedCleanlyWithExplanation() {
        val zipBytes = ByteArray(0x200)
        zipBytes[0] = 'P'.code.toByte()
        zipBytes[1] = 'K'.code.toByte()
        zipBytes[2] = 0x03
        zipBytes[3] = 0x04

        assertTrue(EntropyChecker.isZipArchive(zipBytes))
        assertFalse(EntropyChecker.isZipArchive("RTXC".toByteArray(Charsets.US_ASCII)))

        try {
            EntropyChecker.analyze(zipBytes)
            fail("Expected IllegalArgumentException for ZIP header")
        } catch (e: IllegalArgumentException) {
            val msg = e.message.orEmpty()
            assertTrue("Expected .ipsw explanation, got: $msg", msg.contains(".ipsw", ignoreCase = true))
            assertTrue("Expected ZIP explanation, got: $msg", msg.contains("ZIP", ignoreCase = true))
            assertTrue("Expected emCORE guidance, got: $msg", msg.contains("emCORE"))
        }
    }
}
