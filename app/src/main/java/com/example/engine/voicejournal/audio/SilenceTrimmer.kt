package com.example.engine.voicejournal.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Configuration parameters controlling thinking-pause silence trimming.
 */
data class SilenceTrimConfig(
    val enabled: Boolean = true,
    val minSilenceMs: Int = 1200,
    val keepPaddingMs: Int = 300,
    val rmsThreshold: Float = 0.025f,
    val sampleRateHz: Int = 16_000,
    val edgePaddingMs: Int = 200,
    val microBurstMaxMs: Int = 100,
    val useAdaptiveNoiseFloor: Boolean = true
)

/**
 * Summary returned after trimming or wrapping an audio recording into a standard WAV file.
 */
data class TrimResult(
    val outputWavFile: File,
    val originalDurationMs: Long,
    val trimmedDurationMs: Long,
    val removedSilenceMs: Long,
    val speechSegmentCount: Int
)

/**
 * Structured failures produced by [SilenceTrimmer].
 */
sealed class TrimFailure(message: String) : Exception(message) {
    class NoSpeechDetected(message: String = "No speech detected in recording.") : TrimFailure(message)
    class InvalidAudio(message: String) : TrimFailure(message)
}

/**
 * Metadata extracted from a RIFF/WAVE header or assumed for raw PCM input.
 */
data class WavStreamInfo(
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffsetBytes: Long,
    val dataSizeBytes: Long,
    val isWavHeaderPresent: Boolean
)

/**
 * Deterministic, pure-Kotlin streaming RMS silence trimmer tailored for personal journaling
 * and Bengali/English speech (preserving soft consonants and aspirated sounds such as শ, হ, ফ, থ).
 *
 * Operates strictly in streaming 20 ms chunks across two disk passes so multi-minute recordings
 * never load raw PCM audio into JVM heap memory.
 */
object SilenceTrimmer {

    const val DEFAULT_SAMPLE_RATE_HZ = 16_000
    const val CHANNELS_MONO = 1
    const val BITS_PER_SAMPLE_16 = 16
    const val WAV_HEADER_SIZE_BYTES = 44
    private const val FRAME_DURATION_MS = 20
    private const val MIN_REQUIRED_SPEECH_MS = 400L
    private const val MAX_ADAPTIVE_NOISE_FLOOR = 0.06f
    private const val ADAPTIVE_FLOOR_MULTIPLIER = 1.8f
    private const val ADAPTIVE_FLOOR_MAX_BOOST = 0.03f
    private const val NOISE_FLOOR_SAMPLE_WINDOW_MS = 2000

