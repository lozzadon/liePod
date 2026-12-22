package dev.liepod.app.importer

import java.io.File
import java.io.RandomAccessFile

data class DiskMarkerStatus(
    val isValidMbr4k: Boolean,
    val hasFatMarkerPrimary: Boolean,
    val hasFatMarkerBackup: Boolean,
    val nonZeroHash58Count: Int,
    val statusLabel: String,
)

/**
 * Read-only inspector for iPod Classic 6G 4 KiB-unit disk images.
 * Mirrors the exact checks in `mkdisk6g4k.py` and `native/backend-qemu/fat_patch.c`:
 * - 4 KiB-unit MBR signature (`0x55AA`) and FAT32 partition (`0x0B` or `0x0C`)
 * - Primary and backup VBR `0x55AA` signature plus `"FAT"` marker at `BPB_Reserved` (`+0x34`)
 * - Walks the FAT32 directory tree (`iPod_Control/iTunes/iTunesDB*`, `iTunesCDB*`) to count
 *   real `mhbd` headers (`0x40 <= hdrlen <= 0x400`) with non-zero `hash58` (`+0x58`, 20 bytes)
 */
object DiskMarkerInspector {

    private const val DEV_BLOCK_SIZE = 4096L
    private const val SECTOR_SIZE = 512
    private const val VBR_MARKER_OFF = 0x34
    private const val DIR_ENTRY_SIZE = 32
    private const val MHBD_SIZE = 0x6C
    private const val MHBD_OVERLAP = MHBD_SIZE - 1
    private const val HASH58_OFF = 0x58
    private const val HASH58_LEN = 20
    private const val FAT32_EOC = 0x0FFF_FFF8L
    private const val FAT32_BAD = 0x0FFF_FFF7L
    private const val FAT32_MASK = 0x0FFF_FFFFL
    private const val MAX_DIR_CLUSTERS = 4096
    private const val MAX_FILE_CLUSTERS = 65536
    private const val MAX_MATCHES = 64
    private const val MAX_ITUNESDB_BYTES = 256L * 1024L * 1024L

