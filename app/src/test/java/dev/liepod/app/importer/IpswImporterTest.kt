package dev.liepod.app.importer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class IpswImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun importsSynthetic24_9_1_2IpswAtomicallyAndSetsReadOnly() {
        val fwBlob = buildSyntheticFirmwareContainer()
        val ipswBytes = buildZip(
            mapOf(
                "iPod_24.1.1.2.plist" to "<plist/>".toByteArray(Charsets.UTF_8),
                "Firmware-24.9.1.2" to fwBlob,
            ),
        )
        val dir = tempFolder.newFolder("machine")
        val outputFile = File(dir, "base_disk.img")

        val result = IpswImporter.buildDiskFromIpsw(
            ipswStream = ByteArrayInputStream(ipswBytes),
            outputFile = outputFile,
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
        )

        assertTrue(outputFile.exists())
        assertTrue(outputFile.canRead())
        assertFalse("base_disk.img must be read-only", outputFile.canWrite())
        val perms = Files.getPosixFilePermissions(outputFile.toPath())
        assertFalse(PosixFilePermission.OWNER_WRITE in perms)
        assertFalse(PosixFilePermission.GROUP_WRITE in perms)
        assertFalse(PosixFilePermission.OTHERS_WRITE in perms)
        assertTrue(PosixFilePermission.OWNER_READ in perms)

        assertEquals("Firmware-24.9.1.2", result.ipswEntryName)
        assertTrue(result.revision.isVerifiedBaseline24_9_1_2)
        assertNull(result.revision.warning)
        assertTrue(result.markerStatus.isValidMbr4k)
        assertTrue(result.markerStatus.hasFatMarkerPrimary)
        assertTrue(result.markerStatus.hasFatMarkerBackup)
        assertEquals(0, result.markerStatus.nonZeroHash58Count)
        assertTrue(result.rsrcSizeBytes > 0L)

        // Partition 0 carries the full Firmware-24.9.1.2 ]ih[ image for QEMU boot.
        RandomAccessFile(outputFile, "r").use { raf ->
            val actualFw = ByteArray(fwBlob.size)
            raf.seek(8L * 4096L)
            raf.readFully(actualFw)
            assertArrayEquals(fwBlob, actualFw)
        }

        // No leftover .tmp files
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun unverifiedFirmwareRevisionEmitsWarning() {
        val fwBlob = buildSyntheticFirmwareContainer()
        val ipswBytes = buildZip(mapOf("Firmware-24.9.2.0.5" to fwBlob))
        val dir = tempFolder.newFolder("machine-unverified")
        val outputFile = File(dir, "base_disk.img")

        val result = IpswImporter.buildDiskFromIpsw(
            ipswStream = ByteArrayInputStream(ipswBytes),
            outputFile = outputFile,
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
        )

        assertEquals("Firmware-24.9.2.0.5", result.ipswEntryName)
        assertFalse(result.revision.isVerifiedBaseline24_9_1_2)
        assertNotNull(result.revision.warning)
    }

    @Test
    fun corruptZipLeavesExistingBaseDiskUntouchedAndCleansTmp() {
        val dir = tempFolder.newFolder("machine-corrupt")
        val outputFile = File(dir, "base_disk.img")
        val sentinel = "EXISTING_VALID_BASE_DISK".toByteArray(Charsets.US_ASCII)
        outputFile.writeBytes(sentinel)
        outputFile.setReadable(true, false)
        outputFile.setWritable(false, false)

        val validZip = buildZip(mapOf("Firmware-24.9.1.2" to buildSyntheticFirmwareContainer()))
        val truncatedZip = validZip.copyOfRange(0, validZip.size / 2)

        try {
            IpswImporter.buildDiskFromIpsw(
                ipswStream = ByteArrayInputStream(truncatedZip),
                outputFile = outputFile,
                fatVolumeSizeBytes = 36L * 1024L * 1024L,
            )
            fail("Expected failure for truncated ZIP")
        } catch (expected: Exception) {
            // Expected
        }

        assertArrayEquals(sentinel, outputFile.readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun rejectsZipSlipAndNonZipStreams() {
        val dir = tempFolder.newFolder("machine-bad")
        val outputFile = File(dir, "base_disk.img")

        val zipSlip = buildZip(mapOf("../Firmware-24.9.1.2" to buildSyntheticFirmwareContainer()))
        try {
            IpswImporter.buildDiskFromIpsw(ByteArrayInputStream(zipSlip), outputFile, 36L * 1024L * 1024L)
            fail("Expected IllegalArgumentException for zip-slip entry")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("path", ignoreCase = true))
        }
        assertFalse(outputFile.exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        try {
            IpswImporter.buildDiskFromIpsw(ByteArrayInputStream("not a zip".toByteArray()), outputFile, 36L * 1024L * 1024L)
            fail("Expected IllegalArgumentException for non-ZIP stream")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("ZIP", ignoreCase = true))
        }
        assertFalse(outputFile.exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun firmwareRevisionDetectorRecognizesBaselineAndWarnings() {
        val baselineFromEntry = FirmwareRevisionDetector.detect(null, "Firmware-24.9.1.2")
        assertTrue(baselineFromEntry.isVerifiedBaseline24_9_1_2)
        assertNull(baselineFromEntry.warning)

        val baselineFromIpswName = FirmwareRevisionDetector.detect(null, "iPod_24.1.1.2.ipsw")
        assertTrue(baselineFromIpswName.isVerifiedBaseline24_9_1_2)
        assertNull(baselineFromIpswName.warning)

        val baselineFromOsos = FirmwareRevisionDetector.detect(
            "RTXC Firmware-24.9.1.2 build".toByteArray(Charsets.US_ASCII),
            null,
        )
        assertTrue(baselineFromOsos.isVerifiedBaseline24_9_1_2)

        val other = FirmwareRevisionDetector.detect(null, "Firmware-24.9.2.0.4")
        assertFalse(other.isVerifiedBaseline24_9_1_2)
        assertNotNull(other.warning)

        val unknown = FirmwareRevisionDetector.detect(null, null)
        assertFalse(unknown.isVerifiedBaseline24_9_1_2)
        assertNotNull(unknown.warning)
    }

    @Test
    fun unencryptedOsosWithUnrelated24xVersionDoesNotOverrideVerifiedEntryName() {
        val rsrcImage = FwToolParserTest.build8702Image(
            format = 0x00,
            payload = ByteArray(0x200) { (it and 0xFF).toByte() },
        )
        val ososPayload = ByteArray(0x1000)
        val marker = "unrelated 24.0.0.1 string".toByteArray(Charsets.US_ASCII)
        System.arraycopy(marker, 0, ososPayload, 0x40, marker.size)
        val ososImage = FwToolParserTest.build8702Image(
            format = 0x00,
            payload = ososPayload,
        )
        val fwBlob = FwToolParserTest.buildContainer(
            dirOffset = 0,
            imageBase = 0x1000,
            entries = listOf(
                FwToolParserTest.Companion.SyntheticEntry(
                    dev = "dskr",
                    type = "osos",
                    id = 1,
                    rawDevOffset = 0x200,
                    length = ososImage.size - 0x1000,
                    addr = 0x08000000,
                    blob = ososImage,
                ),
                FwToolParserTest.Companion.SyntheticEntry(
                    dev = "dskr",
                    type = "rsrc",
                    id = 2,
                    rawDevOffset = 0x1C00,
                    length = rsrcImage.size,
                    addr = 0x09000000,
                    blob = rsrcImage,
                ),
            ),
        )
        val zip = buildZip(mapOf("Firmware-24.9.1.2" to fwBlob))
        val dir = tempFolder.newFolder("machine-anchored")
        val outputFile = File(dir, "base_disk.img")

        val result = IpswImporter.buildDiskFromIpsw(
            ipswStream = ByteArrayInputStream(zip),
            outputFile = outputFile,
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
        )

        assertTrue(result.revision.isVerifiedBaseline24_9_1_2)
        assertNull(result.revision.warning)
        assertEquals(rsrcImage.size.toLong(), result.rsrcSizeBytes)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    private fun buildSyntheticFirmwareContainer(): ByteArray {
        val rsrcImage = FwToolParserTest.build8702Image(
            format = 0x00,
            payload = ByteArray(0x200) { (it and 0xFF).toByte() },
            footer = ByteArray(0x10),
        )
        val ososImage = FwToolParserTest.build8702Image(
            format = 0x03,
            payload = ByteArray(0x1000) { 0x5A },
            footer = ByteArray(0x10),
        )
        return FwToolParserTest.buildContainer(
            dirOffset = 0,
            imageBase = 0x1000,
            entries = listOf(
                FwToolParserTest.Companion.SyntheticEntry(
                    dev = "dskr",
                    type = "osos",
                    id = 1,
                    rawDevOffset = 0x200,
                    length = ososImage.size - 0x1000,
                    addr = 0x08000000,
                    blob = ososImage,
                ),
                FwToolParserTest.Companion.SyntheticEntry(
                    dev = "dskr",
                    type = "rsrc",
                    id = 2,
                    rawDevOffset = 0x1C00,
                    length = rsrcImage.size,
                    addr = 0x09000000,
                    blob = rsrcImage,
                ),
            ),
        )
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