    /**
     * Trims long thinking pauses from a 16 kHz mono 16-bit raw PCM or WAV file, writing a valid
     * RIFF/WAVE file to [outputWavFile].
     *
     * When [config.enabled] is `false`, performs a zero-cut streaming wrap into [outputWavFile].
     */
    suspend fun trim(
        inputFile: File,
        outputWavFile: File,
        config: SilenceTrimConfig = SilenceTrimConfig()
    ): Result<TrimResult> = withContext(Dispatchers.IO) {
        if (!inputFile.exists() || inputFile.length() == 0L) {
            return@withContext Result.failure(TrimFailure.InvalidAudio("Input audio file is missing or empty."))
        }

        val streamInfo = inspectAudioFile(inputFile, config.sampleRateHz)
        if (streamInfo.channels != CHANNELS_MONO || streamInfo.bitsPerSample != BITS_PER_SAMPLE_16) {
            return@withContext Result.failure(
                TrimFailure.InvalidAudio(
                    "Unsupported audio format: ${streamInfo.channels}ch ${streamInfo.bitsPerSample}-bit."
                )
            )
        }

        val bytesPerSample = streamInfo.bitsPerSample / 8
        val bytesPerSecond = streamInfo.sampleRateHz * streamInfo.channels * bytesPerSample
        if (bytesPerSecond <= 0 || streamInfo.dataSizeBytes < bytesPerSample) {
            return@withContext Result.failure(TrimFailure.InvalidAudio("Recording contains no PCM frames."))
        }

        val originalDurationMs = (streamInfo.dataSizeBytes * 1000L) / bytesPerSecond

        // Zero-cut bypass when trimming is disabled
        if (!config.enabled) {
            return@withContext try {
                copyToWavFile(inputFile, streamInfo, outputWavFile)
                Result.success(
                    TrimResult(
                        outputWavFile = outputWavFile,
                        originalDurationMs = originalDurationMs,
                        trimmedDurationMs = originalDurationMs,
                        removedSilenceMs = 0L,
                        speechSegmentCount = if (originalDurationMs >= MIN_REQUIRED_SPEECH_MS) 1 else 0
                    )
                )
            } catch (e: Exception) {
                outputWavFile.delete()
                Result.failure(e)
            }
        }

        val samplesPerFrame = (streamInfo.sampleRateHz * FRAME_DURATION_MS) / 1000
        val bytesPerFrame = samplesPerFrame * bytesPerSample
        if (bytesPerFrame <= 0) {
            return@withContext Result.failure(TrimFailure.InvalidAudio("Invalid frame size computed."))
        }

        val totalFrames = ((streamInfo.dataSizeBytes + bytesPerFrame - 1) / bytesPerFrame).toInt()
        if (totalFrames <= 0) {
            return@withContext Result.failure(TrimFailure.NoSpeechDetected())
        }

        // Pass 1: Streaming frame RMS calculation (compact float array: ~4 bytes per 20ms frame)
        val frameRms = FloatArray(totalFrames)
        val frameBuffer = ByteArray(bytesPerFrame)
        var framesRead = 0
        var remainingBytes = streamInfo.dataSizeBytes

        BufferedInputStream(FileInputStream(inputFile), 32 * 1024).use { bis ->
            skipFully(bis, streamInfo.dataOffsetBytes)
            while (remainingBytes > 0L && framesRead < totalFrames) {
                if (framesRead % 64 == 0) coroutineContext.ensureActive()
                val toRead = min(bytesPerFrame.toLong(), remainingBytes).toInt()
                val read = readFully(bis, frameBuffer, toRead)
                if (read <= 0) break
                frameRms[framesRead] = computeNormalizedRms(frameBuffer, read)
                framesRead++
                remainingBytes -= read
            }
        }

        if (framesRead == 0) {
            return@withContext Result.failure(TrimFailure.NoSpeechDetected())
        }

        val minSilenceMs = config.minSilenceMs.coerceIn(500, 4000)
        val keepPaddingMs = config.keepPaddingMs.coerceIn(100, 800)
        val baseThreshold = config.rmsThreshold.coerceIn(0.005f, 0.15f)
        val edgePaddingMs = config.edgePaddingMs.coerceIn(150, 250)
        val microBurstMaxFrames = (config.microBurstMaxMs.coerceAtLeast(0) / FRAME_DURATION_MS).coerceAtLeast(1)

        val effectiveThreshold = if (config.useAdaptiveNoiseFloor) {
            val noiseFloor = estimateAmbientNoiseFloor(frameRms, framesRead)
            val adaptive = min(noiseFloor * ADAPTIVE_FLOOR_MULTIPLIER, baseThreshold + ADAPTIVE_FLOOR_MAX_BOOST)
            max(baseThreshold, adaptive).coerceIn(0.005f, 0.15f)
        } else {
            baseThreshold
        }

        // Raw activity classification
        val isActive = BooleanArray(framesRead) { idx -> frameRms[idx] >= effectiveThreshold }

        // Micro-burst filter: suppress isolated clicks/pops shorter than ~100 ms surrounded by silence
        suppressMicroBursts(isActive, microBurstMaxFrames)

        // Check total raw speech duration before padding
        var activeFrameCount = 0
        for (idx in 0 until framesRead) {
            if (isActive[idx]) activeFrameCount++
        }
        val activeSpeechDurationMs = activeFrameCount.toLong() * FRAME_DURATION_MS
        if (activeSpeechDurationMs < MIN_REQUIRED_SPEECH_MS) {
            return@withContext Result.failure(
                TrimFailure.NoSpeechDetected(
                    "Only ${activeSpeechDurationMs}ms of speech detected (minimum ${MIN_REQUIRED_SPEECH_MS}ms required)."
                )
            )
        }

        // Build keep mask honoring hysteresis/hangover, interior keep-padding, and edge padding
        val minSilenceFrames = (minSilenceMs / FRAME_DURATION_MS).coerceAtLeast(1)
        val rawKeepPadFrames = (keepPaddingMs / FRAME_DURATION_MS).coerceAtLeast(1)
        // Ensure preserved interior pause never exceeds minSilenceMs
        val keepPadFrames = min(rawKeepPadFrames, ((minSilenceFrames - 1) / 2).coerceAtLeast(1))
        val edgePadFrames = (edgePaddingMs / FRAME_DURATION_MS).coerceAtLeast(1)

        val keepMask = BooleanArray(framesRead)
        val firstActive = isActive.indexOfFirst { it }
        val lastActive = isActive.indexOfLast { it }

        val startKeep = (firstActive - edgePadFrames).coerceAtLeast(0)
        val endKeep = (lastActive + edgePadFrames).coerceAtMost(framesRead - 1)

        // Start by keeping all frames inside the outer padded speech envelope
        for (i in startKeep..endKeep) {
            keepMask[i] = true
        }

        // Count speech segments & cut only interior silence runs exceeding minSilenceMs
        var speechSegmentCount = 0
        var idx = firstActive
        while (idx <= lastActive) {
            if (isActive[idx]) {
                speechSegmentCount++
                while (idx <= lastActive && isActive[idx]) idx++
            } else {
                val silenceStart = idx
                while (idx <= lastActive && !isActive[idx]) idx++
                val silenceEnd = idx - 1
                val silenceLength = silenceEnd - silenceStart + 1
                if (silenceLength > minSilenceFrames) {
                    val trimStart = silenceStart + keepPadFrames
                    val trimEnd = silenceEnd - keepPadFrames
                    for (t in trimStart..trimEnd) {
                        if (t in 0 until framesRead) {
                            keepMask[t] = false
                        }
                    }
                }
            }
        }

        // Pass 2: Streaming write of kept frames into valid RIFF/WAVE output file
        var writtenBytes = 0L
        try {
            outputWavFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(outputWavFile), 32 * 1024).use { bos ->
                // Placeholder 44-byte WAV header
                bos.write(buildWavHeader(streamInfo.sampleRateHz, CHANNELS_MONO, BITS_PER_SAMPLE_16, 0L))

                BufferedInputStream(FileInputStream(inputFile), 32 * 1024).use { bis ->
                    skipFully(bis, streamInfo.dataOffsetBytes)
                    var frameIdx = 0
                    var bytesLeft = streamInfo.dataSizeBytes
                    while (bytesLeft > 0L && frameIdx < framesRead) {
                        if (frameIdx % 64 == 0) coroutineContext.ensureActive()
                        val toRead = min(bytesPerFrame.toLong(), bytesLeft).toInt()
                        val read = readFully(bis, frameBuffer, toRead)
                        if (read <= 0) break
                        if (keepMask[frameIdx]) {
                            bos.write(frameBuffer, 0, read)
                            writtenBytes += read
                        }
                        frameIdx++
                        bytesLeft -= read
                    }
                }
                bos.flush()
            }

            // Patch exact RIFF/data chunk sizes in place
            patchWavHeaderSizes(outputWavFile, writtenBytes)
        } catch (e: Exception) {
            outputWavFile.delete()
            return@withContext Result.failure(e)
        }

