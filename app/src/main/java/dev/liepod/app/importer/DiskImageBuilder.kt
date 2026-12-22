package dev.liepod.app.importer

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

data class DiskBuildResult(
    val outputFile: File,
    val totalSizeBytes: Long,
    val fwStartBlock: Int,
    val fwBlocks: Long,
    val fatStartBlock: Long,
    val fatBlocks: Long,
    val fatVolumeSizeBytes: Long,
    val sectorsPerCluster: Int,
    val sectorsPerFat: Int,
    val clusterCount: Int,
)

/**
 * Pure-Kotlin port of `tools/ipod_classic/mkdisk6g4k.py` with a built-in spec-compliant
 * FAT32 formatter so Android devices can build `base_disk.img` without `mkfs.vfat`.
 *
 * Partition 0 (type `0x00`, starting at 4 KiB block 8 / byte `0x8000`) stores the
 * firmware partition payload padded to 4096-byte device blocks (when booting QEMU
 * retailOS from an `.ipsw`, pass the full `Firmware-XX` `]ih[` container bytes).
 * Partition 1 (type `0x0B`) stores an empty FAT32 volume labeled `"IPOD"` with the
 * `"FAT"` marker written at `BPB_Reserved` (`+0x34`) in both primary and backup VBRs.
 */
object DiskImageBuilder {

    const val BLOCK_SIZE = 4096
    const val SECTOR_SIZE = 512
    const val FW_START_BLOCK = 8
    const val DEFAULT_FAT_VOLUME_SIZE_BYTES = 64L * 1024L * 1024L
    const val DEFAULT_VOLUME_LABEL = "IPOD"

    private const val FAT_RESERVED_SECTORS = 32
    private const val FAT_NUM_FATS = 2
    private const val FAT_FSINFO_SECTOR = 1
    private const val FAT_BACKUP_BOOT_SECTOR = 6
    private const val FAT_BACKUP_FSINFO_SECTOR = 7
    private const val FAT_ROOT_CLUSTER = 2
    private const val MIN_FAT32_CLUSTERS = 65_525L
    private const val MAX_FAT32_CLUSTERS = 0x0FFF_FFF5L
    private const val VOLUME_ID = 0x49504F44 // "IPOD"
    private const val ZERO_CHUNK_BYTES = 1024 * 1024
    private const val COPY_CHUNK_BYTES = 64 * 1024

    private data class Fat32Geometry(
        val alignedVolumeBytes: Long,
        val totalSectors: Long,
        val sectorsPerCluster: Int,
        val sectorsPerFat: Long,
        val clusterCount: Long,
    )

    fun buildFromRsrc(
        rsrcBytes: ByteArray,
        fatVolumeSizeBytes: Long = DEFAULT_FAT_VOLUME_SIZE_BYTES,
        outputFile: File,
    ): DiskBuildResult {
        return buildDisk(
            fwSizeBytes = rsrcBytes.size.toLong(),
            fatVolumeSizeBytes = fatVolumeSizeBytes,
            outputFile = outputFile,
            writeFirmware = { out -> out.write(rsrcBytes) },
        )
    }

    /**
     * Streaming variant of [buildFromRsrc] that copies [firmwareFile] into partition 0 in
     * fixed 64 KiB chunks, avoiding large heap allocations for real ~80–90+ MiB firmware images.
     */
    fun buildFromRsrcFile(
        firmwareFile: File,
        fatVolumeSizeBytes: Long = DEFAULT_FAT_VOLUME_SIZE_BYTES,
        outputFile: File,
    ): DiskBuildResult {
        require(firmwareFile.exists() && firmwareFile.isFile) {
            "Firmware file does not exist: $firmwareFile"
        }
        val fwSizeBytes = firmwareFile.length()
        return buildDisk(
            fwSizeBytes = fwSizeBytes,
            fatVolumeSizeBytes = fatVolumeSizeBytes,
            outputFile = outputFile,
            writeFirmware = { out ->
                val buf = ByteArray(COPY_CHUNK_BYTES)
                var copied = 0L
                FileInputStream(firmwareFile).use { fis ->
                    while (true) {
                        val n = fis.read(buf)
                        if (n < 0) break
                        copied += n.toLong()
                        if (copied > fwSizeBytes) {
                            throw IOException("Firmware file grew while reading: $firmwareFile")
                        }
                        out.write(buf, 0, n)
                    }
                }
                if (copied != fwSizeBytes) {
                    throw IOException("Firmware file truncated while reading: expected $fwSizeBytes bytes, read $copied")
                }
            },
        )
    }

