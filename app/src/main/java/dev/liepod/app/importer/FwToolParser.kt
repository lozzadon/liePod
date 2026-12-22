package dev.liepod.app.importer

import java.io.File
import java.io.RandomAccessFile

data class FwDirEntry(
    val index: Int,
    val dev: String,
    val type: String,
    val id: Long,
    val rawDevOffset: Long,
    val devOffset: Long,
    val length: Long,
    val addr: Long,
    val entryOffset: Long,
    val checksum: Long,
    val version: Long,
    val loadAddr: Long,
)

data class FwDirectory(
    val dirBase: Int,
    val imageBase: Int,
    val entries: List<FwDirEntry>,
)

data class FwImageSpan(
    val entry: FwDirEntry,
    val offset: Long,
    val size: Long,
    val header: ImageHeader?,
)

data class ImageHeader(
    val magic: String,
    val version: String,
    val format: Int,
    val unknown08: Long,
    val dataSize: Long,
    val bodySize: Long,
    val footerOffset: Long,
    val footerSize: Long,
    val sha1: ByteArray,
) {
    val encrypted: Boolean
        get() = format == 0x03

    val totalSize: Long
        get() = FwToolParser.IMG_HDR_SIZE.toLong() + bodySize

    fun check(): List<String> {
        val problems = mutableListOf<String>()
        if (dataSize > footerOffset) {
            problems += "payload 0x${dataSize.toString(16)} overruns footer at 0x${footerOffset.toString(16)}"
        }
        if (footerOffset + footerSize != bodySize) {
            problems += "footer_offset+footer_size 0x${(footerOffset + footerSize).toString(16)} != 0x${bodySize.toString(16)} at +0x10"
        }
        return problems
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ImageHeader) return false
        return magic == other.magic &&
            version == other.version &&
            format == other.format &&
            unknown08 == other.unknown08 &&
            dataSize == other.dataSize &&
            bodySize == other.bodySize &&
            footerOffset == other.footerOffset &&
            footerSize == other.footerSize &&
            sha1.contentEquals(other.sha1)
    }

    override fun hashCode(): Int {
        var result = magic.hashCode()
        result = 31 * result + version.hashCode()
        result = 31 * result + format
        result = 31 * result + unknown08.hashCode()
        result = 31 * result + dataSize.hashCode()
        result = 31 * result + bodySize.hashCode()
        result = 31 * result + footerOffset.hashCode()
        result = 31 * result + footerSize.hashCode()
        result = 31 * result + sha1.contentHashCode()
        return result
    }
}

/**
 * Pure-Kotlin port of `tools/ipod_classic/fwtool.py` for parsing iPod Classic 6G
 * `]ih[` firmware partition directories and per-image `8702` headers.
 */
object FwToolParser {

    const val FW_MAGIC_OFF = 0x100
    const val FW_MAGIC = "]ih["
    const val DIRENT_SIZE = 40
    const val IMG_HDR_SIZE = 0x800

    private val FW_MAGIC_BYTES = FW_MAGIC.toByteArray(Charsets.US_ASCII)
    private val IMG_MAGIC_BYTES = "8702".toByteArray(Charsets.US_ASCII)
    private val KNOWN_IMAGE_BASE_DELTAS = intArrayOf(0x1000, 0x200, 0x0)
    private const val FALLBACK_SCAN_START = 0x1000
    private const val FALLBACK_SCAN_LIMIT = 0x20000

    fun readDirectory(data: ByteArray): FwDirectory {
        return readDirectoryFromBytes(data, data.size.toLong())
    }

