package dev.liepod.app.importer

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class ArtifactManifest(
    val ososSourceName: String? = null,
    val ososSizeBytes: Long = 0L,
    val ososEntropyBitsPerByte: Double? = null,
    val ososAsciiHits: List<String> = emptyList(),
    val baseDiskSourceName: String? = null,
    val baseDiskSizeBytes: Long = 0L,
    val ipswEntryName: String? = null,
    val revisionLabel: String? = null,
    val isVerifiedBaseline24_9_1_2: Boolean = false,
    val revisionWarning: String? = null,
    val diskMarkerLabel: String? = null,
    val hasFatMarkerPrimary: Boolean = false,
    val hasFatMarkerBackup: Boolean = false,
    val nonZeroHash58Count: Int = 0,
    val updatedAtEpochMs: Long = 0L,
) {
    val hasOsos: Boolean get() = ososSizeBytes > 0L
    val hasBaseDisk: Boolean get() = baseDiskSizeBytes > 0L
}

sealed class ImportOutcome {
    data class Success(
        val manifest: ArtifactManifest,
        val message: String,
        val warning: String? = null,
    ) : ImportOutcome()

    data class Error(
        val message: String,
        val cause: Throwable? = null,
    ) : ImportOutcome()
}

/**
 * Atomic file store for Classic 6G firmware and disk artifacts (`osos_decrypted.bin`,
 * `base_disk.img`, `overlay.qcow2`, and `manifest.json`).
 *
 * Uses a pure [File]-based constructor and a pure-Kotlin JSON codec so all core invariants
 * run directly in JVM unit tests without Robolectric or Android `org.json` stubs.
 */