    private fun buildDisk(
        fwSizeBytes: Long,
        fatVolumeSizeBytes: Long,
        outputFile: File,
        writeFirmware: (OutputStream) -> Unit,
    ): DiskBuildResult {
        val geometry = computeFat32Geometry(fatVolumeSizeBytes)
        val fwBlocks = (fwSizeBytes + (BLOCK_SIZE - 1L)) / BLOCK_SIZE.toLong()
        val fwPaddedBytes = fwBlocks * BLOCK_SIZE.toLong()
        val fatStartBlock = FW_START_BLOCK.toLong() + fwBlocks
        val fatBlocks = geometry.alignedVolumeBytes / BLOCK_SIZE.toLong()

        require(fwBlocks <= 0xFFFF_FFFFL && fatStartBlock <= 0xFFFF_FFFFL && fatBlocks <= 0xFFFF_FFFFL) {
            "Partition geometry exceeds MBR 32-bit block count"
        }

        val mbr = buildMbr(
            fwStart = FW_START_BLOCK.toLong(),
            fwBlocks = fwBlocks,
            fatStart = fatStartBlock,
            fatBlocks = fatBlocks,
        )
        val vbr = buildFat32BootSector(geometry)
        val fsInfo = buildFsInfoSector(geometry.clusterCount)
        val fatStartSector = buildFatInitialSector()
        val rootDirSector = buildRootDirSector()

        outputFile.parentFile?.mkdirs()
        val zeroChunk = ByteArray(ZERO_CHUNK_BYTES)

        FileOutputStream(outputFile).use { fos ->
            BufferedOutputStream(fos, 256 * 1024).use { out ->
                // Block 0: 4 KiB-unit MBR
                out.write(mbr)

                // Blocks 1..7: zero padding before fw_start (block 8 = 0x8000)
                writeZeros(out, zeroChunk, (FW_START_BLOCK - 1L) * BLOCK_SIZE.toLong())

                // Partition 0: firmware partition image padded to 4 KiB boundary
                writeFirmware(out)
                writeZeros(out, zeroChunk, fwPaddedBytes - fwSizeBytes)

                // Partition 1: FAT32 volume
                // Sectors 0..7 (boot, FSInfo, zero padding, backup boot, backup FSInfo)
                out.write(vbr)
                out.write(fsInfo)
                writeZeros(out, zeroChunk, (FAT_BACKUP_BOOT_SECTOR - 2L) * SECTOR_SIZE.toLong())
                out.write(vbr)
                out.write(fsInfo)

                // Remaining reserved sectors (8..31)
                val remainingReserved = FAT_RESERVED_SECTORS - (FAT_BACKUP_FSINFO_SECTOR + 1)
                writeZeros(out, zeroChunk, remainingReserved.toLong() * SECTOR_SIZE.toLong())

                // FAT1 and FAT2
                val fatTailBytes = (geometry.sectorsPerFat - 1L) * SECTOR_SIZE.toLong()
                repeat(FAT_NUM_FATS) {
                    out.write(fatStartSector)
                    writeZeros(out, zeroChunk, fatTailBytes)
                }

                // Data region: root directory cluster 2 (first sector holds volume label entry)
                val dataSectors = geometry.totalSectors -
                    FAT_RESERVED_SECTORS.toLong() -
                    FAT_NUM_FATS.toLong() * geometry.sectorsPerFat
                out.write(rootDirSector)
                writeZeros(out, zeroChunk, (dataSectors - 1L) * SECTOR_SIZE.toLong())

                out.flush()
                fos.fd.sync()
            }
        }

        val totalSizeBytes = (fatStartBlock + fatBlocks) * BLOCK_SIZE.toLong()
        return DiskBuildResult(
            outputFile = outputFile,
            totalSizeBytes = totalSizeBytes,
            fwStartBlock = FW_START_BLOCK,
            fwBlocks = fwBlocks,
            fatStartBlock = fatStartBlock,
            fatBlocks = fatBlocks,
            fatVolumeSizeBytes = geometry.alignedVolumeBytes,
            sectorsPerCluster = geometry.sectorsPerCluster,
            sectorsPerFat = geometry.sectorsPerFat.toInt(),
            clusterCount = geometry.clusterCount.toInt(),
        )
    }