    /**
     * Parses the `]ih[` image directory from [firmwareFile] without loading the entire file
     * into memory (reads at most the first 128 KiB header window plus 40-byte entries).
     */
    fun readDirectory(firmwareFile: File): FwDirectory {
        RandomAccessFile(firmwareFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < (FW_MAGIC_OFF + 8).toLong()) {
                throw IllegalArgumentException("No ]ih[ magic at 0x${FW_MAGIC_OFF.toString(16)}")
            }
            val windowSize = minOf(fileLen, FALLBACK_SCAN_LIMIT.toLong()).toInt()
            val window = ByteArray(windowSize)
            raf.seek(0L)
            raf.readFully(window)

            if (!matchesAt(window, FW_MAGIC_OFF, FW_MAGIC_BYTES)) {
                throw IllegalArgumentException("No ]ih[ magic at 0x${FW_MAGIC_OFF.toString(16)}")
            }
            val dirOffset = readU32Le(window, FW_MAGIC_OFF + 4)

            val resolvedBase = resolveImageBase(raf, window, fileLen, dirOffset)
            val dirBaseLong = dirOffset + resolvedBase.toLong()
            if (dirBaseLong !in 0L..fileLen) {
                throw IllegalArgumentException("Computed directory base 0x${dirBaseLong.toString(16)} is out of range")
            }

            val entries = mutableListOf<FwDirEntry>()
            val entryBuf = ByteArray(DIRENT_SIZE)
            var off = dirBaseLong
            while (off + DIRENT_SIZE.toLong() <= fileLen) {
                raf.seek(off)
                raf.readFully(entryBuf)
                val entry = parseDirEntry(entryBuf, 0, entries.size, resolvedBase, fileLen) ?: break
                entries += entry
                off += DIRENT_SIZE.toLong()
            }

            return FwDirectory(
                dirBase = dirBaseLong.toInt(),
                imageBase = resolvedBase,
                entries = entries,
            )
        }
    }

    /**
     * Locates the `rsrc` image inside [firmwareFile] and validates its bounds (reading only
     * the `0x800`-byte `8702` header when present) without copying the `rsrc` payload into heap.
     */
    fun locateResourceImage(firmwareFile: File): FwImageSpan {
        val directory = readDirectory(firmwareFile)
        val rsrcEntry = directory.entries.firstOrNull { it.type == "rsrc" }
            ?: throw IllegalArgumentException("No rsrc entry found in ]ih[ firmware directory")

        RandomAccessFile(firmwareFile, "r").use { raf ->
            val fileLen = raf.length()
            val off = rsrcEntry.devOffset
            if (off < 0L || off > fileLen) {
                throw IllegalArgumentException("Entry ${rsrcEntry.type} offset 0x${off.toString(16)} out of bounds")
            }
            val available = fileLen - off
            val header: ImageHeader?
            val size: Long
            if (available >= 4L) {
                val probe = ByteArray(4)
                raf.seek(off)
                raf.readFully(probe)
                if (matchesAt(probe, 0, IMG_MAGIC_BYTES)) {
                    if (available < IMG_HDR_SIZE.toLong()) {
                        throw IllegalArgumentException("Buffer too small for 8702 header (need $IMG_HDR_SIZE bytes)")
                    }
                    val hdrBytes = ByteArray(IMG_HDR_SIZE)
                    raf.seek(off)
                    raf.readFully(hdrBytes)
                    header = parseImageHeader(hdrBytes, 0)
                    size = header.totalSize
                } else {
                    header = null
                    size = rsrcEntry.length
                }
            } else {
                header = null
                size = rsrcEntry.length
            }

            if (size < 0L || size > available) {
                throw IllegalArgumentException(
                    "Entry ${rsrcEntry.type} size 0x${size.toString(16)} exceeds available 0x${available.toString(16)} bytes",
                )
            }
            return FwImageSpan(
                entry = rsrcEntry,
                offset = off,
                size = size,
                header = header,
            )
        }
    }

    private fun readDirectoryFromBytes(data: ByteArray, totalFileLength: Long): FwDirectory {
        if (data.size < FW_MAGIC_OFF + 8 || !matchesAt(data, FW_MAGIC_OFF, FW_MAGIC_BYTES)) {
            throw IllegalArgumentException("No ]ih[ magic at 0x${FW_MAGIC_OFF.toString(16)}")
        }
        val dirOffset = readU32Le(data, FW_MAGIC_OFF + 4)

        var imageBase: Int? = null
        for (delta in KNOWN_IMAGE_BASE_DELTAS) {
            val candidate = dirOffset + delta.toLong()
            if (candidate in 0L..Int.MAX_VALUE.toLong() &&
                looksLikeDirent(data, candidate.toInt(), totalFileLength)
            ) {
                imageBase = delta
                break
            }
        }
        if (imageBase == null) {
            val scanEnd = minOf(data.size, FALLBACK_SCAN_LIMIT)
            var off = FALLBACK_SCAN_START
            while (off < scanEnd) {
                if (looksLikeDirent(data, off, totalFileLength)) {
                    val computed = off.toLong() - dirOffset
                    if (computed in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                        imageBase = computed.toInt()
                        break
                    }
                }
                off += 4
            }
        }
        val resolvedBase = imageBase
            ?: throw IllegalArgumentException("Could not locate image directory in ]ih[ container")

        val dirBaseLong = dirOffset + resolvedBase.toLong()
        if (dirBaseLong !in 0L..totalFileLength) {
            throw IllegalArgumentException("Computed directory base 0x${dirBaseLong.toString(16)} is out of range")
        }
        val dirBase = dirBaseLong.toInt()

        val entries = mutableListOf<FwDirEntry>()
        var off = dirBase
        while (off + DIRENT_SIZE <= data.size) {
            val entry = parseDirEntry(data, off, entries.size, resolvedBase, totalFileLength) ?: break
            entries += entry
            off += DIRENT_SIZE
        }

        return FwDirectory(
            dirBase = dirBase,
            imageBase = resolvedBase,
            entries = entries,
        )
    }

    private fun resolveImageBase(
        raf: RandomAccessFile,
        window: ByteArray,
        fileLen: Long,
        dirOffset: Long,
    ): Int {
        val probe = ByteArray(DIRENT_SIZE)
        for (delta in KNOWN_IMAGE_BASE_DELTAS) {
            val candidate = dirOffset + delta.toLong()
            if (candidate >= 0L && candidate + DIRENT_SIZE.toLong() <= fileLen) {
                val matches = if (candidate + DIRENT_SIZE.toLong() <= window.size.toLong()) {
                    looksLikeDirent(window, candidate.toInt(), fileLen)
                } else {
                    raf.seek(candidate)
                    raf.readFully(probe)
                    looksLikeDirent(probe, 0, fileLen)
                }
                if (matches) return delta
            }
        }

        val scanEnd = minOf(window.size, FALLBACK_SCAN_LIMIT)
        var off = FALLBACK_SCAN_START
        while (off < scanEnd) {
            if (looksLikeDirent(window, off, fileLen)) {
                val computed = off.toLong() - dirOffset
                if (computed in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                    return computed.toInt()
                }
            }
            off += 4
        }
        throw IllegalArgumentException("Could not locate image directory in ]ih[ container")
    }

    private fun parseDirEntry(
        data: ByteArray,
        off: Int,
        index: Int,
        resolvedBase: Int,
        fileLen: Long,
    ): FwDirEntry? {
        if (isAllByte(data, off, 4, 0x00) || isAllByte(data, off, 4, 0xFF)) {
            return null
        }
        if (!isFourcc(data, off) || !isFourcc(data, off + 4)) {
            return null
        }
        val rawDevOffset = readU32Le(data, off + 0x0C)
        val devOffset = rawDevOffset + resolvedBase.toLong()
        if (devOffset < 0L || devOffset >= fileLen) {
            return null
        }
        return FwDirEntry(
            index = index,
            dev = decodeReversedFourcc(data, off),
            type = decodeReversedFourcc(data, off + 4),
            id = readU32Le(data, off + 0x08),
            rawDevOffset = rawDevOffset,
            devOffset = devOffset,
            length = readU32Le(data, off + 0x10),
            addr = readU32Le(data, off + 0x14),
            entryOffset = readU32Le(data, off + 0x18),
            checksum = readU32Le(data, off + 0x1C),
            version = readU32Le(data, off + 0x20),
            loadAddr = readU32Le(data, off + 0x24),
        )
    }

    fun parseImageHeader(raw: ByteArray, offset: Int = 0): ImageHeader {
        if (offset < 0 || raw.size - offset < IMG_HDR_SIZE) {
            throw IllegalArgumentException("Buffer too small for 8702 header (need $IMG_HDR_SIZE bytes)")
        }
        if (!matchesAt(raw, offset, IMG_MAGIC_BYTES)) {
            throw IllegalArgumentException("Missing 8702 image magic at offset 0x${offset.toString(16)}")
        }
        return ImageHeader(
            magic = String(raw, offset, 4, Charsets.ISO_8859_1),
            version = String(raw, offset + 4, 3, Charsets.ISO_8859_1),
            format = raw[offset + 7].toInt() and 0xFF,
            unknown08 = readU32Le(raw, offset + 0x08),
            dataSize = readU32Le(raw, offset + 0x0C),
            bodySize = readU32Le(raw, offset + 0x10),
            footerOffset = readU32Le(raw, offset + 0x14),
            footerSize = readU32Le(raw, offset + 0x18),
            sha1 = raw.copyOfRange(offset + 0x40, offset + 0x54),
        )
    }

    fun extractImage(firmwareBlob: ByteArray, entry: FwDirEntry): ByteArray {
        val off = entry.devOffset
        if (off < 0L || off > firmwareBlob.size.toLong()) {
            throw IllegalArgumentException("Entry ${entry.type} offset 0x${off.toString(16)} out of bounds")
        }
        val available = firmwareBlob.size.toLong() - off
        val size = if (available >= 4L && matchesAt(firmwareBlob, off.toInt(), IMG_MAGIC_BYTES)) {
            parseImageHeader(firmwareBlob, off.toInt()).totalSize
        } else {
            entry.length
        }
        if (size < 0L || size > available) {
            throw IllegalArgumentException(
                "Entry ${entry.type} size 0x${size.toString(16)} exceeds available 0x${available.toString(16)} bytes",
            )
        }
        return firmwareBlob.copyOfRange(off.toInt(), (off + size).toInt())
    }

    fun extractPayload(imageBlob: ByteArray): ByteArray {
        val header = parseImageHeader(imageBlob, 0)
        val payloadStart = IMG_HDR_SIZE.toLong()
        val available = imageBlob.size.toLong() - payloadStart
        if (header.dataSize > available) {
            throw IllegalArgumentException(
                "8702 payload size 0x${header.dataSize.toString(16)} exceeds image body 0x${available.toString(16)}",
            )
        }
        return imageBlob.copyOfRange(IMG_HDR_SIZE, IMG_HDR_SIZE + header.dataSize.toInt())
    }

    /**
     * Extracts the raw `rsrc` image from a `]ih[` firmware partition blob, sizing to the
     * `8702` header's `totalSize` when present or falling back to `entry.length`.
     */
    fun extractResourceImage(firmwareBlob: ByteArray): ByteArray {
        val directory = readDirectory(firmwareBlob)
        val rsrcEntry = directory.entries.firstOrNull { it.type == "rsrc" }
            ?: throw IllegalArgumentException("No rsrc entry found in ]ih[ firmware directory")
        return extractImage(firmwareBlob, rsrcEntry)
    }

    private fun looksLikeDirent(data: ByteArray, off: Int, totalFileLength: Long): Boolean {
        if (off < 0 || data.size - off < DIRENT_SIZE) return false
        if (!isFourcc(data, off) || !isFourcc(data, off + 4)) return false
        val devOffset = readU32Le(data, off + 0x0C)
        val length = readU32Le(data, off + 0x10)
        return devOffset in 1L until totalFileLength && length in 1L..totalFileLength
    }

    private fun isFourcc(data: ByteArray, off: Int): Boolean {
        for (i in 0 until 4) {
            val b = data[off + i].toInt() and 0xFF
            if (b < 0x20 || b >= 0x7F) return false
        }
        return true
    }

    private fun decodeReversedFourcc(data: ByteArray, off: Int): String {
        val chars = CharArray(4)
        for (i in 0 until 4) {
            val b = data[off + (3 - i)].toInt() and 0xFF
            chars[i] = if (b in 0x20 until 0x7F) b.toChar() else '.'
        }
        return String(chars)
    }

    private fun matchesAt(data: ByteArray, off: Int, magic: ByteArray): Boolean {
        if (off < 0 || data.size - off < magic.size) return false
        for (i in magic.indices) {
            if (data[off + i] != magic[i]) return false
        }
        return true
    }

    private fun isAllByte(data: ByteArray, off: Int, len: Int, value: Int): Boolean {
        val target = value.toByte()
        for (i in 0 until len) {
            if (data[off + i] != target) return false
        }
        return true
    }

    private fun readU32Le(data: ByteArray, off: Int): Long {
        return (data[off].toLong() and 0xFFL) or
            ((data[off + 1].toLong() and 0xFFL) shl 8) or
            ((data[off + 2].toLong() and 0xFFL) shl 16) or
            ((data[off + 3].toLong() and 0xFFL) shl 24)
    }
}
