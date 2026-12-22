package dev.liepod.app.importer

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream

data class IpswImportResult(
    val outputFile: File,
    val ipswEntryName: String,
    val revision: RevisionInfo,
    val diskBuild: DiskBuildResult,
    val markerStatus: DiskMarkerStatus,
    val rsrcSizeBytes: Long,
)

/**
 * Extracts `Firmware-*` from a user-selected `.ipsw` ZIP stream directly to a sibling temp file,
 * validates its `]ih[` directory and `rsrc` image bounds without loading the image into heap,
 * streams a 4 KiB-unit `base_disk.img` atomically via a sibling `.tmp` file, syncs and marks it
 * read-only (`0444`), and replaces [outputFile] only on full success.
 */
object IpswImporter {

    const val MAX_FIRMWARE_ENTRY_BYTES = 256L * 1024L * 1024L
    private const val READ_BUFFER_BYTES = 64 * 1024
    private const val MAX_OSOS_SCAN_BYTES = 16L * 1024L * 1024L
    private val FIRMWARE_NAME_REGEX = Regex("^Firmware-[0-9]+(\\.[0-9]+)+$")

    fun buildDiskFromIpsw(
        ipswStream: InputStream,
        outputFile: File,
        fatVolumeSizeBytes: Long = DiskImageBuilder.DEFAULT_FAT_VOLUME_SIZE_BYTES,
        onBeforeCommit: (() -> Unit)? = null,
    ): IpswImportResult {
        val parentDir = outputFile.absoluteFile.parentFile
            ?: throw IllegalArgumentException("Output file has no parent directory: $outputFile")
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            throw IOException("Could not create directory: $parentDir")
        }

        val fwTmpFile = File(parentDir, "${outputFile.name}.fw.tmp")
        val tmpFile = File(parentDir, "${outputFile.name}.tmp")
        cleanupTempFile(fwTmpFile)
        cleanupTempFile(tmpFile)