    private fun computeFat32Geometry(requestedSizeBytes: Long): Fat32Geometry {
        require(requestedSizeBytes > 0L) {
            "FAT32 volume size must be positive (got $requestedSizeBytes)"
        }
        val alignedBytes = ((requestedSizeBytes + (BLOCK_SIZE - 1L)) / BLOCK_SIZE.toLong()) * BLOCK_SIZE.toLong()
        val totalSectors = alignedBytes / SECTOR_SIZE.toLong()
        require(totalSectors <= 0xFFFF_FFFFL) {
            "FAT32 volume exceeds 32-bit sector count ($totalSectors sectors)"
        }

        // Prefer larger clusters on big volumes while strictly satisfying FAT32 >= 65,525 clusters.
        val spcCandidates = intArrayOf(64, 32, 16, 8, 4, 2, 1)
        for (spc in spcCandidates) {
            val fatSz = findMinimumFatSize(totalSectors, spc) ?: continue
            val dataSectors = totalSectors - FAT_RESERVED_SECTORS.toLong() - FAT_NUM_FATS.toLong() * fatSz
            val clusters = dataSectors / spc.toLong()
            if (clusters in MIN_FAT32_CLUSTERS..MAX_FAT32_CLUSTERS) {
                return Fat32Geometry(
                    alignedVolumeBytes = alignedBytes,
                    totalSectors = totalSectors,
                    sectorsPerCluster = spc,
                    sectorsPerFat = fatSz,
                    clusterCount = clusters,
                )
            }
        }

        val maxPossible = (totalSectors - FAT_RESERVED_SECTORS.toLong()).coerceAtLeast(0L)
        throw IllegalArgumentException(
            "FAT32 volume too small: need at least $MIN_FAT32_CLUSTERS clusters " +
                "(requested $requestedSizeBytes bytes / ~$maxPossible usable sectors; use >= 34 MiB).",
        )
    }

    private fun findMinimumFatSize(totalSectors: Long, spc: Int): Long? {
        val usable = totalSectors - FAT_RESERVED_SECTORS.toLong()
        val maxFatSz = (usable - 1L) / FAT_NUM_FATS.toLong()
        if (maxFatSz < 1L) return null

        var lo = 1L
        var hi = maxFatSz
        var best: Long? = null
        while (lo <= hi) {
            val mid = lo + (hi - lo) / 2L
            val dataSectors = usable - FAT_NUM_FATS.toLong() * mid
            if (dataSectors <= 0L) {
                hi = mid - 1L
                continue
            }
            val clusters = dataSectors / spc.toLong()
            val neededFatSectors = ((clusters + 2L) * 4L + (SECTOR_SIZE - 1L)) / SECTOR_SIZE.toLong()
            if (mid >= neededFatSectors) {
                best = mid
                hi = mid - 1L
            } else {
                lo = mid + 1L
            }
        }
        return best
    }

    private fun buildMbr(
        fwStart: Long,
        fwBlocks: Long,
        fatStart: Long,
        fatBlocks: Long,
    ): ByteArray {
        val mbr = ByteArray(BLOCK_SIZE)
        writeMbrEntry(mbr, index = 0, ptype = 0x00, lba = fwStart, count = fwBlocks)
        writeMbrEntry(mbr, index = 1, ptype = 0x0B, lba = fatStart, count = fatBlocks)
        mbr[0x1FE] = 0x55
        mbr[0x1FF] = 0xAA.toByte()
        return mbr
    }

    private fun writeMbrEntry(mbr: ByteArray, index: Int, ptype: Int, lba: Long, count: Long) {
        val off = 0x1BE + 16 * index
        mbr[off + 4] = ptype.toByte()
        writeU32Le(mbr, off + 8, lba)
        writeU32Le(mbr, off + 12, count)
    }