        val trimmedDurationMs = (writtenBytes * 1000L) / bytesPerSecond
        val removedSilenceMs = (originalDurationMs - trimmedDurationMs).coerceAtLeast(0L)

        Result.success(
            TrimResult(
                outputWavFile = outputWavFile,
                originalDurationMs = originalDurationMs,
                trimmedDurationMs = trimmedDurationMs,
                removedSilenceMs = removedSilenceMs,
                speechSegmentCount = speechSegmentCount.coerceAtLeast(1)
            )
        )
    }

    /**
     * Wraps a raw 16-bit mono PCM file directly into a standard RIFF/WAVE file in streaming chunks.
     */
    suspend fun wrapPcmToWav(
        pcmFile: File,
        outputWavFile: File,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(pcmFile.exists() && pcmFile.length() > 0L) {
                "Raw PCM file is missing or empty."
            }
            val dataSize = pcmFile.length()
            outputWavFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(outputWavFile), 32 * 1024).use { bos ->
                bos.write(buildWavHeader(sampleRateHz, CHANNELS_MONO, BITS_PER_SAMPLE_16, dataSize))
                BufferedInputStream(FileInputStream(pcmFile), 32 * 1024).use { bis ->
                    val buffer = ByteArray(16 * 1024)
                    var read: Int
                    while (bis.read(buffer).also { read = it } != -1) {
                        coroutineContext.ensureActive()
                        bos.write(buffer, 0, read)
                    }
                }
                bos.flush()
            }
            outputWavFile
        }
    }

    /**
     * Reads WAV header metadata if present, otherwise assumes headerless mono 16-bit PCM.
     */
    fun inspectAudioFile(file: File, fallbackSampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ): WavStreamInfo {
        val fileLength = file.length()
        if (fileLength < WAV_HEADER_SIZE_BYTES) {
            return WavStreamInfo(
                sampleRateHz = fallbackSampleRateHz,
                channels = CHANNELS_MONO,
                bitsPerSample = BITS_PER_SAMPLE_16,
                dataOffsetBytes = 0L,
                dataSizeBytes = fileLength,
                isWavHeaderPresent = false
            )
        }

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val riff = ByteArray(4)
                val wave = ByteArray(4)
                raf.readFully(riff)
                raf.seek(8)
                raf.readFully(wave)
                val isWav = String(riff, Charsets.US_ASCII) == "RIFF" &&
                    String(wave, Charsets.US_ASCII) == "WAVE"
                if (!isWav) {
                    return WavStreamInfo(
                        sampleRateHz = fallbackSampleRateHz,
                        channels = CHANNELS_MONO,
                        bitsPerSample = BITS_PER_SAMPLE_16,
                        dataOffsetBytes = 0L,
                        dataSizeBytes = fileLength,
                        isWavHeaderPresent = false
                    )
                }

                var sampleRate = fallbackSampleRateHz
                var channels = CHANNELS_MONO
                var bitsPerSample = BITS_PER_SAMPLE_16
                var dataOffset = 44L
                var dataSize = (fileLength - 44L).coerceAtLeast(0L)

                var pos = 12L
                val chunkHeader = ByteArray(8)
                while (pos + 8L <= fileLength) {
                    raf.seek(pos)
                    raf.readFully(chunkHeader)
                    val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                    val chunkSize = readUInt32LE(chunkHeader, 4)
                    val payloadPos = pos + 8L

                    when (chunkId) {
                        "fmt " -> {
                            if (payloadPos + 16L <= fileLength) {
                                val fmtBytes = ByteArray(16)
                                raf.seek(payloadPos)
                                raf.readFully(fmtBytes)
                                channels = readUInt16LE(fmtBytes, 2).coerceAtLeast(1)
                                sampleRate = readUInt32LE(fmtBytes, 4).toInt().coerceAtLeast(8000)
                                bitsPerSample = readUInt16LE(fmtBytes, 14).coerceAtLeast(8)
                            }
                        }
                        "data" -> {
                            dataOffset = payloadPos
                            dataSize = if (chunkSize in 1L..(fileLength - payloadPos)) {
                                chunkSize
                            } else {
                                (fileLength - payloadPos).coerceAtLeast(0L)
                            }
                            break
                        }
                    }

                    val paddedChunkSize = chunkSize + (chunkSize and 1L)
                    if (paddedChunkSize <= 0L) break
                    pos = payloadPos + paddedChunkSize
                }

                WavStreamInfo(
                    sampleRateHz = sampleRate,
                    channels = channels,
                    bitsPerSample = bitsPerSample,
                    dataOffsetBytes = dataOffset,
                    dataSizeBytes = dataSize,
                    isWavHeaderPresent = true
                )
            }
        } catch (_: Exception) {
            WavStreamInfo(
                sampleRateHz = fallbackSampleRateHz,
                channels = CHANNELS_MONO,
                bitsPerSample = BITS_PER_SAMPLE_16,
                dataOffsetBytes = 0L,
                dataSizeBytes = fileLength,
                isWavHeaderPresent = false
            )
        }
    }

    fun buildWavHeader(
        sampleRateHz: Int,
        channels: Int,
        bitsPerSample: Int,
        dataSizeBytes: Long
    ): ByteArray {
        val safeDataSize = dataSizeBytes.coerceIn(0L, 0xFFFFFFFFL - 36L)
        val totalDataLen = safeDataSize + 36L
        val byteRate = sampleRateHz.toLong() * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8))

        return ByteArray(WAV_HEADER_SIZE_BYTES).also { h ->
            h[0] = 'R'.code.toByte()
            h[1] = 'I'.code.toByte()
            h[2] = 'F'.code.toByte()
            h[3] = 'F'.code.toByte()
            writeUInt32LE(h, 4, totalDataLen)
            h[8] = 'W'.code.toByte()
            h[9] = 'A'.code.toByte()
            h[10] = 'V'.code.toByte()
            h[11] = 'E'.code.toByte()
            h[12] = 'f'.code.toByte()
            h[13] = 'm'.code.toByte()
            h[14] = 't'.code.toByte()
            h[15] = ' '.code.toByte()
            writeUInt32LE(h, 16, 16L) // PCM subchunk size
            writeUInt16LE(h, 20, 1) // AudioFormat = PCM
            writeUInt16LE(h, 22, channels)
            writeUInt32LE(h, 24, sampleRateHz.toLong())
            writeUInt32LE(h, 28, byteRate)
            writeUInt16LE(h, 32, blockAlign)
            writeUInt16LE(h, 34, bitsPerSample)
            h[36] = 'd'.code.toByte()
            h[37] = 'a'.code.toByte()
            h[38] = 't'.code.toByte()
            h[39] = 'a'.code.toByte()
            writeUInt32LE(h, 40, safeDataSize)
        }
    }

    private fun patchWavHeaderSizes(wavFile: File, dataSizeBytes: Long) {
        val safeDataSize = dataSizeBytes.coerceIn(0L, 0xFFFFFFFFL - 36L)
        val riffSize = safeDataSize + 36L
        val buf = ByteArray(4)
        RandomAccessFile(wavFile, "rw").use { raf ->
            raf.seek(4)
            writeUInt32LE(buf, 0, riffSize)
            raf.write(buf)
            raf.seek(40)
            writeUInt32LE(buf, 0, safeDataSize)
            raf.write(buf)
        }
    }

    private suspend fun copyToWavFile(
        inputFile: File,
        streamInfo: WavStreamInfo,
        outputWavFile: File
    ) {
        outputWavFile.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(outputWavFile), 32 * 1024).use { bos ->
            bos.write(
                buildWavHeader(
                    streamInfo.sampleRateHz,
                    streamInfo.channels,
                    streamInfo.bitsPerSample,
                    streamInfo.dataSizeBytes
                )
            )
            BufferedInputStream(FileInputStream(inputFile), 32 * 1024).use { bis ->
                skipFully(bis, streamInfo.dataOffsetBytes)
                val buffer = ByteArray(16 * 1024)
                var remaining = streamInfo.dataSizeBytes
                while (remaining > 0L) {
                    coroutineContext.ensureActive()
                    val toRead = min(buffer.size.toLong(), remaining).toInt()
                    val read = bis.read(buffer, 0, toRead)
                    if (read == -1) break
                    bos.write(buffer, 0, read)
                    remaining -= read
                }
            }
            bos.flush()
        }
    }

    private fun estimateAmbientNoiseFloor(frameRms: FloatArray, frameCount: Int): Float {
        if (frameCount <= 0) return 0f
        // Primary estimate: 15th percentile of the first ~2 seconds
        val initialWindow = min(frameCount, NOISE_FLOOR_SAMPLE_WINDOW_MS / FRAME_DURATION_MS)
        val initialSample = frameRms.copyOfRange(0, initialWindow)
        initialSample.sort()
        val p15Initial = initialSample[((initialWindow - 1) * 0.15f).roundToInt().coerceIn(0, initialWindow - 1)]

        // Secondary global quiet-frame estimate (strided sample across whole clip to avoid large sort)
        val maxSamples = 256
        val stride = max(1, frameCount / maxSamples)
        val sampleList = FloatArray((frameCount + stride - 1) / stride)
        var sCount = 0
        var i = 0
        while (i < frameCount && sCount < sampleList.size) {
            sampleList[sCount++] = frameRms[i]
            i += stride
        }
        sampleList.sort(0, sCount)
        val p15Global = if (sCount > 0) {
            sampleList[((sCount - 1) * 0.15f).roundToInt().coerceIn(0, sCount - 1)]
        } else {
            p15Initial
        }

        return min(p15Initial, p15Global).coerceIn(0f, MAX_ADAPTIVE_NOISE_FLOOR)
    }

    private fun suppressMicroBursts(isActive: BooleanArray, maxBurstFrames: Int) {
        if (maxBurstFrames <= 0) return
        var i = 0
        val n = isActive.size
        while (i < n) {
            if (isActive[i]) {
                val start = i
                while (i < n && isActive[i]) i++
                val burstLen = i - start
                if (burstLen < maxBurstFrames) {
                    val leftSilent = start == 0 || !isActive[start - 1]
                    val rightSilent = i == n || !isActive[i]
                    if (leftSilent && rightSilent) {
                        for (j in start until i) {
                            isActive[j] = false
                        }
                    }
                }
            } else {
                i++
            }
        }
    }

    internal fun computeNormalizedRms(bytes: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var idx = 0
        while (idx + 1 < length) {
            val lo = bytes[idx].toInt() and 0xFF
            val hi = bytes[idx + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            idx += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        return (rms / 32768.0).toFloat().coerceIn(0f, 1f)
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

    private fun readFully(stream: BufferedInputStream, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = stream.read(buffer, total, length - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun writeUInt16LE(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeUInt32LE(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value and 0xFFL).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
