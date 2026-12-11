package com.example.data.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import de.sciss.jump3r.Main
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AudioMp3Converter {
    private const val TAG = "AudioMp3Converter"

    /**
     * Extracts the audio track from any local MP4 / M4A / WebM media file,
     * decodes it to 16-bit PCM via MediaCodec, and encodes a genuine MP3 file
     * using pure-Java LAME (jump3r).
     */
    fun convertMediaToMp3(
        sourceFile: File,
        outputMp3File: File,
        bitrateKbps: Int = 192,
        onProgress: (Float) -> Unit = {}
    ) {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IllegalArgumentException("Quelldatei existiert nicht.")
        }

        val tempWavFile = File(
            outputMp3File.parentFile ?: sourceFile.parentFile,
            ".tmp_pcm_${System.currentTimeMillis()}.wav"
        )

        try {
            decodeMediaToWav(sourceFile, tempWavFile) { decodeProgress ->
                onProgress((decodeProgress * 0.65f).coerceIn(0f, 0.65f))
            }

            if (!tempWavFile.exists() || tempWavFile.length() <= 44L) {
                throw IllegalStateException("Keine dekodierbare Audiospur in dieser Datei gefunden.")
            }

            onProgress(0.70f)

            val args = arrayOf(
                "--silent",
                "-b", bitrateKbps.toString(),
                "-q", "2",
                tempWavFile.absolutePath,
                outputMp3File.absolutePath
            )

            val result = Main().run(args)
            if (result != 0 || !outputMp3File.exists() || outputMp3File.length() < 1024L) {
                throw IllegalStateException("MP3-Konvertierung fehlgeschlagen (Code $result).")
            }

            onProgress(1.0f)
            Log.d(TAG, "Converted ${sourceFile.name} -> ${outputMp3File.name} (${outputMp3File.length()} bytes)")
        } catch (e: Exception) {
            outputMp3File.takeIf { it.exists() }?.delete()
            throw e
        } finally {
            tempWavFile.takeIf { it.exists() }?.delete()
        }
    }

    private fun decodeMediaToWav(
        sourceFile: File,
        wavFile: File,
        onProgress: (Float) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(sourceFile.absolutePath)

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }

            if (audioTrackIndex == -1 || audioFormat == null) {
                throw IllegalStateException("Diese Datei enthält keine Audiospur.")
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            var channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2
            val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                audioFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else 1L

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            var totalPcmBytes = 0L
            FileOutputStream(wavFile).use { wavOut ->
                // Write placeholder 44-byte WAV header
                wavOut.write(buildWavHeader(sampleRate, channelCount, 0))

                val bufferInfo = MediaCodec.BufferInfo()
                var sawInputEOS = false
                var sawOutputEOS = false

                while (!sawOutputEOS) {
                    if (!sawInputEOS) {
                        val inIndex = codec.dequeueInputBuffer(10_000L)
                        if (inIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inIndex)
                            if (inputBuffer != null) {
                                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    sawInputEOS = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0)
                                    if (durationUs > 1L) {
                                        onProgress((pts.toFloat() / durationUs).coerceIn(0f, 0.99f))
                                    }
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFmt = codec.outputFormat
                            if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                        outIndex >= 0 -> {
                            val outBuffer = codec.getOutputBuffer(outIndex)
                            if (outBuffer != null && bufferInfo.size > 0) {
                                outBuffer.position(bufferInfo.offset)
                                outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val chunk = ByteArray(bufferInfo.size)
                                outBuffer.get(chunk)
                                wavOut.write(chunk)
                                totalPcmBytes += chunk.size
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEOS = true
                            }
                        }
                    }
                }
            }

            // Patch final WAV header with actual sampleRate, channelCount, and PCM data size
            RandomAccessFile(wavFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(buildWavHeader(sampleRate, channelCount, totalPcmBytes))
            }
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {}
            try {
                codec?.release()
            } catch (_: Exception) {}
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }

    private fun buildWavHeader(sampleRate: Int, channels: Int, pcmDataSize: Long): ByteArray {
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val totalDataLen = (pcmDataSize + 36L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dataLen = pcmDataSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1.toShort()) // AudioFormat = 1 (PCM)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLen)
        }.array()
    }
}
