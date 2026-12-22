package dev.liepod.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import java.util.Locale

/**
 * In-process Android `MediaMetadataRetriever` / `MediaExtractor` / `MediaCodec`
 * bridge invoked synchronously from QEMU's worker pthread via JNI in `ipod_jni.c`.
 *
 * Class and method names/signatures must match `native/jni/ipod_jni.c`:
 * - `probeTag(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;`
 * - `decodeToPcm(Ljava/lang/String;)[B`
 */
object MediaCodecAudioDecoder {

    /**
     * Hard cap on decoded PCM output (64 MiB ≈ 6.3 min @ 44.1 kHz stereo s16le)
     * so corrupt or pathological tracks cannot OOM the `:emu` process.
     */
    const val MAX_PCM_BYTES = 64 * 1024 * 1024

    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val MAX_IDLE_SPINS_BEFORE_EOS = 2_000
    private const val MAX_IDLE_SPINS_AFTER_EOS = 200

    /**
     * Maps `"title"`, `"artist"`, and `"album"` to `MediaMetadataRetriever` keys.
     * Returns `""` for unknown keys, unreadable files, or any retriever failure.
     */
    fun probeTag(path: String, key: String): String {
        if (path.isBlank() || key.isBlank()) {
            return ""
        }

        val metadataKey = when (key.lowercase(Locale.US)) {
            "title" -> MediaMetadataRetriever.METADATA_KEY_TITLE
            "artist" -> MediaMetadataRetriever.METADATA_KEY_ARTIST
            "album" -> MediaMetadataRetriever.METADATA_KEY_ALBUM
            else -> return ""
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            retriever.extractMetadata(metadataKey).orEmpty()
        } catch (_: Exception) {
            ""
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // Ignore release errors from vendor metadata extractors.
            }
        }
    }

    /**
     * Decodes the first `audio/` track in [path] (e.g., MP3 or AAC/M4A) into
     * 44.1 kHz, 16-bit signed little-endian stereo PCM, capped at [MAX_PCM_BYTES].
     *
     * Returns `null` on missing/corrupt files, unsupported codecs or PCM encodings,
     * zero-length output, or any decoder failure.
     */
    fun decodeToPcm(path: String): ByteArray? {
        if (path.isBlank()) {
            return null
        }

        val sourceFile = File(path)
        if (!sourceFile.isFile || !sourceFile.canRead()) {
            return null
        }

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var codecStarted = false

        try {
            extractor = MediaExtractor()
            extractor.setDataSource(path)

            val trackIndex = findFirstAudioTrack(extractor)
            if (trackIndex < 0) {
                return null
            }

            val trackFormat = extractor.getTrackFormat(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            if (!mime.startsWith("audio/")) {
                return null
            }

            var sampleRate = trackFormat.getIntOrDefault(MediaFormat.KEY_SAMPLE_RATE, 0)
            var channelCount = trackFormat.getIntOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 0)
            var pcmEncoding = trackFormat.getIntOrDefault(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT) {
                return null
            }

            extractor.selectTrack(trackIndex)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()
            codecStarted = true

            val bufferInfo = MediaCodec.BufferInfo()
            val outputStream = ByteArrayOutputStream()
            var sawInputEos = false
            var sawOutputEos = false
            var totalBytes = 0
            var idleSpins = 0

            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inputIndex = codec.dequeueInputBuffer(0L)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex) ?: return null
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            sawInputEos = true
                        } else {
                            val presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                sampleSize,
                                presentationTimeUs,
                                0,
                            )
                            extractor.advance()
                            idleSpins = 0
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        idleSpins++
                        val maxSpins = if (sawInputEos) {
                            MAX_IDLE_SPINS_AFTER_EOS
                        } else {
                            MAX_IDLE_SPINS_BEFORE_EOS
                        }
                        if (idleSpins >= maxSpins) {
                            return null
                        }
                    }

                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleSpins = 0
                        val newFormat = codec.outputFormat
                        if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (newFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = newFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT) {
                            return null
                        }
                    }

                    outputIndex >= 0 -> {
                        idleSpins = 0
                        try {
                            val offset = bufferInfo.offset
                            val size = bufferInfo.size
                            if (size < 0) {
                                return null
                            }

                            val isCodecConfig =
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (size > 0 && !isCodecConfig) {
                                if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT ||
                                    sampleRate <= 0 ||
                                    channelCount <= 0
                                ) {
                                    return null
                                }

                                val outBuf = codec.getOutputBuffer(outputIndex)
                                if (outBuf != null) {
                                    val capacity = outBuf.capacity()
                                    if (offset < 0 || offset > capacity || size > capacity - offset) {
                                        return null
                                    }

                                    outBuf.order(ByteOrder.LITTLE_ENDIAN)
                                    outBuf.clear()
                                    outBuf.position(offset)
                                    outBuf.limit(offset + size)

                                    val sampleCount = size / PcmResampler.BYTES_PER_SAMPLE
                                    if (sampleCount > 0) {
                                        val samples = ShortArray(sampleCount)
                                        outBuf.asShortBuffer().get(samples)

                                        val resampled = PcmResampler.toStereo44100(
                                            src = samples,
                                            srcRate = sampleRate,
                                            srcChannels = channelCount,
                                        )

                                        val remaining = MAX_PCM_BYTES - totalBytes
                                        if (remaining < PcmResampler.BYTES_PER_FRAME) {
                                            sawOutputEos = true
                                        } else {
                                            val toWrite = minOf(resampled.size, remaining)
                                            val alignedWrite =
                                                toWrite - (toWrite % PcmResampler.BYTES_PER_FRAME)
                                            if (alignedWrite > 0) {
                                                outputStream.write(resampled, 0, alignedWrite)
                                                totalBytes += alignedWrite
                                            }
                                            if (resampled.size >= remaining) {
                                                sawOutputEos = true
                                            }
                                        }
                                    }
                                }
                            }

                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                        } finally {
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (totalBytes <= 0) {
                return null
            }
            return outputStream.toByteArray()
        } catch (_: Exception) {
            return null
        } finally {
            if (codec != null) {
                if (codecStarted) {
                    try {
                        codec.stop()
                    } catch (_: Exception) {
                        // Ignore stop failure so release() still runs.
                    }
                }
                try {
                    codec.release()
                } catch (_: Exception) {
                    // Ignore release failure.
                }
            }
            if (extractor != null) {
                try {
                    extractor.release()
                } catch (_: Exception) {
                    // Ignore release failure.
                }
            }
        }
    }

    private fun findFirstAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    // MediaFormat.getInteger(key, default) requires API 29; minSdk is 28.
    private fun MediaFormat.getIntOrDefault(key: String, default: Int): Int {
        return if (containsKey(key)) getInteger(key) else default
    }
}
