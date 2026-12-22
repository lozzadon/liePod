package dev.liepod.app.importer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DiskImageBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun buildsValid4kMbrAndSpecCompliantFat32Volume() {
        val rsrc = ByteArray(5000) { (it * 7 and 0xFF).toByte() } // non-4K-aligned to verify padding
        val outFile = tempFolder.newFile("E.img")

        val result = DiskImageBuilder.buildFromRsrc(
            rsrcBytes = rsrc,
            fatVolumeSizeBytes = DiskImageBuilder.DEFAULT_FAT_VOLUME_SIZE_BYTES,
            outputFile = outFile,
        )

        val expectedFwBlocks = 2L // ceil(5000 / 4096)
        val expectedFatBlocks = DiskImageBuilder.DEFAULT_FAT_VOLUME_SIZE_BYTES / 4096L
        assertEquals(8, result.fwStartBlock)
        assertEquals(expectedFwBlocks, result.fwBlocks)
        assertEquals(8L + expectedFwBlocks, result.fatStartBlock)
        assertEquals(expectedFatBlocks, result.fatBlocks)
        assertTrue("FAT32 requires >= 65525 clusters, got ${result.clusterCount}", result.clusterCount >= 65525)
        assertEquals((8L + expectedFwBlocks + expectedFatBlocks) * 4096L, outFile.length())
        assertEquals(outFile.length(), result.totalSizeBytes)

        RandomAccessFile(outFile, "r").use { raf ->
            // MBR verification (4096-byte units)
            val mbr = ByteArray(512)
            raf.seek(0)
            raf.readFully(mbr)
            val mbrBuf = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x55, mbr[0x1FE].toInt() and 0xFF)
            assertEquals(0xAA, mbr[0x1FF].toInt() and 0xFF)

            // Entry 0: firmware partition, type 0x00, start block 8
            assertEquals(0x00, mbr[0x1BE + 4].toInt() and 0xFF)
            assertEquals(8, mbrBuf.getInt(0x1BE + 8))
            assertEquals(expectedFwBlocks.toInt(), mbrBuf.getInt(0x1BE + 12))

            // Entry 1: FAT32 partition, type 0x0b, start block 10
            assertEquals(0x0B, mbr[0x1CE + 4].toInt() and 0xFF)
            assertEquals((8L + expectedFwBlocks).toInt(), mbrBuf.getInt(0x1CE + 8))
            assertEquals(expectedFatBlocks.toInt(), mbrBuf.getInt(0x1CE + 12))

            // Firmware payload written verbatim at 0x8000 and zero-padded to 4K block boundary
            val fwArea = ByteArray((expectedFwBlocks * 4096L).toInt())
            raf.seek(8L * 4096L)
            raf.readFully(fwArea)
            assertArrayEquals(rsrc, fwArea.copyOfRange(0, rsrc.size))
            assertTrue(fwArea.copyOfRange(rsrc.size, fwArea.size).all { it == 0.toByte() })

            // Primary FAT32 VBR
            val fatBase = result.fatStartBlock * 4096L
            val vbr = ByteArray(512)
            raf.seek(fatBase)
            raf.readFully(vbr)
            val vbrBuf = ByteBuffer.wrap(vbr).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0xEB, vbr[0].toInt() and 0xFF)
            assertEquals(0x58, vbr[1].toInt() and 0xFF)
            assertEquals(0x90, vbr[2].toInt() and 0xFF)
            assertEquals(512, vbrBuf.getShort(0x0B).toInt() and 0xFFFF)
            val spc = vbr[0x0D].toInt() and 0xFF
            val rsvd = vbrBuf.getShort(0x0E).toInt() and 0xFFFF
            val numFats = vbr[0x10].toInt() and 0xFF
            assertEquals(32, rsvd)
            assertEquals(2, numFats)
            assertEquals(0, vbrBuf.getShort(0x11).toInt() and 0xFFFF)
            assertEquals(0, vbrBuf.getShort(0x13).toInt() and 0xFFFF)
            assertEquals(0, vbrBuf.getShort(0x16).toInt() and 0xFFFF)
            val totSec32 = vbrBuf.getInt(0x20).toLong() and 0xFFFFFFFFL
            val fatSz32 = vbrBuf.getInt(0x24).toLong() and 0xFFFFFFFFL
            assertEquals(DiskImageBuilder.DEFAULT_FAT_VOLUME_SIZE_BYTES / 512L, totSec32)
            val computedClusters = (totSec32 - rsvd - numFats * fatSz32) / spc
            assertTrue("Expected >= 65525 clusters, got $computedClusters", computedClusters >= 65525)
            assertTrue("FAT too small for cluster count", fatSz32 * 128L >= computedClusters + 2L)
            assertEquals(2, vbrBuf.getInt(0x2C)) // root cluster
            assertEquals(1, vbrBuf.getShort(0x30).toInt() and 0xFFFF) // FSInfo
            assertEquals(6, vbrBuf.getShort(0x32).toInt() and 0xFFFF) // backup boot sector
            assertEquals("FAT", String(vbr, 0x34, 3, Charsets.US_ASCII))
            assertEquals("IPOD       ", String(vbr, 0x47, 11, Charsets.US_ASCII))
            assertEquals("FAT32   ", String(vbr, 0x52, 8, Charsets.US_ASCII))
            assertEquals(0x55, vbr[0x1FE].toInt() and 0xFF)
            assertEquals(0xAA, vbr[0x1FF].toInt() and 0xFF)

            // Backup VBR at sector 6
            val bkVbr = ByteArray(512)
            raf.seek(fatBase + 6L * 512L)
            raf.readFully(bkVbr)
            assertEquals("FAT", String(bkVbr, 0x34, 3, Charsets.US_ASCII))
            assertEquals("IPOD       ", String(bkVbr, 0x47, 11, Charsets.US_ASCII))
            assertEquals("FAT32   ", String(bkVbr, 0x52, 8, Charsets.US_ASCII))
            assertEquals(0x55, bkVbr[0x1FE].toInt() and 0xFF)
            assertEquals(0xAA, bkVbr[0x1FF].toInt() and 0xFF)

            // FSInfo at sector 1 and backup at sector 7
            for (sec in listOf(1L, 7L)) {
                val fsi = ByteArray(512)
                raf.seek(fatBase + sec * 512L)
                raf.readFully(fsi)
                val fsiBuf = ByteBuffer.wrap(fsi).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals("RRaA", String(fsi, 0, 4, Charsets.US_ASCII))
                assertEquals("rrAa", String(fsi, 0x1E4, 4, Charsets.US_ASCII))
                assertEquals((computedClusters - 1).toInt(), fsiBuf.getInt(0x1E8))
                assertEquals(3, fsiBuf.getInt(0x1EC))
                assertEquals(0x00, fsi[0x1FC].toInt() and 0xFF)
                assertEquals(0x00, fsi[0x1FD].toInt() and 0xFF)
                assertEquals(0x55, fsi[0x1FE].toInt() and 0xFF)
                assertEquals(0xAA, fsi[0x1FF].toInt() and 0xFF)
            }

            // FAT1 and FAT2 initial entries
            for (fatIdx in 0..1) {
                val fatHead = ByteArray(12)
                raf.seek(fatBase + (rsvd + fatIdx * fatSz32) * 512L)
                raf.readFully(fatHead)
                val fatBuf = ByteBuffer.wrap(fatHead).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(0x0FFFFFF8, fatBuf.getInt(0))
                assertEquals(0x0FFFFFFF, fatBuf.getInt(4))
                assertEquals(0x0FFFFFFF, fatBuf.getInt(8))
            }

            // Root dir cluster 2 volume label entry
            val rootEntry = ByteArray(32)
            raf.seek(fatBase + (rsvd + numFats * fatSz32) * 512L)
            raf.readFully(rootEntry)
            assertEquals("IPOD       ", String(rootEntry, 0, 11, Charsets.US_ASCII))
            assertEquals(0x08, rootEntry[11].toInt() and 0xFF)
        }
    }

    @Test
    fun rejectsVolumeTooSmallForFat32() {
        val outFile = tempFolder.newFile("tiny.img")
        try {
            DiskImageBuilder.buildFromRsrc(
                rsrcBytes = ByteArray(4096),
                fatVolumeSizeBytes = 1L * 1024L * 1024L,
                outputFile = outFile,
            )
            fail("Expected IllegalArgumentException for volume too small for FAT32")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("65525"))
        }
    }

    @Test
    fun buildFromRsrcFileMatchesInMemoryBuild() {
        val rsrc = ByteArray(150_000) { (it * 13 and 0xFF).toByte() } // spans multiple 64 KiB copy chunks
        val fwFile = tempFolder.newFile("fw.bin").apply { writeBytes(rsrc) }
        val memOut = tempFolder.newFile("mem.img")
        val fileOut = tempFolder.newFile("file.img")
        val fatSize = 36L * 1024L * 1024L

        val memRes = DiskImageBuilder.buildFromRsrc(rsrc, fatSize, memOut)
        val fileRes = DiskImageBuilder.buildFromRsrcFile(fwFile, fatSize, fileOut)

        assertEquals(memRes.totalSizeBytes, fileRes.totalSizeBytes)
        assertEquals(memRes.fwBlocks, fileRes.fwBlocks)
        assertEquals(memRes.fatStartBlock, fileRes.fatStartBlock)
        assertEquals(memRes.clusterCount, fileRes.clusterCount)
        assertEquals(memOut.length(), fileOut.length())

        RandomAccessFile(fileOut, "r").use { raf ->
            val copied = ByteArray(rsrc.size)
            raf.seek(8L * 4096L)
            raf.readFully(copied)
            assertArrayEquals(rsrc, copied)
        }
    }
}
