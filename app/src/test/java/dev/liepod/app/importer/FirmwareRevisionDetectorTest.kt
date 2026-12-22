package dev.liepod.app.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareRevisionDetectorTest {

    @Test
    fun anchoredFirmwareMarkerBeatsEarlierBare24xVersionInOsos() {
        val osos = "libfoo 24.0.0.1 init\u0000Firmware-24.9.1.2\u0000"
            .toByteArray(Charsets.US_ASCII)

        val info = FirmwareRevisionDetector.detect(ososBytes = osos, ipswEntryName = null)

        assertTrue(info.isVerifiedBaseline24_9_1_2)
        assertEquals("Firmware-24.9.1.2", info.label)
        assertNull(info.warning)
    }

    @Test
    fun ipswEntryFirmwareMarkerBeatsBare24xVersionInOsos() {
        val osos = "ip=24.0.0.1 gateway=24.1.2.3"
            .toByteArray(Charsets.US_ASCII)

        val info = FirmwareRevisionDetector.detect(ososBytes = osos, ipswEntryName = "Firmware-24.9.1.2")

        assertTrue(info.isVerifiedBaseline24_9_1_2)
        assertEquals("Firmware-24.9.1.2", info.label)
        assertNull(info.warning)
    }

    @Test
    fun rejectsTrailingDotOrPartialTruncationAndPreservesSixPlusSegments() {
        val sixSegments = "Firmware-24.9.1.2.3.4 build".toByteArray(Charsets.US_ASCII)
        val sixInfo = FirmwareRevisionDetector.detect(sixSegments, null)
        assertFalse(sixInfo.isVerifiedBaseline24_9_1_2)
        assertEquals("Firmware-24.9.1.2.3.4", sixInfo.label)
        assertNotNull(sixInfo.warning)

        val trailingDot = "Firmware-24.9.1.2.foo".toByteArray(Charsets.US_ASCII)
        val dotInfo = FirmwareRevisionDetector.detect(trailingDot, null)
        assertFalse(dotInfo.isVerifiedBaseline24_9_1_2)
        assertEquals("Unknown", dotInfo.label)
    }

    @Test
    fun fallsBackToBare24xOnlyWhenNoFirmwareMarkerExists() {
        val bare = "RTXC build 24.9.2.0 done".toByteArray(Charsets.US_ASCII)
        val info = FirmwareRevisionDetector.detect(ososBytes = bare, ipswEntryName = null)
        assertFalse(info.isVerifiedBaseline24_9_1_2)
        assertEquals("Firmware-24.9.2.0", info.label)
        assertNotNull(info.warning)
    }

    @Test
    fun skipsNonVersionFirmwarePrefixAndMatchesLaterRealMarker() {
        val osos = "Firmware-header ... Firmware-24.9.1.2 ".toByteArray(Charsets.US_ASCII)
        val info = FirmwareRevisionDetector.detect(osos, null)
        assertTrue(info.isVerifiedBaseline24_9_1_2)
        assertNull(info.warning)
    }
}