class ArtifactStore(
    val baseDir: File,
    val cacheDir: File = File(baseDir, "cache"),
) {
    val ososFile: File get() = File(baseDir, OSOS_FILENAME)
    val baseDiskFile: File get() = File(baseDir, BASE_DISK_FILENAME)
    val overlayFile: File get() = File(baseDir, OVERLAY_FILENAME)
    val manifestFile: File get() = File(baseDir, MANIFEST_FILENAME)

    fun loadManifest(): ArtifactManifest {
        if (!manifestFile.isFile) return ArtifactManifest()
        return try {
            ManifestCodec.decode(manifestFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            ArtifactManifest()
        }
    }

    fun isReadyToBoot(): Boolean =
        ososFile.isFile && ososFile.length() > 0L && baseDiskFile.isFile && baseDiskFile.length() > 0L

    fun importOsos(input: InputStream, sourceName: String? = null): ImportOutcome {
        return try {
            ensureBaseDir()
            val tmpFile = File(baseDir, "$OSOS_FILENAME.tmp")
            cleanupTempFile(tmpFile)
            try {
                val writtenBytes = copyBoundedStreamToFile(input, tmpFile, MAX_OSOS_BYTES, "osos")
                val sampleBytes = readPrefixBytes(tmpFile, MAX_OSOS_SCAN_BYTES)

                val entropy = try {
                    EntropyChecker.analyze(sampleBytes)
                } catch (e: IllegalArgumentException) {
                    return ImportOutcome.Error(
                        message = e.message ?: "Rejected ZIP archive; expected a decrypted osos binary.",
                        cause = e,
                    )
                }

                if (entropy.verdict != EntropyVerdict.OK) {
                    return ImportOutcome.Error(
                        message = entropy.message
                            ?: "osos image failed validation (${entropy.verdict}). Decrypt using emCORE before importing.",
                    )
                }

                val existing = loadManifest()
                val revision = FirmwareRevisionDetector.detect(sampleBytes, existing.ipswEntryName)

                markReadOnly(tmpFile)
                atomicReplace(tmpFile, ososFile)

                val updated = existing.copy(
                    ososSourceName = sourceName ?: existing.ososSourceName,
                    ososSizeBytes = writtenBytes,
                    ososEntropyBitsPerByte = entropy.bitsPerByte,
                    ososAsciiHits = entropy.asciiStringHits,
                    revisionLabel = revision.label,
                    isVerifiedBaseline24_9_1_2 = revision.isVerifiedBaseline24_9_1_2,
                    revisionWarning = revision.warning,
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
                writeManifestAtomic(updated)

                ImportOutcome.Success(
                    manifest = updated,
                    message = "Imported decrypted osos (${writtenBytes} bytes, ${revision.label}).",
                    warning = revision.warning,
                )
            } finally {
                cleanupTempFile(tmpFile)
            }
        } catch (e: Exception) {
            ImportOutcome.Error(e.message ?: "Failed to import osos image.", e)
        }
    }

    fun importDiskImage(input: InputStream, sourceName: String? = null): ImportOutcome {
        return try {
            ensureBaseDir()
            val tmpFile = File(baseDir, "$BASE_DISK_FILENAME.tmp")
            cleanupTempFile(tmpFile)
            try {
                val writtenBytes = copyStreamToFile(input, tmpFile)
                val marker = DiskMarkerInspector.inspect(tmpFile)
                if (!marker.isValidMbr4k) {
                    return ImportOutcome.Error(
                        message = "Invalid disk image: ${marker.statusLabel}",
                    )
                }

                markReadOnly(tmpFile)
                deleteOverlayOrThrow()
                atomicReplace(tmpFile, baseDiskFile)

                val existing = loadManifest()
                val ososPrefix = readOsosPrefixOrNull()
                val revision = if (ososPrefix != null) {
                    FirmwareRevisionDetector.detect(ososPrefix, null)
                } else {
                    null
                }

                val updated = existing.copy(
                    baseDiskSourceName = sourceName,
                    baseDiskSizeBytes = writtenBytes,
                    ipswEntryName = null,
                    revisionLabel = revision?.label,
                    isVerifiedBaseline24_9_1_2 = revision?.isVerifiedBaseline24_9_1_2 ?: false,
                    revisionWarning = revision?.warning,
                    diskMarkerLabel = marker.statusLabel,
                    hasFatMarkerPrimary = marker.hasFatMarkerPrimary,
                    hasFatMarkerBackup = marker.hasFatMarkerBackup,
                    nonZeroHash58Count = marker.nonZeroHash58Count,
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
                writeManifestAtomic(updated)

                ImportOutcome.Success(
                    manifest = updated,
                    message = "Imported base disk image (${marker.statusLabel}).",
                    warning = revision?.warning,
                )
            } finally {
                cleanupTempFile(tmpFile)
            }
        } catch (e: Exception) {
            ImportOutcome.Error(e.message ?: "Failed to import base disk image.", e)
        }
    }

    fun importIpsw(
        input: InputStream,
        sourceName: String? = null,
        fatVolumeSizeBytes: Long = DiskImageBuilder.DEFAULT_FAT_VOLUME_SIZE_BYTES,
    ): ImportOutcome {
        return try {
            ensureBaseDir()
            val result = IpswImporter.buildDiskFromIpsw(
                ipswStream = input,
                outputFile = baseDiskFile,
                fatVolumeSizeBytes = fatVolumeSizeBytes,
                onBeforeCommit = { deleteOverlayOrThrow() },
            )

            val existing = loadManifest()
            val ososPrefix = readOsosPrefixOrNull()
            val revision = if (ososPrefix != null) {
                FirmwareRevisionDetector.detect(ososPrefix, result.ipswEntryName)
            } else {
                result.revision
            }

            val updated = existing.copy(
                baseDiskSourceName = sourceName ?: result.ipswEntryName,
                baseDiskSizeBytes = result.diskBuild.totalSizeBytes,
                ipswEntryName = result.ipswEntryName,
                revisionLabel = revision.label,
                isVerifiedBaseline24_9_1_2 = revision.isVerifiedBaseline24_9_1_2,
                revisionWarning = revision.warning,
                diskMarkerLabel = result.markerStatus.statusLabel,
                hasFatMarkerPrimary = result.markerStatus.hasFatMarkerPrimary,
                hasFatMarkerBackup = result.markerStatus.hasFatMarkerBackup,
                nonZeroHash58Count = result.markerStatus.nonZeroHash58Count,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            writeManifestAtomic(updated)

            ImportOutcome.Success(
                manifest = updated,
                message = "Built base_disk.img from ${result.ipswEntryName} (${revision.label}).",
                warning = revision.warning,
            )
        } catch (e: Exception) {
            ImportOutcome.Error(e.message ?: "Failed to import .ipsw archive.", e)
        }
    }

    fun resetOverlay(): Boolean {
        if (!overlayFile.exists()) return true
        overlayFile.setWritable(true, true)
        return overlayFile.delete()
    }

    private fun deleteOverlayOrThrow() {
        if (!resetOverlay()) {
            throw IOException("Could not delete stale overlay: ${overlayFile.absolutePath}")
        }
    }

    private fun ensureBaseDir() {
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Could not create directory: ${baseDir.absolutePath}")
        }
    }

    private fun readOsosPrefixOrNull(): ByteArray? {
        if (!ososFile.isFile || ososFile.length() <= 0L) return null
        return try {
            readPrefixBytes(ososFile, MAX_OSOS_SCAN_BYTES)
        } catch (_: IOException) {
            null
        }
    }

    private fun writeManifestAtomic(manifest: ArtifactManifest) {
        val tmpFile = File(baseDir, "$MANIFEST_FILENAME.tmp")
        cleanupTempFile(tmpFile)
        try {
            val bytes = ManifestCodec.encode(manifest).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            atomicReplace(tmpFile, manifestFile)
        } finally {
            cleanupTempFile(tmpFile)
        }
    }

    private fun copyStreamToFile(input: InputStream, dest: File): Long {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        FileOutputStream(dest).use { fos ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                fos.write(buffer, 0, n)
                total += n.toLong()
            }
            fos.flush()
            fos.fd.sync()
        }
        return total
    }

    private fun copyBoundedStreamToFile(
        input: InputStream,
        dest: File,
        maxBytes: Long,
        label: String,
    ): Long {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        FileOutputStream(dest).use { fos ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw IllegalArgumentException(
                        "$label exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)",
                    )
                }
                fos.write(buffer, 0, n)
            }
            fos.flush()
            fos.fd.sync()
        }
        return total
    }

    private fun readPrefixBytes(file: File, maxBytes: Int): ByteArray {
        val targetLen = minOf(file.length(), maxBytes.toLong()).toInt()
        val out = ByteArray(targetLen)
        var offset = 0
        FileInputStream(file).use { fis ->
            while (offset < targetLen) {
                val n = fis.read(out, offset, targetLen - offset)
                if (n < 0) break
                offset += n
            }
        }
        return if (offset == targetLen) out else out.copyOf(offset)
    }

    private fun cleanupTempFile(file: File) {
        if (file.exists()) {
            file.setWritable(true, true)
            file.delete()
        }
    }

    private fun markReadOnly(file: File) {
        file.setExecutable(false, false)
        file.setReadable(true, false)
        file.setWritable(false, false)
    }

    private fun atomicReplace(tmpFile: File, targetFile: File) {
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val MACHINE_SUBDIR = "machines/classic-6g"
        const val OSOS_FILENAME = "osos_decrypted.bin"
        const val BASE_DISK_FILENAME = "base_disk.img"
        const val OVERLAY_FILENAME = "overlay.qcow2"
        const val MANIFEST_FILENAME = "manifest.json"

        const val MAX_OSOS_BYTES = 128L * 1024L * 1024L
        private const val MAX_OSOS_SCAN_BYTES = 16 * 1024 * 1024
        private const val COPY_BUFFER_BYTES = 64 * 1024

        fun fromContext(context: Context): ArtifactStore {
            val appCtx = context.applicationContext
            return ArtifactStore(
                baseDir = File(appCtx.filesDir, MACHINE_SUBDIR),
                cacheDir = appCtx.cacheDir,
            )
        }
    }
}

