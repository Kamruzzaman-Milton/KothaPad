package com.example.engine.voicejournal.qwen

import com.example.engine.voicejournal.audio.SilenceTrimmer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * Pure-Kotlin helpers for Bengali transcript hygiene and overlapping-window chunk stitching.
 */
object Qwen3AudioHelpers {

    private val PUNCTUATION_TRIM_REGEX = Regex("[।,?!.;:\\-—\"'()\\[\\]{}]+$")
    private val MULTI_SPACE_REGEX = Regex("[ \\t\\x0B\\f\\r]+")
    private const val MAX_OVERLAP_WORDS = 6

    /**
     * Trims surrounding whitespace and collapses repeated spaces while preserving line breaks.
     */
    fun cleanBengaliTranscript(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.lines()
            .map { line -> line.replace(MULTI_SPACE_REGEX, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
    }

    /**
     * Merges consecutive transcripts produced from overlapping audio windows by detecting
     * trailing/leading duplicate word spans (1–6 word sliding window, normalized for
     * whitespace and trailing Bangla/English punctuation such as `।`, `,`, `?`).
     */
    fun mergeOverlappingTranscripts(previous: String, next: String): String {
        val prevClean = cleanBengaliTranscript(previous)
        val nextClean = cleanBengaliTranscript(next)

        if (prevClean.isEmpty()) return nextClean
        if (nextClean.isEmpty()) return prevClean

        val prevWords = prevClean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val nextWords = nextClean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (prevWords.isEmpty()) return nextClean
        if (nextWords.isEmpty()) return prevClean

        val maxWindow = minOf(MAX_OVERLAP_WORDS, prevWords.size, nextWords.size)
        var bestOverlap = 0

        for (window in maxWindow downTo 1) {
            var allMatch = true
            for (i in 0 until window) {
                val pNorm = normalizeToken(prevWords[prevWords.size - window + i])
                val nNorm = normalizeToken(nextWords[i])
                if (pNorm.isEmpty() || pNorm != nNorm) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) {
                bestOverlap = window
                break
            }
        }

        return if (bestOverlap > 0) {
            val remainder = nextWords.drop(bestOverlap)
            if (remainder.isEmpty()) {
                prevClean
            } else {
                "$prevClean ${remainder.joinToString(" ")}"
            }
        } else {
            "$prevClean $nextClean"
        }
    }

    private fun normalizeToken(token: String): String {
        return token
            .trim()
            .replace(PUNCTUATION_TRIM_REGEX, "")
            .lowercase()
    }
}

/**
 * Deterministic, low-memory streaming reader that slices 16 kHz mono 16-bit WAV/PCM files
 * into overlapping [FloatArray] chunks normalized to `[-1.0f, 1.0f]`.
 */
object WavChunkReader {

    /**
     * Converts little-endian signed 16-bit PCM bytes into normalized float samples (`sample / 32768f`).
     */
    fun pcm16LeToFloatArray(bytes: ByteArray, length: Int): FloatArray {
        val sampleCount = length / 2
        val out = FloatArray(sampleCount)
        var i = 0
        var byteIdx = 0
        while (i < sampleCount) {
            val lo = bytes[byteIdx].toInt() and 0xFF
            val hi = bytes[byteIdx + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            out[i] = sample / 32768.0f
            i++
            byteIdx += 2
        }
        return out
    }

    /**
     * Computes the exact number of overlapping chunks that will be yielded for a PCM stream.
     */
    fun countOverlappingChunks(
        dataSizeBytes: Long,
        sampleRateHz: Int,
        bytesPerSample: Int = 2,
        chunkDurationSec: Int = 25,
        overlapSec: Int = 2
    ): Int {
        if (dataSizeBytes <= 0L || sampleRateHz <= 0 || bytesPerSample <= 0) return 0
        val totalSamples = dataSizeBytes / bytesPerSample
        val chunkSamples = (sampleRateHz.toLong() * chunkDurationSec.coerceAtLeast(1))
        val stepSamples = (sampleRateHz.toLong() * (chunkDurationSec - overlapSec).coerceAtLeast(1))
        if (totalSamples <= chunkSamples) return 1
        val remaining = totalSamples - chunkSamples
        return (1L + ((remaining + stepSamples - 1L) / stepSamples)).toInt()
    }

    /**
     * Streams a mono 16-bit WAV/PCM file sequentially from disk in overlapping float windows.
     */
    suspend fun readOverlappingChunks(
        audioFile: File,
        chunkDurationSec: Int = 25,
        overlapSec: Int = 2,
        fallbackSampleRateHz: Int = SilenceTrimmer.DEFAULT_SAMPLE_RATE_HZ,
        onChunk: suspend (chunkIndex: Int, totalChunks: Int, samples: FloatArray, sampleRateHz: Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!audioFile.exists() || audioFile.length() == 0L) {
            return@withContext Result.failure(IllegalArgumentException("Audio file is missing or empty."))
        }

        val info = SilenceTrimmer.inspectAudioFile(audioFile, fallbackSampleRateHz)
        if (info.channels != SilenceTrimmer.CHANNELS_MONO ||
            info.bitsPerSample != SilenceTrimmer.BITS_PER_SAMPLE_16
        ) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    "Unsupported audio format for chunking: ${info.channels}ch ${info.bitsPerSample}-bit."
                )
            )
        }

        val bytesPerSample = 2
        val safeChunkSec = chunkDurationSec.coerceAtLeast(5)
        val safeOverlapSec = overlapSec.coerceIn(0, safeChunkSec - 1)
        val chunkSamples = info.sampleRateHz * safeChunkSec
        val overlapSamples = info.sampleRateHz * safeOverlapSec
        val stepSamples = (chunkSamples - overlapSamples).coerceAtLeast(info.sampleRateHz)

        val totalChunks = countOverlappingChunks(
            dataSizeBytes = info.dataSizeBytes,
            sampleRateHz = info.sampleRateHz,
            bytesPerSample = bytesPerSample,
            chunkDurationSec = safeChunkSec,
            overlapSec = safeOverlapSec
        )
        if (totalChunks == 0) {
            return@withContext Result.failure(IllegalArgumentException("Audio contains no PCM samples."))
        }

        val chunkBuffer = FloatArray(chunkSamples)
        var bufferedSamples = 0
        var remainingBytes = info.dataSizeBytes
        var chunkIndex = 0
        val byteScratch = ByteArray(16 * 1024)

        runCatching {
            BufferedInputStream(FileInputStream(audioFile), 32 * 1024).use { bis ->
                skipFully(bis, info.dataOffsetBytes)

                while (remainingBytes > 0L) {
                    coroutineContext.ensureActive()

                    val neededSamples = chunkSamples - bufferedSamples
                    val toReadBytes = min(
                        min(byteScratch.size.toLong(), remainingBytes),
                        neededSamples.toLong() * bytesPerSample
                    ).toInt()
                    val alignedToRead = toReadBytes - (toReadBytes % bytesPerSample)
                    if (alignedToRead <= 0) break

                    val read = readFully(bis, byteScratch, alignedToRead)
                    val alignedRead = read - (read % bytesPerSample)
                    if (alignedRead <= 0) break

                    val floatSamples = pcm16LeToFloatArray(byteScratch, alignedRead)
                    System.arraycopy(floatSamples, 0, chunkBuffer, bufferedSamples, floatSamples.size)
                    bufferedSamples += floatSamples.size
                    remainingBytes -= read

                    val isEndOfFile = remainingBytes < bytesPerSample
                    if (bufferedSamples == chunkSamples || (isEndOfFile && bufferedSamples > 0)) {
                        val payload = if (bufferedSamples == chunkSamples) {
                            chunkBuffer.copyOf()
                        } else {
                            chunkBuffer.copyOfRange(0, bufferedSamples)
                        }

                        onChunk(chunkIndex, totalChunks, payload, info.sampleRateHz)
                        chunkIndex++

                        if (isEndOfFile) break

                        // Slide overlap window forward
                        val retain = (bufferedSamples - stepSamples).coerceAtLeast(0)
                        if (retain > 0) {
                            System.arraycopy(chunkBuffer, stepSamples, chunkBuffer, 0, retain)
                        }
                        bufferedSamples = retain
                    }
                }
            }
            chunkIndex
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

    private fun readFully(stream: BufferedInputStream, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = stream.read(buffer, total, length - total)
            if (read == -1) break
            total += read
        }
        return total
    }
}
