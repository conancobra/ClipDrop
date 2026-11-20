package com.example.data.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

object VideoAudioMuxer {
    private const val TAG = "VideoAudioMuxer"
    private const val MIN_VALID_MEDIA_BYTES = 16_384L // 16 KB

    /**
     * Combines an MP4 video-only track and an M4A/AAC audio track into a single MP4 file
     * without re-encoding using Android's native MediaMuxer.
     */
    fun muxVideoAndAudio(videoPath: String, audioPath: String, outputPath: String) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var mediaMuxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoExtractor.setDataSource(videoPath)
            audioExtractor.setDataSource(audioPath)

            mediaMuxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            var videoTrackIndex = -1
            var maxBufferSize = 1024 * 1024 // 1 MB default
            for (i in 0 until videoExtractor.trackCount) {
                val format = videoExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoExtractor.selectTrack(i)
                    videoTrackIndex = mediaMuxer.addTrack(format)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufferSize) maxBufferSize = size
                    }
                    break
                }
            }

            var audioTrackIndex = -1
            for (i in 0 until audioExtractor.trackCount) {
                val format = audioExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioExtractor.selectTrack(i)
                    audioTrackIndex = mediaMuxer.addTrack(format)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufferSize) maxBufferSize = size
                    }
                    break
                }
            }

            if (videoTrackIndex == -1 || audioTrackIndex == -1) {
                throw IllegalStateException("Fehlende Video- oder Audiospur (video=$videoTrackIndex, audio=$audioTrackIndex)")
            }

            mediaMuxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(maxBufferSize.coerceAtLeast(1024 * 1024))
            val bufferInfo = MediaCodec.BufferInfo()

            writeTrackSamples(videoExtractor, mediaMuxer, videoTrackIndex, buffer, bufferInfo)
            writeTrackSamples(audioExtractor, mediaMuxer, audioTrackIndex, buffer, bufferInfo)

            Log.d(TAG, "Muxing succeeded: $outputPath")
        } catch (e: Exception) {
            Log.e(TAG, "Muxing failed: ${e.message}", e)
            File(outputPath).takeIf { it.exists() }?.delete()
            throw e
        } finally {
            try {
                videoExtractor.release()
            } catch (_: Exception) {}
            try {
                audioExtractor.release()
            } catch (_: Exception) {}
            try {
                if (muxerStarted) {
                    mediaMuxer?.stop()
                }
                mediaMuxer?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing MediaMuxer: ${e.message}")
            }
        }
    }

    private fun writeTrackSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo
    ) {
        var lastPts = -1L
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) {
                break
            }

            var pts = extractor.sampleTime
            if (pts < 0) pts = 0L
            if (pts <= lastPts) {
                pts = lastPts + 1L
            }
            lastPts = pts

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = pts
            bufferInfo.flags = extractor.sampleFlags

            muxer.writeSampleData(trackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }

    /**
     * Verifies that a downloaded file is a real, non-empty, playable media container
     * (rejecting tiny error pages, HTML, JSON responses, or empty files).
     */
    fun isValidMediaFile(file: File, requireVideoTrack: Boolean = false): Boolean {
        if (!file.exists() || !file.isFile || file.length() < MIN_VALID_MEDIA_BYTES) {
            return false
        }

        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            if (requireVideoTrack) {
                var hasVideo = false
                for (i in 0 until trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        hasVideo = true
                        break
                    }
                }
                hasVideo
            } else {
                var hasMedia = false
                for (i in 0 until trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        hasMedia = true
                        break
                    }
                }
                hasMedia
            }
        } catch (e: Exception) {
            Log.w(TAG, "Media validation failed for ${file.name}: ${e.message}")
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }
}
