package dev.liepod.app.importer

import kotlin.math.ln

enum class EntropyVerdict {
    OK,
    LIKELY_ENCRYPTED,
    ENCRYPTED,
    EMPTY_OR_TOO_SMALL,
}

data class EntropyResult(
    val bitsPerByte: Double,
    val asciiStringHits: List<String>,
    val verdict: EntropyVerdict,
    val message: String? = null,
)

/**
 * Pure-Kotlin Shannon entropy and plaintext marker checker for imported `osos` images.
 */
object EntropyChecker {

    const val SAMPLE_WINDOW_BYTES = 0x4000
    const val MIN_SAMPLE_BYTES = 16
    const val ENCRYPTED_THRESHOLD = 7.9
    const val LIKELY_ENCRYPTED_THRESHOLD = 7.5

    private val ZIP_LOCAL_HEADER = byteArrayOf(
        'P'.code.toByte(),
        'K'.code.toByte(),
        0x03,
        0x04,
    )

    private val KNOWN_ASCII_STRINGS = listOf(
        "RTXC",
        "Copyright",
        "Apple",
        "Now Playing",
        "Cover Flow",
    )

    private val KNOWN_ASCII_PATTERNS = KNOWN_ASCII_STRINGS.map {
        it to it.toByteArray(Charsets.US_ASCII)
    }

    private val LN_2 = ln(2.0)

    fun isZipArchive(bytes: ByteArray): Boolean {
        if (bytes.size < ZIP_LOCAL_HEADER.size) return false
        for (i in ZIP_LOCAL_HEADER.indices) {
            if (bytes[i] != ZIP_LOCAL_HEADER[i]) return false
        }
        return true
    }

    /**
     * Computes Shannon entropy over the first 16 KiB (or full buffer if smaller)
     * and scans for known decrypted iPod retailOS ASCII strings.
     *
     * @throws IllegalArgumentException if [bytes] begins with a `.ipsw` ZIP header (`PK\x03\x04`).
     */
    fun analyze(bytes: ByteArray): EntropyResult {
        if (isZipArchive(bytes)) {
            throw IllegalArgumentException(
                "Input looks like a .ipsw ZIP archive (PK\\x03\\x04 header), not a raw osos binary. " +
                    "Use the IPSW importer for base_disk.img, or extract and decrypt osos on an iPod Classic 6G using emCORE.",
            )
        }

        if (bytes.size < MIN_SAMPLE_BYTES) {
            return EntropyResult(
                bitsPerByte = if (bytes.isEmpty()) 0.0 else shannonEntropy(bytes, bytes.size),
                asciiStringHits = findKnownStrings(bytes),
                verdict = EntropyVerdict.EMPTY_OR_TOO_SMALL,
                message = "Firmware buffer is empty or too small (${bytes.size} bytes) to analyze.",
            )
        }

        val sampleLen = minOf(bytes.size, SAMPLE_WINDOW_BYTES)
        val entropy = shannonEntropy(bytes, sampleLen)
        val hits = findKnownStrings(bytes)

        return when {
            entropy >= ENCRYPTED_THRESHOLD -> EntropyResult(
                bitsPerByte = entropy,
                asciiStringHits = hits,
                verdict = EntropyVerdict.ENCRYPTED,
                message = "High entropy (${formatEntropy(entropy)} bits/byte) indicates an encrypted image. " +
                    "Decrypt osos on a real iPod Classic 6G using emCORE before importing.",
            )

            entropy >= LIKELY_ENCRYPTED_THRESHOLD -> EntropyResult(
                bitsPerByte = entropy,
                asciiStringHits = hits,
                verdict = EntropyVerdict.LIKELY_ENCRYPTED,
                message = "Elevated entropy (${formatEntropy(entropy)} bits/byte) suggests this image may still be encrypted or compressed. " +
                    "Verify it was decrypted with emCORE before booting.",
            )

            else -> EntropyResult(
                bitsPerByte = entropy,
                asciiStringHits = hits,
                verdict = EntropyVerdict.OK,
                message = null,
            )
        }
    }

    private fun shannonEntropy(bytes: ByteArray, length: Int): Double {
        if (length <= 0) return 0.0
        val counts = IntArray(256)
        for (i in 0 until length) {
            counts[bytes[i].toInt() and 0xFF]++
        }
        val n = length.toDouble()
        var sum = 0.0
        for (c in counts) {
            if (c > 0) {
                val p = c / n
                sum -= p * (ln(p) / LN_2)
            }
        }
        return if (sum == -0.0) 0.0 else sum
    }

    private fun findKnownStrings(bytes: ByteArray): List<String> {
        val hits = mutableListOf<String>()
        for ((label, pattern) in KNOWN_ASCII_PATTERNS) {
            if (containsBytes(bytes, pattern)) {
                hits += label
            }
        }
        return hits
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val first = needle[0]
        val maxStart = haystack.size - needle.size
        var i = 0
        while (i <= maxStart) {
            if (haystack[i] == first) {
                var matched = true
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            i++
        }
        return false
    }

    private fun formatEntropy(value: Double): String = String.format(java.util.Locale.US, "%.3f", value)
}
