package com.example.engine.voicejournal.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * Pure Android SDK (`MediaCodec` + `MediaMuxer`) AAC-LC compressor converting uncompressed
 * mono 16-bit PCM WAV files into lightweight `.m4a` containers (~360 KB/minute at 48 kbps)
 * for fast cloud uploads.
 *
 * Gracefully falls back to returning the original [wavFile] if the device's hardware/software
 * AAC encoder fails or produces an invalid output file.
 */
object AudioCompressor {

    private const val TAG = "AudioCompressor"
    const val DEFAULT_BITRATE_BPS = 48_000
    private const val TIMEOUT_US = 10_000L
    private const val MAX_OUTPUT_POLL_RETRIES_AFTER_EOS = 250

    suspend fun compressWavToM4a(
        wavFile: File,
        outputFile: File,
        bitrateBps: Int = DEFAULT_BITRATE_BPS
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() == 0L) {
            return@withContext Result.failure(IllegalArgumentException("WAV file is missing or empty."))
        }

        val info = SilenceTrimmer.inspectAudioFile(wavFile)
        if (info.bitsPerSample != 16 || info.dataSizeBytes <= 0L) {
            Log.w(TAG, "Unsupported WAV parameters; falling back to original WAV")
            return@withContext Result.success(wavFile)
        }

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var inputStream: BufferedInputStream? = null

        try {
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) {
                outputFile.delete()
            }

            val bytesPerSample = info.bitsPerSample / 8
            val maxInputBufferSize = (info.sampleRateHz * info.channels * bytesPerSample) / 5 // ~200 ms

            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                info.sampleRateHz,
                info.channels
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBufferSize)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            inputStream = BufferedInputStream(FileInputStream(wavFile), 32 * 1024)
            skipFully(inputStream, info.dataOffsetBytes)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var remainingBytes = info.dataSizeBytes
            var totalSamplesFed = 0L
            var eosPollRetries = 0
            var readScratch = ByteArray(16 * 1024)

            while (!outputDone) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = encoder.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            val chunkCapacity = min(
                                inputBuffer.remaining().toLong(),
                                remainingBytes
                            ).toInt()

                            if (chunkCapacity <= 0) {
                                val ptsUs = (totalSamplesFed * 1_000_000L) / info.sampleRateHz
                                encoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    ptsUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                if (readScratch.size < chunkCapacity) {
                                    readScratch = ByteArray(chunkCapacity)
                                }
                                val read = inputStream.read(readScratch, 0, chunkCapacity)
                                if (read <= 0) {
                                    val ptsUs = (totalSamplesFed * 1_000_000L) / info.sampleRateHz
                                    encoder.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        0,
                                        ptsUs,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val alignedRead = read - (read % (bytesPerSample * info.channels))
                                    if (alignedRead > 0) {
                                        inputBuffer.put(readScratch, 0, alignedRead)
                                        val ptsUs = (totalSamplesFed * 1_000_000L) / info.sampleRateHz
                                        val samplesInChunk = alignedRead / (bytesPerSample * info.channels)
                                        totalSamplesFed += samplesInChunk
                                        remainingBytes -= read
                                        encoder.queueInputBuffer(inputIndex, 0, alignedRead, ptsUs, 0)
                                    } else {
                                        remainingBytes = 0L
                                        val ptsUs = (totalSamplesFed * 1_000_000L) / info.sampleRateHz
                                        encoder.queueInputBuffer(
                                            inputIndex,
                                            0,
                                            0,
                                            ptsUs,
                                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                        )
                                        inputDone = true
                                    }
                                }
                            }
                        }
                    }
                }

                // Drain encoded AAC output buffers
                val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            eosPollRetries++
                            if (eosPollRetries > MAX_OUTPUT_POLL_RETRIES_AFTER_EOS) {
                                outputDone = true
                            }
                        }
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "Output format changed twice during AAC encoding." }
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outputIndex >= 0 -> {
                        eosPollRetries = 0
                        val encodedData = encoder.getOutputBuffer(outputIndex)
                        if (encodedData != null) {
                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isCodecConfig && bufferInfo.size > 0 && muxerStarted) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(outputIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (!muxerStarted || !outputFile.exists() || outputFile.length() == 0L) {
                Log.w(TAG, "Encoded M4A file is empty; falling back to original WAV")
                runCatching { outputFile.delete() }
                return@withContext Result.success(wavFile)
            }

            Result.success(outputFile)
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { outputFile.delete() }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AAC compression failed; falling back to original WAV: ${e.message}", e)
            runCatching { outputFile.delete() }
            Result.success(wavFile)
        } finally {
            runCatching { inputStream?.close() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    private fun skipFully(stream: BufferedInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped <= 0L) {
                if (stream.read() == -1) break
                remaining -= 1L
            } else {
                remaining -= skipped
            }
        }
    }
}
