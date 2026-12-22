package dev.liepod.app.importer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArtifactStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun test_replacing_base_disk_deletes_stale_overlay() {
        val dir = tempFolder.newFolder("classic-6g-replace-disk")
        val store = ArtifactStore(dir)

        val initialDisk = buildMinimalValid4kDisk(marker = "INITIAL_DISK")
        val firstResult = store.importDiskImage(ByteArrayInputStream(initialDisk), "disk-v1.img")
        assertTrue(firstResult is ImportOutcome.Success)

        // Create a stale overlay simulating prior boot writes.
        store.overlayFile.writeBytes("STALE_QCOW2_OVERLAY".toByteArray(Charsets.US_ASCII))
        assertTrue(store.overlayFile.exists())

        // Replace base_disk.img with a new valid 4K MBR disk image.
        val replacementDisk = buildMinimalValid4kDisk(marker = "REPLACEMENT_DISK")
        val secondResult = store.importDiskImage(ByteArrayInputStream(replacementDisk), "disk-v2.img")
        assertTrue(secondResult is ImportOutcome.Success)
        val success = secondResult as ImportOutcome.Success

        assertFalse("Stale overlay.qcow2 must be deleted when base_disk.img is replaced", store.overlayFile.exists())
        assertTrue(store.baseDiskFile.exists())
        assertArrayEquals(replacementDisk, store.baseDiskFile.readBytes())
        assertFalse("base_disk.img must be read-only", store.baseDiskFile.canWrite())
        val perms = Files.getPosixFilePermissions(store.baseDiskFile.toPath())
        assertFalse(PosixFilePermission.OWNER_WRITE in perms)
        assertFalse(PosixFilePermission.GROUP_WRITE in perms)
        assertFalse(PosixFilePermission.OTHERS_WRITE in perms)
        assertTrue(PosixFilePermission.OWNER_READ in perms)

        assertEquals("disk-v2.img", success.manifest.baseDiskSourceName)
        assertEquals(replacementDisk.size.toLong(), success.manifest.baseDiskSizeBytes)
        assertTrue(store.manifestFile.exists())
        assertEquals(success.manifest, store.loadManifest())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun test_replacing_base_disk_via_ipsw_deletes_stale_overlay() {
        val dir = tempFolder.newFolder("classic-6g-replace-ipsw")
        val store = ArtifactStore(dir)

        store.overlayFile.writeBytes("STALE_OVERLAY".toByteArray(Charsets.US_ASCII))
        val ipswBytes = buildSyntheticIpsw("Firmware-24.9.1.2")

        val outcome = store.importIpsw(
            input = ByteArrayInputStream(ipswBytes),
            sourceName = "iPod_24.1.1.2.ipsw",
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
        )
        assertTrue("Expected Success, got $outcome", outcome is ImportOutcome.Success)
        val success = outcome as ImportOutcome.Success

        assertFalse(store.overlayFile.exists())
        assertTrue(store.baseDiskFile.exists())
        assertFalse(store.baseDiskFile.canWrite())
        assertEquals("Firmware-24.9.1.2", success.manifest.ipswEntryName)
        assertEquals("iPod_24.1.1.2.ipsw", success.manifest.baseDiskSourceName)
        assertTrue(success.manifest.isVerifiedBaseline24_9_1_2)
        assertNull(success.warning)
        assertEquals(success.manifest, store.loadManifest())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun test_invalid_disk_image_preserves_existing_base_disk_and_overlay() {
        val dir = tempFolder.newFolder("classic-6g-invalid-disk")
        val store = ArtifactStore(dir)

        val validDisk = buildMinimalValid4kDisk(marker = "VALID_DISK")
        assertTrue(store.importDiskImage(ByteArrayInputStream(validDisk), "valid.img") is ImportOutcome.Success)
        val overlayBytes = "KEEP_ME_OVERLAY".toByteArray(Charsets.US_ASCII)
        store.overlayFile.writeBytes(overlayBytes)

        val badDisk = ByteArray(8192) { 0x42 }
        val outcome = store.importDiskImage(ByteArrayInputStream(badDisk), "bad.img")
        assertTrue(outcome is ImportOutcome.Error)

        assertArrayEquals(validDisk, store.baseDiskFile.readBytes())
        assertTrue(store.overlayFile.exists())
        assertArrayEquals(overlayBytes, store.overlayFile.readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun test_invalid_encrypted_osos_does_not_overwrite_existing_valid_osos() {
        val dir = tempFolder.newFolder("classic-6g-osos-atomic")
        val store = ArtifactStore(dir)

        val validOsos = buildDecryptedOsos("RTXC Copyright Apple Firmware-24.9.1.2 ")
        val okOutcome = store.importOsos(ByteArrayInputStream(validOsos), "osos_good.bin")
        assertTrue("Expected valid osos import success, got $okOutcome", okOutcome is ImportOutcome.Success)
        val okManifest = (okOutcome as ImportOutcome.Success).manifest
        assertTrue(okManifest.isVerifiedBaseline24_9_1_2)
        assertNull(okOutcome.warning)

        // Generate high-entropy random buffer simulating encrypted osos.
        val encryptedOsos = ByteArray(24 * 1024)
        Random(42L).nextBytes(encryptedOsos)
        // Ensure it does not accidentally start with PK\x03\x04.
        encryptedOsos[0] = 0x11

        val errOutcome = store.importOsos(ByteArrayInputStream(encryptedOsos), "osos_enc.bin")
        assertTrue("Expected Error for encrypted osos", errOutcome is ImportOutcome.Error)
        val errMsg = (errOutcome as ImportOutcome.Error).message
        assertTrue("Error should guide user to emCORE: $errMsg", errMsg.contains("emCORE", ignoreCase = true))

        assertTrue(store.ososFile.exists())
        assertArrayEquals(validOsos, store.ososFile.readBytes())
        assertEquals(okManifest, store.loadManifest())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun test_zip_archive_rejected_as_osos_without_overwriting_existing() {
        val dir = tempFolder.newFolder("classic-6g-osos-zip")
        val store = ArtifactStore(dir)

        val validOsos = buildDecryptedOsos("RTXC Copyright Apple Firmware-24.9.1.2 ")
        assertTrue(store.importOsos(ByteArrayInputStream(validOsos), "osos_good.bin") is ImportOutcome.Success)

        val fakeIpsw = buildSyntheticIpsw("Firmware-24.9.1.2")
        val errOutcome = store.importOsos(ByteArrayInputStream(fakeIpsw), "iPod_24.1.1.2.ipsw")
        assertTrue("Expected Error when .ipsw passed to importOsos", errOutcome is ImportOutcome.Error)
        val msg = (errOutcome as ImportOutcome.Error).message
        assertTrue("Expected ZIP/emCORE message, got: $msg", msg.contains("emCORE", ignoreCase = true))

        assertArrayEquals(validOsos, store.ososFile.readBytes())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun test_reset_overlay_preserves_base_disk_and_osos() {
        val dir = tempFolder.newFolder("classic-6g-reset-overlay")
        val store = ArtifactStore(dir)

        val validOsos = buildDecryptedOsos("RTXC Copyright Apple Firmware-24.9.1.2 ")
        val validDisk = buildMinimalValid4kDisk(marker = "BASE_DISK_DATA")
        assertTrue(store.importOsos(ByteArrayInputStream(validOsos), "osos.bin") is ImportOutcome.Success)
        assertTrue(store.importDiskImage(ByteArrayInputStream(validDisk), "base.img") is ImportOutcome.Success)

        store.overlayFile.writeBytes("OVERLAY_DATA".toByteArray(Charsets.US_ASCII))
        assertTrue(store.overlayFile.exists())
        assertTrue(store.isReadyToBoot())

        assertTrue(store.resetOverlay())
        assertFalse(store.overlayFile.exists())
        assertTrue(store.baseDiskFile.exists())
        assertTrue(store.ososFile.exists())
        assertArrayEquals(validDisk, store.baseDiskFile.readBytes())
        assertArrayEquals(validOsos, store.ososFile.readBytes())
        assertTrue(store.isReadyToBoot())
        // Calling resetOverlay again when already absent stays idempotent.
        assertTrue(store.resetOverlay())
    }

    @Test
    fun test_manifest_round_trip_escapes_special_characters() {
        val dir = tempFolder.newFolder("classic-6g-manifest-escape")
        val store = ArtifactStore(dir)

        val weirdName = "my \"quoted\" \\path\\\nline\t2.bin"
        val validOsos = buildDecryptedOsos("RTXC Copyright Apple Firmware-24.9.1.2 ")
        val outcome = store.importOsos(ByteArrayInputStream(validOsos), weirdName)
        assertTrue(outcome is ImportOutcome.Success)

        val loaded = store.loadManifest()
        assertEquals(weirdName, loaded.ososSourceName)
        assertNotNull(loaded.ososEntropyBitsPerByte)
        assertEquals(validOsos.size.toLong(), loaded.ososSizeBytes)
        assertTrue("RTXC" in loaded.ososAsciiHits)
    }

    private fun buildDecryptedOsos(pattern: String): ByteArray {
        val patternBytes = pattern.toByteArray(Charsets.US_ASCII)
        val size = 24 * 1024
        return ByteArray(size) { idx -> patternBytes[idx % patternBytes.size] }
    }

    private fun buildMinimalValid4kDisk(marker: String): ByteArray {
        val totalBlocks = 16
        val disk = ByteArray(totalBlocks * 4096)

        // MBR at offset 0: partition 1 = FAT32 (type 0x0B), start block 8, count 8 (4 KiB units).
        val ent1 = 0x1BE + 16
        disk[ent1 + 4] = 0x0B
        writeU32Le(disk, ent1 + 8, 8L)
        writeU32Le(disk, ent1 + 12, 8L)
        disk[0x1FE] = 0x55
        disk[0x1FF] = 0xAA.toByte()

        // Primary VBR at block 8 (byte 0x8000): 512 bps, backup VBR sector 6, "FAT" marker at +0x34.
        val vbrOff = 8 * 4096
        writeU16Le(disk, vbrOff + 0x0B, 512)
        writeU16Le(disk, vbrOff + 0x32, 6)
        writeAscii(disk, vbrOff + 0x34, "FAT")
        disk[vbrOff + 0x1FE] = 0x55
        disk[vbrOff + 0x1FF] = 0xAA.toByte()

        // Backup VBR at sector 6.
        val bkOff = vbrOff + 6 * 512
        writeAscii(disk, bkOff + 0x34, "FAT")
        disk[bkOff + 0x1FE] = 0x55
        disk[bkOff + 0x1FF] = 0xAA.toByte()

        // Embed marker bytes so tests distinguish old vs new disks.
        writeAscii(disk, vbrOff + 0x100, marker)
        return disk
    }

    private fun buildSyntheticIpsw(entryName: String): ByteArray {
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
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(fwBlob)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun writeU16Le(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeU32Le(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun writeAscii(buf: ByteArray, off: Int, s: String) {
        val bytes = s.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, off, bytes.size)
    }
}