    private val LFN_OFFSETS = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)

    fun inspect(diskFile: File): DiskMarkerStatus {
        if (!diskFile.exists() || !diskFile.isFile || diskFile.length() < DEV_BLOCK_SIZE) {
            return DiskMarkerStatus(
                isValidMbr4k = false,
                hasFatMarkerPrimary = false,
                hasFatMarkerBackup = false,
                nonZeroHash58Count = 0,
                statusLabel = "Invalid or missing disk image",
            )
        }

        val diskSize = diskFile.length()
        RandomAccessFile(diskFile, "r").use { raf ->
            val mbr = ByteArray(SECTOR_SIZE)
            raf.seek(0L)
            raf.readFully(mbr)

            val part = findFat32Partition(mbr, diskSize)
                ?: return DiskMarkerStatus(
                    isValidMbr4k = false,
                    hasFatMarkerPrimary = false,
                    hasFatMarkerBackup = false,
                    nonZeroHash58Count = 0,
                    statusLabel = "Invalid 4K MBR / missing FAT32 partition",
                )

            if (part.length < SECTOR_SIZE.toLong()) {
                return DiskMarkerStatus(
                    isValidMbr4k = false,
                    hasFatMarkerPrimary = false,
                    hasFatMarkerBackup = false,
                    nonZeroHash58Count = 0,
                    statusLabel = "FAT32 partition smaller than one sector",
                )
            }

            val vbr = ByteArray(SECTOR_SIZE)
            raf.seek(part.offset)
            raf.readFully(vbr)

            if (!hasBootSig(vbr)) {
                return DiskMarkerStatus(
                    isValidMbr4k = false,
                    hasFatMarkerPrimary = false,
                    hasFatMarkerBackup = false,
                    nonZeroHash58Count = 0,
                    statusLabel = "Invalid FAT32 primary boot sector signature",
                )
            }

            val hasPrimary = hasFatMarker(vbr)
            val bpsRaw = readU16Le(vbr, 0x0B)
            val bps = if (bpsRaw == 0) SECTOR_SIZE else bpsRaw
            var hasBackup = false
            if (bps in 512..4096 && isPowerOfTwo(bps)) {
                val bk = readU16Le(vbr, 0x32)
                if (bk != 0) {
                    val bkOff = bk.toLong() * bps.toLong()
                    if (bkOff <= part.length && SECTOR_SIZE.toLong() <= part.length - bkOff) {
                        val bkVbr = ByteArray(SECTOR_SIZE)
                        raf.seek(part.offset + bkOff)
                        raf.readFully(bkVbr)
                        hasBackup = hasBootSig(bkVbr) && hasFatMarker(bkVbr)
                    }
                }
            }

            val bpb = parseFat32Bpb(vbr, part.offset, part.length)
            val nonZeroHash58Count = if (bpb != null) countItunesDbHash58(raf, bpb) else 0
            val statusLabel = if (hasPrimary && hasBackup && nonZeroHash58Count == 0) {
                "mkdisk6g4k / pre-patched"
            } else {
                "real-iPod / needs overlay patch"
            }

            return DiskMarkerStatus(
                isValidMbr4k = true,
                hasFatMarkerPrimary = hasPrimary,
                hasFatMarkerBackup = hasBackup,
                nonZeroHash58Count = nonZeroHash58Count,
                statusLabel = statusLabel,
            )
        }
    }

    private data class PartitionSlice(val offset: Long, val length: Long)

    private data class Fat32Bpb(
        val partOff: Long,
        val partLen: Long,
        val clusterSize: Int,
        val fatOff: Long,
        val dataOff: Long,
        val maxClustersInFat: Long,
        val dataClusters: Long,
        val rootCluster: Long,
    ) {
        fun isValidCluster(cluster: Long): Boolean =
            cluster >= 2L && cluster < maxClustersInFat && (cluster - 2L) < dataClusters

        fun clusterOffset(cluster: Long): Long =
            partOff + dataOff + (cluster - 2L) * clusterSize.toLong()
    }

    private data class DirEntryMatch(val firstCluster: Long, val fileSize: Long)

    private class LfnAccumulator {
        var valid = false
        var expectedSeq = 0
        var maxSeq = 0
        var checksum = 0
        val chars = IntArray(260)

        fun reset() {
            valid = false
            expectedSeq = 0
            maxSeq = 0
            checksum = 0
        }

        fun feed(buf: ByteArray, off: Int) {
            val ord = buf[off].toInt() and 0xFF
            val isLast = (ord and 0x40) != 0
            val seq = ord and 0x1F
            if (seq !in 1..20 || buf[off + 12].toInt() != 0 || readU16Le(buf, off + 26) != 0) {
                reset()
                return
            }
            val cksum = buf[off + 13].toInt() and 0xFF
            if (isLast) {
                chars.fill(0)
                valid = true
                expectedSeq = seq
                maxSeq = seq
                checksum = cksum
            } else if (!valid || seq != expectedSeq || cksum != checksum) {
                reset()
                return
            }
            val base = (seq - 1) * 13
            for (i in 0 until 13) {
                chars[base + i] = readU16Le(buf, off + LFN_OFFSETS[i])
            }
            expectedSeq = seq - 1
        }

        fun matchesEntry(buf: ByteArray, off: Int): Boolean =
            valid && expectedSeq == 0 && checksum == lfnChecksum(buf, off)

        fun toAscii(): String {
            val limit = minOf(maxSeq * 13, chars.size)
            val sb = StringBuilder(limit)
            for (i in 0 until limit) {
                val ch = chars[i]
                if (ch == 0x0000 || ch == 0xFFFF) break
                sb.append(if (ch < 0x80) ch.toChar() else '?')
            }
            return sb.toString()
        }
    }

    private fun findFat32Partition(mbr: ByteArray, diskSize: Long): PartitionSlice? {
        if (!hasBootSig(mbr)) return null
        for (i in 0 until 4) {
            val ent = 0x1BE + 16 * i
            val ptype = mbr[ent + 4].toInt() and 0xFF
            if (ptype != 0x0B && ptype != 0x0C) continue
            val lba = readU32Le(mbr, ent + 8)
            val cnt = readU32Le(mbr, ent + 12)
            if (lba == 0L || cnt == 0L) return null
            val partOff = lba * DEV_BLOCK_SIZE
            val partLen = cnt * DEV_BLOCK_SIZE
            if (partOff > diskSize || partLen > diskSize - partOff) return null
            return PartitionSlice(partOff, partLen)
        }
        return null
    }

    private fun parseFat32Bpb(vbr: ByteArray, partOff: Long, partLen: Long): Fat32Bpb? {
        val bps = readU16Le(vbr, 0x0B)
        val spc = vbr[0x0D].toInt() and 0xFF
        val rsvd = readU16Le(vbr, 0x0E)
        val numFats = vbr[0x10].toInt() and 0xFF
        val rootEntCnt = readU16Le(vbr, 0x11)
        val fatSz16 = readU16Le(vbr, 0x16)
        val fatSz32 = readU32Le(vbr, 0x24)
        val rootClus = readU32Le(vbr, 0x2C) and FAT32_MASK

        if (bps !in 512..4096 || !isPowerOfTwo(bps)) return null
        if (spc !in 1..128 || !isPowerOfTwo(spc)) return null
        if (rsvd == 0 || numFats == 0 || rootEntCnt != 0 || fatSz16 != 0 || fatSz32 == 0L) return null

        val clusterSize = bps * spc
        val fatOff = rsvd.toLong() * bps.toLong()
        if (fatOff >= partLen) return null
        if (fatSz32 > Long.MAX_VALUE / bps.toLong()) return null
        val fatBytes = fatSz32 * bps.toLong()
        if (fatBytes == 0L || numFats.toLong() > Long.MAX_VALUE / fatBytes) return null
        val allFatsBytes = numFats.toLong() * fatBytes
        if (allFatsBytes > partLen - fatOff) return null

        val dataOff = fatOff + allFatsBytes
        val dataBytes = partLen - dataOff
        val bpb = Fat32Bpb(
            partOff = partOff,
            partLen = partLen,
            clusterSize = clusterSize,
            fatOff = fatOff,
            dataOff = dataOff,
            maxClustersInFat = fatBytes / 4L,
            dataClusters = dataBytes / clusterSize.toLong(),
            rootCluster = rootClus,
        )
        return if (bpb.isValidCluster(rootClus)) bpb else null
    }

    private fun countItunesDbHash58(raf: RandomAccessFile, bpb: Fat32Bpb): Int {
        var count = 0
        val ctrlDirs = collectDirMatches(raf, bpb, bpb.rootCluster) { isDir, hasLfn, lfn, short ->
            isDir && if (hasLfn) {
                lfn.equals("iPod_Control", ignoreCase = true)
            } else {
                short.equals("IPOD_C~1", ignoreCase = true) || short.equals("IPOD_CON", ignoreCase = true)
            }
        }
        for (ctrl in ctrlDirs) {
            val itunesDirs = collectDirMatches(raf, bpb, ctrl.firstCluster) { isDir, hasLfn, lfn, short ->
                isDir && if (hasLfn) {
                    lfn.equals("iTunes", ignoreCase = true)
                } else {
                    short.equals("ITUNES", ignoreCase = true)
                }
            }
            for (itunes in itunesDirs) {
                val dbFiles = collectDirMatches(raf, bpb, itunes.firstCluster) { isDir, hasLfn, lfn, short ->
                    !isDir && if (hasLfn) {
                        lfn.equals("iTunesDB", ignoreCase = true) ||
                            lfn.equals("iTunesCDB", ignoreCase = true) ||
                            lfn.startsWith("iTunesDB.", ignoreCase = true) ||
                            lfn.startsWith("iTunesCDB.", ignoreCase = true)
                    } else {
                        short.equals("ITUNESDB", ignoreCase = true) ||
                            short.equals("ITUNECDB", ignoreCase = true) ||
                            short.equals("ITUNES~1", ignoreCase = true) ||
                            short.equals("ITUNES~2", ignoreCase = true)
                    }
                }
                for (db in dbFiles) {
                    count += countFileHash58(raf, bpb, db.firstCluster, db.fileSize)
                }
            }
        }
        return count
    }

    private fun collectDirMatches(
        raf: RandomAccessFile,
        bpb: Fat32Bpb,
        startCluster: Long,
        matcher: (isDir: Boolean, hasLfn: Boolean, lfnName: String, shortName: String) -> Boolean,
    ): List<DirEntryMatch> {
        if (!bpb.isValidCluster(startCluster)) return emptyList()
        val matches = ArrayList<DirEntryMatch>()
        val buf = ByteArray(bpb.clusterSize)
        val visited = HashSet<Long>()
        val lfn = LfnAccumulator()
        val fatEntry = ByteArray(4)

        var cur = startCluster
        var endOfDir = false
        while (cur != 0L && !endOfDir && visited.size < MAX_DIR_CLUSTERS) {
            if (!visited.add(cur)) break
            raf.seek(bpb.clusterOffset(cur))
            raf.readFully(buf, 0, bpb.clusterSize)

            var off = 0
            while (off + DIR_ENTRY_SIZE <= bpb.clusterSize) {
                val first = buf[off].toInt() and 0xFF
                if (first == 0x00) {
                    endOfDir = true
                    break
                }
                if (first == 0xE5) {
                    lfn.reset()
                    off += DIR_ENTRY_SIZE
                    continue
                }

                val attr = buf[off + 11].toInt() and 0xFF
                if (attr == 0x0F) {
                    lfn.feed(buf, off)
                    off += DIR_ENTRY_SIZE
                    continue
                }

                val hasLfn = lfn.matchesEntry(buf, off)
                val lfnName = if (hasLfn) lfn.toAscii() else ""
                lfn.reset()

                if ((attr and 0x08) != 0) {
                    off += DIR_ENTRY_SIZE
                    continue
                }

                val shortName = decodeShortName(buf, off)
                if (shortName != "." && shortName != "..") {
                    val isDir = (attr and 0x10) != 0
                    if (matcher(isDir, hasLfn, lfnName, shortName)) {
                        val firstClus = ((readU16Le(buf, off + 20).toLong() shl 16) or
                            readU16Le(buf, off + 26).toLong()) and FAT32_MASK
                        val fileSize = readU32Le(buf, off + 28)
                        if (bpb.isValidCluster(firstClus) && matches.size < MAX_MATCHES) {
                            matches.add(DirEntryMatch(firstClus, fileSize))
                        }
                    }
                }
                off += DIR_ENTRY_SIZE
            }

            if (endOfDir) break
            cur = nextCluster(raf, bpb, cur, fatEntry)
        }
        return matches
    }

    private fun countFileHash58(
        raf: RandomAccessFile,
        bpb: Fat32Bpb,
        firstCluster: Long,
        fileSize: Long,
    ): Int {
        if (fileSize < MHBD_SIZE.toLong() || !bpb.isValidCluster(firstCluster)) return 0

        val buf = ByteArray(bpb.clusterSize + MHBD_OVERLAP)
        val visited = HashSet<Long>()
        val fatEntry = ByteArray(4)
        var remaining = minOf(fileSize, MAX_ITUNESDB_BYTES)
        var cur = firstCluster
        var carry = 0
        var nonZeroCount = 0

        while (cur != 0L && remaining > 0L && visited.size < MAX_FILE_CLUSTERS) {
            if (!visited.add(cur)) break
            val curLen = minOf(remaining, bpb.clusterSize.toLong()).toInt()
            raf.seek(bpb.clusterOffset(cur))
            raf.readFully(buf, carry, curLen)
            remaining -= curLen.toLong()

            val bufLen = carry + curLen
            var i = 0
            while (i + MHBD_SIZE <= bufLen) {
                if (buf[i] == 'm'.code.toByte() &&
                    buf[i + 1] == 'h'.code.toByte() &&
                    buf[i + 2] == 'b'.code.toByte() &&
                    buf[i + 3] == 'd'.code.toByte()
                ) {
                    val hdrLen = readU32Le(buf, i + 4)
                    if (hdrLen in 0x40L..0x400L && hasNonZeroByte(buf, i + HASH58_OFF, HASH58_LEN)) {
                        nonZeroCount++
                    }
                    i += 4
                } else {
                    i++
                }
            }

            if (remaining == 0L) break
            val next = nextCluster(raf, bpb, cur, fatEntry)
            if (next == 0L) break

            val keep = MHBD_OVERLAP
            System.arraycopy(buf, carry + (curLen - keep), buf, 0, keep)
            carry = keep
            cur = next
        }

        return nonZeroCount
    }

    private fun nextCluster(
        raf: RandomAccessFile,
        bpb: Fat32Bpb,
        cluster: Long,
        fatEntry: ByteArray,
    ): Long {
        if (cluster >= bpb.maxClustersInFat) return 0L
        raf.seek(bpb.partOff + bpb.fatOff + cluster * 4L)
        raf.readFully(fatEntry, 0, 4)
        val value = readU32Le(fatEntry, 0) and FAT32_MASK
        return if (value >= FAT32_EOC || value == FAT32_BAD || !bpb.isValidCluster(value)) 0L else value
    }

    private fun lfnChecksum(buf: ByteArray, off: Int): Int {
        var sum = 0
        for (i in 0 until 11) {
            val b = buf[off + i].toInt() and 0xFF
            sum = ((if ((sum and 1) != 0) 0x80 else 0) + (sum ushr 1) + b) and 0xFF
        }
        return sum
    }

    private fun decodeShortName(buf: ByteArray, off: Int): String {
        var baseEnd = 8
        while (baseEnd > 0 && (buf[off + baseEnd - 1].toInt() and 0xFF) == ' '.code) {
            baseEnd--
        }
        var extEnd = 3
        while (extEnd > 0 && (buf[off + 8 + extEnd - 1].toInt() and 0xFF) == ' '.code) {
            extEnd--
        }
        val sb = StringBuilder(12)
        for (i in 0 until baseEnd) {
            var c = buf[off + i].toInt() and 0xFF
            if (i == 0 && c == 0x05) c = 0xE5
            sb.append(if (c < 0x80) c.toChar() else '?')
        }
        if (extEnd > 0) {
            sb.append('.')
            for (i in 0 until extEnd) {
                val c = buf[off + 8 + i].toInt() and 0xFF
                sb.append(if (c < 0x80) c.toChar() else '?')
            }
        }
        return sb.toString()
    }

    private fun isPowerOfTwo(v: Int): Boolean = v != 0 && (v and (v - 1)) == 0

    private fun hasBootSig(sector: ByteArray): Boolean {
        return sector.size >= SECTOR_SIZE &&
            (sector[0x1FE].toInt() and 0xFF) == 0x55 &&
            (sector[0x1FF].toInt() and 0xFF) == 0xAA
    }

    private fun hasFatMarker(sector: ByteArray): Boolean {
        return sector[VBR_MARKER_OFF] == 'F'.code.toByte() &&
            sector[VBR_MARKER_OFF + 1] == 'A'.code.toByte() &&
            sector[VBR_MARKER_OFF + 2] == 'T'.code.toByte()
    }

    private fun hasNonZeroByte(buf: ByteArray, offset: Int, length: Int): Boolean {
        for (j in offset until offset + length) {
            if (buf[j] != 0.toByte()) return true
        }
        return false
    }

    private fun readU16Le(data: ByteArray, off: Int): Int {
        return (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32Le(data: ByteArray, off: Int): Long {
        return (data[off].toLong() and 0xFFL) or
            ((data[off + 1].toLong() and 0xFFL) shl 8) or
            ((data[off + 2].toLong() and 0xFFL) shl 16) or
            ((data[off + 3].toLong() and 0xFFL) shl 24)
    }
}
