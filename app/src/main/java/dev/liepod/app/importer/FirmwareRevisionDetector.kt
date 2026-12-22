package dev.liepod.app.importer

data class RevisionInfo(
    val label: String,
    val isVerifiedBaseline24_9_1_2: Boolean,
    val warning: String?,
)

/**
 * Detects whether an imported `.ipsw` entry or decrypted `osos` image matches
 * the upstream verified `Firmware-24.9.1.2` (`iPod_24.1.1.2.ipsw`) baseline.
 *
 * Resolution precedence:
 * 1. Explicit `"Firmware-<version>"` marker inside `ososBytes`
 * 2. `"Firmware-<version>"` inside `ipswEntryName`
 * 3. Bare `24.<d>.<d>.<d>[.<d>...]` inside `ososBytes` (only when no `"Firmware-"` match exists)
 * 4. `"iPod_<version>"` inside `ipswEntryName`
 */
object FirmwareRevisionDetector {

    private const val VERIFIED_BUILD = "24.9.1.2"
    private const val VERIFIED_IPSW_VERSION = "24.1.1.2"
    private const val MAX_OSOS_SCAN_BYTES = 16 * 1024 * 1024

    private val FIRMWARE_ENTRY_REGEX = Regex("""Firmware-([0-9]+(?:\.[0-9]+)+)(?![0-9.])""")
    private val IPSW_NAME_REGEX = Regex("""iPod_([0-9]+(?:\.[0-9]+)+)(?=\.ipsw$|[^0-9.]|$)""")
    private val FIRMWARE_PREFIX = "Firmware-".toByteArray(Charsets.US_ASCII)
    private val BARE_BUILD_PREFIX = byteArrayOf('2'.code.toByte(), '4'.code.toByte(), '.'.code.toByte())

    fun detect(ososBytes: ByteArray?, ipswEntryName: String?): RevisionInfo {
        val ososAnchored = ososBytes?.let(::findAnchoredFirmwareInBytes)
        val entryFirmwareMatch = ipswEntryName?.let { FIRMWARE_ENTRY_REGEX.find(it)?.groupValues?.get(1) }
        val ososBare = if (ososAnchored == null && entryFirmwareMatch == null) {
            ososBytes?.let(::findBareBuildInBytes)
        } else {
            null
        }
        val entryIpswMatch = ipswEntryName?.let { IPSW_NAME_REGEX.find(it)?.groupValues?.get(1) }

        val detectedBuild = ososAnchored ?: entryFirmwareMatch ?: ososBare
        if (detectedBuild == VERIFIED_BUILD) {
            return RevisionInfo(
                label = "Firmware-$VERIFIED_BUILD",
                isVerifiedBaseline24_9_1_2 = true,
                warning = null,
            )
        }

        if (detectedBuild == null && entryIpswMatch == VERIFIED_IPSW_VERSION) {
            return RevisionInfo(
                label = "iPod_$VERIFIED_IPSW_VERSION (Firmware-$VERIFIED_BUILD)",
                isVerifiedBaseline24_9_1_2 = true,
                warning = null,
            )
        }

        val label = when {
            detectedBuild != null -> "Firmware-$detectedBuild"
            entryIpswMatch != null -> "iPod_$entryIpswMatch"
            !ipswEntryName.isNullOrBlank() -> ipswEntryName.substringAfterLast('/')
            else -> "Unknown"
        }

        val warning = if (label == "Unknown") {
            "Could not determine firmware revision. Upstream qemu-ipod-classic is only verified with " +
                "Firmware-$VERIFIED_BUILD (iPod_$VERIFIED_IPSW_VERSION.ipsw)."
        } else {
            "Unverified firmware revision ($label). Upstream qemu-ipod-classic is only verified with " +
                "Firmware-$VERIFIED_BUILD (iPod_$VERIFIED_IPSW_VERSION.ipsw); container offsets, " +
                "osos load address, or SM1 IRAM1 addresses may differ."
        }

        return RevisionInfo(
            label = label,
            isVerifiedBaseline24_9_1_2 = false,
            warning = warning,
        )
    }

    private fun findAnchoredFirmwareInBytes(bytes: ByteArray): String? {
        val limit = minOf(bytes.size, MAX_OSOS_SCAN_BYTES)
        val prefixLen = FIRMWARE_PREFIX.size
        var i = 0
        while (i + prefixLen + 3 <= limit) {
            if (matchesPrefix(bytes, i, FIRMWARE_PREFIX)) {
                val parsed = parseDottedVersionFrom(bytes, i + prefixLen, limit, minParts = 2, checkLeadingBoundary = false)
                if (parsed != null) return parsed
            }
            i++
        }
        return null
    }

    private fun findBareBuildInBytes(bytes: ByteArray): String? {
        val limit = minOf(bytes.size, MAX_OSOS_SCAN_BYTES)
        var i = 0
        while (i + 7 <= limit) {
            if (matchesPrefix(bytes, i, BARE_BUILD_PREFIX)) {
                val parsed = parseDottedVersionFrom(bytes, i, limit, minParts = 4, checkLeadingBoundary = true)
                if (parsed != null) return parsed
            }
            i++
        }
        return null
    }

    private fun parseDottedVersionFrom(
        bytes: ByteArray,
        start: Int,
        limit: Int,
        minParts: Int,
        checkLeadingBoundary: Boolean,
    ): String? {
        if (checkLeadingBoundary && start > 0 && isDigitOrDot(bytes[start - 1])) return null

        val sb = StringBuilder()
        var pos = start
        var parts = 0

        while (true) {
            val segStart = pos
            while (pos < limit && isDigit(bytes[pos])) {
                sb.append((bytes[pos].toInt() and 0xFF).toChar())
                pos++
            }
            val segLen = pos - segStart
            if (segLen == 0 || segLen > 4) return null
            parts++

            if (pos < limit && bytes[pos] == '.'.code.toByte()) {
                // Reject trailing dots or dots followed by non-digits (e.g., "24.9.1.2.foo").
                if (pos + 1 >= limit || !isDigit(bytes[pos + 1])) return null
                sb.append('.')
                pos++
            } else {
                break
            }
        }

        if (parts < minParts) return null
        // Require a non-digit, non-dot trailing boundary.
        if (pos < limit && isDigitOrDot(bytes[pos])) return null
        return sb.toString()
    }

    private fun matchesPrefix(bytes: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        for (j in prefix.indices) {
            if (bytes[offset + j] != prefix[j]) return false
        }
        return true
    }

    private fun isDigit(b: Byte): Boolean {
        val c = b.toInt() and 0xFF
        return c in '0'.code..'9'.code
    }

    private fun isDigitOrDot(b: Byte): Boolean {
        val c = b.toInt() and 0xFF
        return c in '0'.code..'9'.code || c == '.'.code
    }
}