/**
 * Pure-Kotlin JSON codec for [ArtifactManifest] so JVM unit tests run without `org.json` stubs.
 */
private object ManifestCodec {

    fun encode(m: ArtifactManifest): String {
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        fun addKey(key: String) {
            if (!first) sb.append(',')
            first = false
            appendJsonString(sb, key)
            sb.append(':')
        }

        addKey("ososSourceName"); appendNullableString(sb, m.ososSourceName)
        addKey("ososSizeBytes"); sb.append(m.ososSizeBytes)
        addKey("ososEntropyBitsPerByte"); sb.append(m.ososEntropyBitsPerByte?.takeIf { it.isFinite() } ?: "null")
        addKey("ososAsciiHits"); appendStringList(sb, m.ososAsciiHits)
        addKey("baseDiskSourceName"); appendNullableString(sb, m.baseDiskSourceName)
        addKey("baseDiskSizeBytes"); sb.append(m.baseDiskSizeBytes)
        addKey("ipswEntryName"); appendNullableString(sb, m.ipswEntryName)
        addKey("revisionLabel"); appendNullableString(sb, m.revisionLabel)
        addKey("isVerifiedBaseline24_9_1_2"); sb.append(m.isVerifiedBaseline24_9_1_2)
        addKey("revisionWarning"); appendNullableString(sb, m.revisionWarning)
        addKey("diskMarkerLabel"); appendNullableString(sb, m.diskMarkerLabel)
        addKey("hasFatMarkerPrimary"); sb.append(m.hasFatMarkerPrimary)
        addKey("hasFatMarkerBackup"); sb.append(m.hasFatMarkerBackup)
        addKey("nonZeroHash58Count"); sb.append(m.nonZeroHash58Count)
        addKey("updatedAtEpochMs"); sb.append(m.updatedAtEpochMs)
        sb.append('}')
        return sb.toString()
    }