        try {
            val entryName = extractFirmwareEntryToFile(ipswStream, fwTmpFile)

            // Validate container layout and verify rsrc bounds without copying rsrc into RAM.
            val directory = FwToolParser.readDirectory(fwTmpFile)
            val rsrcSpan = FwToolParser.locateResourceImage(fwTmpFile)

            // Detect firmware revision using unencrypted osos payload prefix when available, plus ZIP entry name.
            val ososPlaintext = tryReadUnencryptedOsosPrefix(fwTmpFile, directory)
            val revision = FirmwareRevisionDetector.detect(ososPlaintext, entryName)

            // Partition 0 holds the full Firmware-XX ]ih[ container image (matching mkdisk6g4k.py).
            val diskBuild = DiskImageBuilder.buildFromRsrcFile(
                firmwareFile = fwTmpFile,
                fatVolumeSizeBytes = fatVolumeSizeBytes,
                outputFile = tmpFile,
            )

            val markerStatus = DiskMarkerInspector.inspect(tmpFile)
            check(markerStatus.isValidMbr4k) {
                "Generated disk image failed 4K MBR inspection: ${markerStatus.statusLabel}"
            }

            markReadOnly(tmpFile)
            onBeforeCommit?.invoke()
            atomicReplace(tmpFile, outputFile)

            return IpswImportResult(
                outputFile = outputFile,
                ipswEntryName = entryName,
                revision = revision,
                diskBuild = diskBuild.copy(outputFile = outputFile),
                markerStatus = markerStatus,
                rsrcSizeBytes = rsrcSpan.size,
            )
        } finally {
            cleanupTempFile(tmpFile)
            cleanupTempFile(fwTmpFile)
        }
    }

    private fun extractFirmwareEntryToFile(ipswStream: InputStream, destFile: File): String {
        val buffered = BufferedInputStream(ipswStream, READ_BUFFER_BYTES)
        buffered.mark(4)
        val header = ByteArray(4)
        val headerRead = readUpTo(buffered, header)
        if (headerRead < 4 || !EntropyChecker.isZipArchive(header)) {
            throw IllegalArgumentException("Invalid .ipsw archive: missing ZIP header (PK\\x03\\x04)")
        }
        buffered.reset()

        ZipInputStream(buffered).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                validateZipEntryPath(name)
                if (!entry.isDirectory) {
                    val baseName = name.replace('\\', '/').substringAfterLast('/')
                    if (FIRMWARE_NAME_REGEX.matches(baseName)) {
                        copyBoundedEntryToFile(zis, destFile, MAX_FIRMWARE_ENTRY_BYTES, baseName)
                        zis.closeEntry()
                        return baseName
                    }
                }
                zis.closeEntry()
            }
        }

        throw IllegalArgumentException("No Firmware-* entry found in .ipsw archive")
    }

    private fun validateZipEntryPath(entryName: String) {
        if (entryName.isEmpty() || entryName.contains('\u0000')) {
            throw IllegalArgumentException("Invalid ZIP entry path: '$entryName'")
        }
        if (entryName.startsWith('/') || entryName.startsWith('\\')) {
            throw IllegalArgumentException("Rejected absolute ZIP entry path: '$entryName'")
        }
        val normalized = entryName.replace('\\', '/')
        if (normalized.split('/').any { it == ".." }) {
            throw IllegalArgumentException("Rejected unsafe ZIP entry path (path traversal): '$entryName'")
        }
    }

    private fun copyBoundedEntryToFile(
        zis: ZipInputStream,
        destFile: File,
        maxBytes: Long,
        entryName: String,
    ) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0L
        FileOutputStream(destFile).use { fos ->
            while (true) {
                val n = zis.read(buffer)
                if (n < 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw IllegalArgumentException(
                        "Firmware entry '$entryName' exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)",
                    )
                }
                fos.write(buffer, 0, n)
            }
            fos.flush()
            fos.fd.sync()
        }
    }

    private fun readUpTo(stream: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val n = stream.read(dest, total, dest.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun tryReadUnencryptedOsosPrefix(firmwareFile: File, directory: FwDirectory): ByteArray? {
        val ososEntry = directory.entries.firstOrNull { it.type == "osos" } ?: return null
        return try {
            RandomAccessFile(firmwareFile, "r").use { raf ->
                val fileLen = raf.length()
                val off = ososEntry.devOffset
                if (off < 0L || off >= fileLen) return null
                val available = fileLen - off
                raf.seek(off)

                val probe = ByteArray(minOf(available, 4L).toInt())
                raf.readFully(probe)
                val is8702 = probe.size == 4 &&
                    probe[0] == '8'.code.toByte() &&
                    probe[1] == '7'.code.toByte() &&
                    probe[2] == '0'.code.toByte() &&
                    probe[3] == '2'.code.toByte()

                if (is8702) {
                    if (available < FwToolParser.IMG_HDR_SIZE.toLong()) return null
                    val hdrBytes = ByteArray(FwToolParser.IMG_HDR_SIZE)
                    raf.seek(off)
                    raf.readFully(hdrBytes)
                    val header = FwToolParser.parseImageHeader(hdrBytes, 0)
                    if (header.encrypted) return null
                    val payloadAvailable = available - FwToolParser.IMG_HDR_SIZE.toLong()
                    val toRead = minOf(header.dataSize, payloadAvailable, MAX_OSOS_SCAN_BYTES).toInt()
                    if (toRead <= 0) return null
                    val payload = ByteArray(toRead)
                    raf.readFully(payload)
                    payload
                } else {
                    val toRead = minOf(ososEntry.length, available, MAX_OSOS_SCAN_BYTES).toInt()
                    if (toRead <= 0) return null
                    val raw = ByteArray(toRead)
                    raf.seek(off)
                    raf.readFully(raw)
                    raw
                }
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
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
}
