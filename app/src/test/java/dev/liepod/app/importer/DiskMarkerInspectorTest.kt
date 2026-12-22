package dev.liepod.app.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DiskMarkerInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun prePatchedMkdiskImageReportsPrePatched() {
        val outFile = tempFolder.newFile("patched.img")
        DiskImageBuilder.buildFromRsrc(
            rsrcBytes = ByteArray(4096),
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
            outputFile = outFile,
        )

        val status = DiskMarkerInspector.inspect(outFile)

        assertTrue(status.isValidMbr4k)
        assertTrue(status.hasFatMarkerPrimary)
        assertTrue(status.hasFatMarkerBackup)
        assertEquals(0, status.nonZeroHash58Count)
        assertTrue(
            "Expected pre-patched status label, got: ${status.statusLabel}",
            status.statusLabel.contains("pre-patched", ignoreCase = true),
        )
    }

    @Test
    fun fat32TreeCountsOnlyItunesDbAndCdbHeadersAndIgnoresUnrelatedFiles() {
        val diskFile = tempFolder.newFile("real_ipod.img")
        val fwStart = 8L
        val fwBlocks = 1L
        val fatStart = fwStart + fwBlocks
        val fatBlocks = 32L
        val fatBase = (fatStart * 4096L).toInt()
        val bps = 512
        val spc = 1
        val rsvd = 16
        val nfats = 2
        val fatsz32 = 2
        val fatOff = fatBase + rsvd * bps
        val dataOff = fatOff + nfats * fatsz32 * bps
        val image = ByteArray((fatStart + fatBlocks).toInt() * 4096)

        // Valid 4K-unit MBR
        val mbrBuf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
        image[0x1BE + 4] = 0x00
        mbrBuf.putInt(0x1BE + 8, fwStart.toInt())
        mbrBuf.putInt(0x1BE + 12, fwBlocks.toInt())
        image[0x1CE + 4] = 0x0B
        mbrBuf.putInt(0x1CE + 8, fatStart.toInt())
        mbrBuf.putInt(0x1CE + 12, fatBlocks.toInt())
        image[0x1FE] = 0x55
        image[0x1FF] = 0xAA.toByte()

        // Unpatched primary & backup VBR (valid 0x55AA, NO "FAT" at +0x34)
        val vbrBuf = ByteBuffer.wrap(image, fatBase, 512).slice().order(ByteOrder.LITTLE_ENDIAN)
        vbrBuf.putShort(0x0B, bps.toShort())
        image[fatBase + 0x0D] = spc.toByte()
        vbrBuf.putShort(0x0E, rsvd.toShort())
        image[fatBase + 0x10] = nfats.toByte()
        vbrBuf.putShort(0x11, 0)
        vbrBuf.putShort(0x16, 0)
        vbrBuf.putInt(0x24, fatsz32)
        vbrBuf.putInt(0x2C, 2)
        vbrBuf.putShort(0x32, 6)
        image[fatBase + 0x1FE] = 0x55
        image[fatBase + 0x1FF] = 0xAA.toByte()
        System.arraycopy(image, fatBase, image, fatBase + 6 * 512, 512)

        fun setFat(cluster: Int, value: Int) {
            ByteBuffer.wrap(image, fatOff + cluster * 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
        }

        fun clusOff(cluster: Int): Int = dataOff + (cluster - 2) * bps * spc

        setFat(0, 0x0FFF_FFF8)
        setFat(1, 0x0FFF_FFFF)
        // Root 2 -> 3 (multi-cluster), Music 4 -> song 5, iPod_Control 6, iTunes 7 -> 8,
        // iTunesDB 9 -> 11 (fragmented!), iTunesPrefs 10, iTunesCDB 12.
        setFat(2, 3)
        setFat(3, 0x0FFF_FFF8)
        setFat(4, 0x0FFF_FFF8)
        setFat(5, 0x0FFF_FFF8)
        setFat(6, 0x0FFF_FFF8)
        setFat(7, 8)
        setFat(8, 0x0FFF_FFF8)
        setFat(9, 11)
        setFat(11, 0x0FFF_FFF8)
        setFat(10, 0x0FFF_FFF8)
        setFat(12, 0x0FFF_FFF8)

        // Root cluster 2: volume label + Music dir + deleted padding.
        var off = clusOff(2)
        off = writeShortEntry(image, off, "IPOD       ", 0x08, 0, 0)
        off = writeShortEntry(image, off, "MUSIC      ", 0x10, 4, 0)
        while (off < clusOff(2) + 512) {
            image[off] = 0xE5.toByte()
            off += 32
        }
        // Root cluster 3: LFN iPod_Control -> 6.
        off = clusOff(3)
        off = writeLfnEntry(image, off, "iPod_Control", "IPOD_C~1   ")
        writeShortEntry(image, off, "IPOD_C~1   ", 0x10, 6, 0)

        // /Music/song.mp3 -> 5 with valid-looking mhbd (MUST NOT be counted).
        writeShortEntry(image, clusOff(4), "SONG    MP3", 0x20, 5, 256)
        writeBytes(image, clusOff(5), buildMhbd(hdrLen = 0x68, hash58Byte = 0xBB))

        // /iPod_Control -> iTunes (7)
        writeShortEntry(image, clusOff(6), "ITUNES     ", 0x10, 7, 0)

        // /iPod_Control/iTunes cluster 7: iTunesPrefs (short alias ITUNES~1, MUST NOT match!).
        off = clusOff(7)
        off = writeLfnEntry(image, off, "iTunesPrefs", "ITUNES~1   ")
        off = writeShortEntry(image, off, "ITUNES~1   ", 0x20, 10, 256)
        while (off < clusOff(7) + 512) {
            image[off] = 0xE5.toByte()
            off += 32
        }
        writeBytes(image, clusOff(10), buildMhbd(hdrLen = 0x68, hash58Byte = 0xCC))

        // /iPod_Control/iTunes cluster 8: iTunesDB (9 -> 11) and iTunesCDB (12).
        off = clusOff(8)
        off = writeLfnEntry(image, off, "iTunesDB", "ITUNESDB   ")
        off = writeShortEntry(image, off, "ITUNESDB   ", 0x20, 9, 1024)
        off = writeLfnEntry(image, off, "iTunesCDB", "ITUNES~2   ")
        writeShortEntry(image, off, "ITUNES~2   ", 0x20, 12, 256)

        // iTunesDB cluster 9: real mhbd #1, fake mhbd (bad hdrlen), and real mhbd #2 split across 9 -> 11!
        writeBytes(image, clusOff(9), buildMhbd(hdrLen = 0xF4, hash58Byte = 0x7E))
        writeBytes(image, clusOff(9) + 256, buildMhbd(hdrLen = 0x12345678, hash58Byte = 0xFF))
        val split = buildMhbd(hdrLen = 0x100, hash58Byte = 0x33)
        System.arraycopy(split, 0, image, clusOff(9) + 512 - 0x5E, 0x5E)
        System.arraycopy(split, 0x5E, image, clusOff(11), 0x6C - 0x5E)

        // iTunesCDB cluster 12: zero hash58 (MUST NOT be counted).
        writeBytes(image, clusOff(12), buildMhbd(hdrLen = 0x6C, hash58Byte = 0x00))

        diskFile.writeBytes(image)
        val status = DiskMarkerInspector.inspect(diskFile)

        assertTrue(status.isValidMbr4k)
        assertFalse(status.hasFatMarkerPrimary)
        assertFalse(status.hasFatMarkerBackup)
        assertEquals(2, status.nonZeroHash58Count)
    }

    @Test
    fun cyclicFatChainTerminatesCleanly() {
        val diskFile = tempFolder.newFile("cyclic.img")
        val fatStart = 9L
        val fatBlocks = 24L
        val fatBase = (fatStart * 4096L).toInt()
        val bps = 512
        val rsvd = 16
        val fatOff = fatBase + rsvd * bps
        val dataOff = fatOff + 2 * 2 * bps
        val image = ByteArray((fatStart + fatBlocks).toInt() * 4096)

        val mbrBuf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN)
        image[0x1BE + 4] = 0x0B
        mbrBuf.putInt(0x1BE + 8, fatStart.toInt())
        mbrBuf.putInt(0x1BE + 12, fatBlocks.toInt())
        image[0x1FE] = 0x55
        image[0x1FF] = 0xAA.toByte()

        val vbrBuf = ByteBuffer.wrap(image, fatBase, 512).slice().order(ByteOrder.LITTLE_ENDIAN)
        vbrBuf.putShort(0x0B, bps.toShort())
        image[fatBase + 0x0D] = 1
        vbrBuf.putShort(0x0E, rsvd.toShort())
        image[fatBase + 0x10] = 2
        vbrBuf.putShort(0x11, 0)
        vbrBuf.putShort(0x16, 0)
        vbrBuf.putInt(0x24, 2)
        vbrBuf.putInt(0x2C, 2)
        vbrBuf.putShort(0x32, 6)
        image[fatBase + 0x1FE] = 0x55
        image[fatBase + 0x1FF] = 0xAA.toByte()
        System.arraycopy(image, fatBase, image, fatBase + 6 * 512, 512)

        fun setFat(cluster: Int, value: Int) {
            ByteBuffer.wrap(image, fatOff + cluster * 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
        }

        fun clusOff(cluster: Int): Int = dataOff + (cluster - 2) * bps

        // Cycles in root dir (2->3->2), iPod_Control (4->4), and iTunesDB (6->7->6).
        setFat(0, 0x0FFF_FFF8)
        setFat(1, 0x0FFF_FFFF)
        setFat(2, 3)
        setFat(3, 2)
        setFat(4, 4)
        setFat(5, 0x0FFF_FFF8)
        setFat(6, 7)
        setFat(7, 6)

        var off = writeShortEntry(image, clusOff(2), "IPOD_C~1   ", 0x10, 4, 0)
        while (off < clusOff(2) + 512) {
            image[off] = 0xE5.toByte()
            off += 32
        }
        off = clusOff(3)
        while (off < clusOff(3) + 512) {
            image[off] = 0xE5.toByte()
            off += 32
        }
        off = writeShortEntry(image, clusOff(4), "ITUNES     ", 0x10, 5, 0)
        while (off < clusOff(4) + 512) {
            image[off] = 0xE5.toByte()
            off += 32
        }
        writeShortEntry(image, clusOff(5), "ITUNESDB   ", 0x20, 6, 4096)
        writeBytes(image, clusOff(6), buildMhbd(hdrLen = 0x68, hash58Byte = 0x42))

        diskFile.writeBytes(image)
        val status = DiskMarkerInspector.inspect(diskFile)

        assertTrue(status.isValidMbr4k)
        assertEquals(1, status.nonZeroHash58Count)
    }

    @Test
    fun backupVbrMissing55AaSignatureIsNotAcceptedAsPatched() {
        val outFile = tempFolder.newFile("bad_bk_sig.img")
        val build = DiskImageBuilder.buildFromRsrc(
            rsrcBytes = ByteArray(4096),
            fatVolumeSizeBytes = 36L * 1024L * 1024L,
            outputFile = outFile,
        )

        RandomAccessFile(outFile, "rw").use { raf ->
            raf.seek(build.fatStartBlock * 4096L + 6L * 512L + 0x1FE)
            raf.write(byteArrayOf(0x00, 0x00))
        }

        val status = DiskMarkerInspector.inspect(outFile)
        assertTrue(status.isValidMbr4k)
        assertTrue(status.hasFatMarkerPrimary)
        assertFalse(status.hasFatMarkerBackup)
    }

    @Test
    fun invalidMbrReportsInvalid() {
        val badFile = tempFolder.newFile("bad.img")
        badFile.writeBytes(ByteArray(8192))

        val status = DiskMarkerInspector.inspect(badFile)
        assertFalse(status.isValidMbr4k)
        assertFalse(status.hasFatMarkerPrimary)
        assertFalse(status.hasFatMarkerBackup)
        assertEquals(0, status.nonZeroHash58Count)
    }

    private fun writeBytes(dst: ByteArray, off: Int, src: ByteArray) {
        System.arraycopy(src, 0, dst, off, src.size)
    }

    private fun writeShortEntry(
        dst: ByteArray,
        off: Int,
        short11: String,
        attr: Int,
        firstCluster: Int,
        fileSize: Int,
    ): Int {
        val nameBytes = short11.toByteArray(Charsets.US_ASCII)
        System.arraycopy(nameBytes, 0, dst, off, 11)
        dst[off + 11] = attr.toByte()
        val buf = ByteBuffer.wrap(dst, off, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(20, (firstCluster ushr 16).toShort())
        buf.putShort(26, (firstCluster and 0xFFFF).toShort())
        buf.putInt(28, fileSize)
        return off + 32
    }

    private fun writeLfnEntry(dst: ByteArray, off: Int, longName: String, short11: String): Int {
        val shortBytes = short11.toByteArray(Charsets.US_ASCII)
        var cksum = 0
        for (i in 0 until 11) {
            val b = shortBytes[i].toInt() and 0xFF
            cksum = ((if ((cksum and 1) != 0) 0x80 else 0) + (cksum ushr 1) + b) and 0xFF
        }
        val offsets = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)
        val nEnts = (longName.length + 12) / 13
        var curOff = off
        for (seq in nEnts downTo 1) {
            dst[curOff] = (seq or if (seq == nEnts) 0x40 else 0).toByte()
            dst[curOff + 11] = 0x0F
            dst[curOff + 12] = 0x00
            dst[curOff + 13] = cksum.toByte()
            val buf = ByteBuffer.wrap(dst, curOff, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(26, 0)
            val base = (seq - 1) * 13
            for (k in 0 until 13) {
                val idx = base + k
                val ch = when {
                    idx < longName.length -> longName[idx].code
                    idx == longName.length -> 0x0000
                    else -> 0xFFFF
                }
                buf.putShort(offsets[k], ch.toShort())
            }
            curOff += 32
        }
        return curOff
    }

    private fun buildMhbd(hdrLen: Int, hash58Byte: Int): ByteArray {
        val block = ByteArray(0x6C)
        val buf = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        System.arraycopy("mhbd".toByteArray(Charsets.US_ASCII), 0, block, 0, 4)
        buf.putInt(4, hdrLen)
        for (i in 0x58 until 0x6C) {
            block[i] = hash58Byte.toByte()
        }
        return block
    }
}