    fun decode(json: String): ArtifactManifest {
        val map = JsonObjectParser(json).parseObject()
        return ArtifactManifest(
            ososSourceName = map["ososSourceName"] as? String,
            ososSizeBytes = (map["ososSizeBytes"] as? Number)?.toLong() ?: 0L,
            ososEntropyBitsPerByte = (map["ososEntropyBitsPerByte"] as? Number)?.toDouble(),
            ososAsciiHits = (map["ososAsciiHits"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
            baseDiskSourceName = map["baseDiskSourceName"] as? String,
            baseDiskSizeBytes = (map["baseDiskSizeBytes"] as? Number)?.toLong() ?: 0L,
            ipswEntryName = map["ipswEntryName"] as? String,
            revisionLabel = map["revisionLabel"] as? String,
            isVerifiedBaseline24_9_1_2 = map["isVerifiedBaseline24_9_1_2"] as? Boolean ?: false,
            revisionWarning = map["revisionWarning"] as? String,
            diskMarkerLabel = map["diskMarkerLabel"] as? String,
            hasFatMarkerPrimary = map["hasFatMarkerPrimary"] as? Boolean ?: false,
            hasFatMarkerBackup = map["hasFatMarkerBackup"] as? Boolean ?: false,
            nonZeroHash58Count = (map["nonZeroHash58Count"] as? Number)?.toInt() ?: 0,
            updatedAtEpochMs = (map["updatedAtEpochMs"] as? Number)?.toLong() ?: 0L,
        )
    }

    private fun appendNullableString(sb: StringBuilder, value: String?) {
        if (value == null) sb.append("null") else appendJsonString(sb, value)
    }

    private fun appendStringList(sb: StringBuilder, items: List<String>) {
        sb.append('[')
        items.forEachIndexed { idx, item ->
            if (idx > 0) sb.append(',')
            appendJsonString(sb, item)
        }
        sb.append(']')
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class JsonObjectParser(private val src: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            expect('{')
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                map[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseValue(): Any? = when (peek()) {
            '"' -> parseString()
            '[' -> parseStringArray()
            't' -> {
                expectLiteral("true")
                true
            }
            'f' -> {
                expectLiteral("false")
                false
            }
            'n' -> {
                expectLiteral("null")
                null
            }
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Unexpected token at index $pos")
        }

        private fun parseStringArray(): List<String> {
            val items = mutableListOf<String>()
            expect('[')
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return items
            }
            while (true) {
                skipWhitespace()
                items += parseString()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return items
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw IllegalArgumentException("Truncated unicode escape")
                                }
                                val code = src.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string literal")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun expectLiteral(literal: String) {
            if (!src.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at index $pos")
            }
            pos += literal.length
        }

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at index $pos")
            }
            pos++
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}