    private fun buildFat32BootSector(geom: Fat32Geometry): ByteArray {
        val vbr = ByteArray(SECTOR_SIZE)
        vbr[0x00] = 0xEB.toByte()
        vbr[0x01] = 0x58
        vbr[0x02] = 0x90.toByte()
        writeAscii(vbr, 0x03, "MSDOS5.0")
        writeU16Le(vbr, 0x0B, SECTOR_SIZE)
        vbr[0x0D] = geom.sectorsPerCluster.toByte()
        writeU16Le(vbr, 0x0E, FAT_RESERVED_SECTORS)
        vbr[0x10] = FAT_NUM_FATS.toByte()
        writeU16Le(vbr, 0x11, 0) // BPB_RootEntCnt = 0 on FAT32
        writeU16Le(vbr, 0x13, 0) // BPB_TotSec16 = 0 on FAT32
        vbr[0x15] = 0xF8.toByte() // Fixed disk media
        writeU16Le(vbr, 0x16, 0) // BPB_FATSz16 = 0 on FAT32
        writeU16Le(vbr, 0x18, 63) // BPB_SecPerTrk
        writeU16Le(vbr, 0x1A, 255) // BPB_NumHeads
        writeU32Le(vbr, 0x1C, 0) // BPB_HiddSec
        writeU32Le(vbr, 0x20, geom.totalSectors)
        writeU32Le(vbr, 0x24, geom.sectorsPerFat)
        writeU16Le(vbr, 0x28, 0) // BPB_ExtFlags
        writeU16Le(vbr, 0x2A, 0) // BPB_FSVer
        writeU32Le(vbr, 0x2C, FAT_ROOT_CLUSTER.toLong())
        writeU16Le(vbr, 0x30, FAT_FSINFO_SECTOR)
        writeU16Le(vbr, 0x32, FAT_BACKUP_BOOT_SECTOR)
        // retailOS volume classifier marker at BPB_Reserved (+0x34)
        writeAscii(vbr, 0x34, "FAT")
        vbr[0x40] = 0x80.toByte() // BS_DrvNum
        vbr[0x41] = 0x00 // BS_Reserved1
        vbr[0x42] = 0x29 // BS_BootSig
        writeU32Le(vbr, 0x43, VOLUME_ID.toLong())
        writeAscii(vbr, 0x47, formatVolumeLabel(DEFAULT_VOLUME_LABEL))
        writeAscii(vbr, 0x52, "FAT32   ")
        vbr[0x1FE] = 0x55
        vbr[0x1FF] = 0xAA.toByte()
        return vbr
    }

    private fun buildFsInfoSector(clusterCount: Long): ByteArray {
        val fsi = ByteArray(SECTOR_SIZE)
        writeAscii(fsi, 0x000, "RRaA")
        writeAscii(fsi, 0x1E4, "rrAa")
        // Cluster 2 is already allocated for the root directory.
        writeU32Le(fsi, 0x1E8, clusterCount - 1L)
        writeU32Le(fsi, 0x1EC, 3L)
        fsi[0x1FC] = 0x00
        fsi[0x1FD] = 0x00
        fsi[0x1FE] = 0x55
        fsi[0x1FF] = 0xAA.toByte()
        return fsi
    }

    private fun buildFatInitialSector(): ByteArray {
        val sec = ByteArray(SECTOR_SIZE)
        writeU32Le(sec, 0, 0x0FFF_FFF8L) // Media descriptor entry
        writeU32Le(sec, 4, 0x0FFF_FFFFL) // End-of-chain / clean shutdown marker
        writeU32Le(sec, 8, 0x0FFF_FFFFL) // Root directory cluster 2 EOC
        return sec
    }

    private fun buildRootDirSector(): ByteArray {
        val sec = ByteArray(SECTOR_SIZE)
        writeAscii(sec, 0, formatVolumeLabel(DEFAULT_VOLUME_LABEL))
        sec[11] = 0x08 // ATTR_VOLUME_ID
        return sec
    }

    private fun formatVolumeLabel(label: String): String {
        val upper = label.uppercase(java.util.Locale.US)
        return if (upper.length >= 11) upper.substring(0, 11) else upper.padEnd(11, ' ')
    }

    private fun writeZeros(out: OutputStream, zeroChunk: ByteArray, byteCount: Long) {
        var remaining = byteCount
        while (remaining > 0L) {
            val toWrite = minOf(remaining, zeroChunk.size.toLong()).toInt()
            out.write(zeroChunk, 0, toWrite)
            remaining -= toWrite.toLong()
        }
    }

    private fun writeAscii(dst: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, dst, offset, bytes.size)
    }

    private fun writeU16Le(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeU32Le(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value and 0xFFL).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
