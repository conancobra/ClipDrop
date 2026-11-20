package com.example.data.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

sealed class YouTubeExtractionResult {
    data class SingleStream(
        val url: String,
        val title: String,
        val author: String,
        val thumbnailUrl: String,
        val durationSec: Int,
        val isAudio: Boolean,
        val fileExtension: String
    ) : YouTubeExtractionResult()

    data class AdaptivePair(
        val videoUrl: String,
        val audioUrl: String,
        val fallbackMuxedUrl: String?,
        val title: String,
        val author: String,
        val thumbnailUrl: String,
        val durationSec: Int
    ) : YouTubeExtractionResult()

    data class Failure(
        val errorMessage: String,
        val isPermanent: Boolean = false
    ) : YouTubeExtractionResult()
}

private class NewPipeOkHttpDownloader(
    private val client: OkHttpClient
) : Downloader() {

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBuilder = okhttp3.Request.Builder()
            .url(url)

        var hasUserAgent = false
        for ((headerName, headerValues) in headers) {
            if (headerName.equals("User-Agent", ignoreCase = true)) {
                hasUserAgent = true
            }
            for (headerValue in headerValues) {
                requestBuilder.addHeader(headerName, headerValue)
            }
        }
        if (!hasUserAgent) {
            requestBuilder.header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
        }

        val requestBody = when {
            dataToSend != null -> dataToSend.toRequestBody(null)
            httpMethod.equals("POST", ignoreCase = true) ||
                httpMethod.equals("PUT", ignoreCase = true) -> ByteArray(0).toRequestBody(null)
            else -> null
        }

        requestBuilder.method(httpMethod, requestBody)

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }

            val responseBodyString = response.body?.string() ?: ""
            val latestUrl = response.request.url.toString()

            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                responseBodyString,
                latestUrl
            )
        }
    }
}

class YouTubeExtractorEngine(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    companion object {
        private const val TAG = "YouTubeExtractor"

        @Volatile
        private var initialized = false

        private fun ensureInitialized(client: OkHttpClient) {
            if (!initialized) {
                synchronized(this) {
                    if (!initialized) {
                        NewPipe.init(
                            NewPipeOkHttpDownloader(client),
                            Localization("de", "DE"),
                            ContentCountry("DE")
                        )
                        initialized = true
                    }
                }
            }
        }
    }

    private fun normalizeYouTubeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val idMatcher = Pattern.compile("(?:v=|youtu\\.be/|shorts/|embed/|live/)([a-zA-Z0-9_-]{11})").matcher(trimmed)
        return if (idMatcher.find()) {
            val videoId = idMatcher.group(1)
            "https://www.youtube.com/watch?v=$videoId"
        } else {
            trimmed
        }
    }

    private fun parseHeight(stream: VideoStream): Int {
        if (stream.height > 0) return stream.height
        val res = stream.getResolution().orEmpty()
        return Regex("(\\d+)").find(res)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun selectBestMuxedVideo(streams: List<VideoStream>, targetHeight: Int): VideoStream? {
        val mp4Streams = streams.filter {
            it.content.isNotBlank() && it.format == MediaFormat.MPEG_4
        }
        val pool = mp4Streams.ifEmpty { streams.filter { it.content.isNotBlank() } }
        if (pool.isEmpty()) return null

        val matching = pool.filter { parseHeight(it) <= targetHeight }
        return matching.maxByOrNull { parseHeight(it) } ?: pool.minByOrNull { parseHeight(it) }
    }

    private fun selectBestVideoOnlyMp4(streams: List<VideoStream>, targetHeight: Int): VideoStream? {
        // Strictly prefer MPEG_4 (H.264/AVC1 preferred) for universal MediaMuxer + Android Gallery support
        val mp4Only = streams.filter {
            it.content.isNotBlank() && it.format == MediaFormat.MPEG_4
        }
        if (mp4Only.isEmpty()) return null

        val h264Streams = mp4Only.filter {
            val codec = it.codec.orEmpty().lowercase()
            codec.isEmpty() || codec.contains("avc") || codec.contains("h264")
        }
        val pool = h264Streams.ifEmpty { mp4Only }

        val matching = pool.filter { parseHeight(it) in 1..targetHeight }
        return matching.maxByOrNull { parseHeight(it) } ?: pool.minByOrNull { parseHeight(it) }
    }

    private fun selectBestAudioM4a(streams: List<AudioStream>): AudioStream? {
        val m4aStreams = streams.filter {
            it.content.isNotBlank() && it.format == MediaFormat.M4A
        }
        return m4aStreams.maxByOrNull { it.averageBitrate }
            ?: streams.filter { it.content.isNotBlank() }.maxByOrNull { it.averageBitrate }
    }

    suspend fun extractYouTube(rawUrl: String, quality: String): YouTubeExtractionResult = withContext(Dispatchers.IO) {
        ensureInitialized(client)
        val normalizedUrl = normalizeYouTubeUrl(rawUrl)

        try {
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, normalizedUrl)
            val title = streamInfo.name.takeIf { !it.isNullOrBlank() } ?: "YouTube Video"
            val author = streamInfo.uploaderName.takeIf { !it.isNullOrBlank() } ?: "YouTube"
            val thumbUrl = streamInfo.thumbnails
                .maxByOrNull { it.height }
                ?.url
                .orEmpty()
            val durationSec = streamInfo.duration.toInt().coerceAtLeast(0)

            val isAudioOnly = quality.equals("MP3", ignoreCase = true)
            if (isAudioOnly) {
                val bestAudio = selectBestAudioM4a(streamInfo.audioStreams)
                if (bestAudio != null) {
                    val ext = if (bestAudio.format == MediaFormat.WEBMA) "webm" else "m4a"
                    return@withContext YouTubeExtractionResult.SingleStream(
                        url = bestAudio.content,
                        title = title,
                        author = author,
                        thumbnailUrl = thumbUrl,
                        durationSec = durationSec,
                        isAudio = true,
                        fileExtension = ext
                    )
                }
                return@withContext YouTubeExtractionResult.Failure(
                    "Kein gültiger Audio-Stream für dieses YouTube-Video gefunden."
                )
            }

            val targetHeight = when (quality) {
                "720p" -> 720
                "1080p" -> 1080
                else -> 2160
            }

            val bestMuxed = selectBestMuxedVideo(streamInfo.videoStreams, targetHeight)
            val muxedHeight = bestMuxed?.let { parseHeight(it) } ?: 0

            val bestVideoOnly = selectBestVideoOnlyMp4(streamInfo.videoOnlyStreams, targetHeight)
            val bestAudio = streamInfo.audioStreams
                .filter { it.content.isNotBlank() && it.format == MediaFormat.M4A }
                .maxByOrNull { it.averageBitrate }

            // Use Adaptive Video+Audio + MediaMuxer when adaptive quality exceeds progressive muxed stream
            if (bestVideoOnly != null && bestAudio != null) {
                val adaptiveHeight = parseHeight(bestVideoOnly)
                if (bestMuxed == null || adaptiveHeight > muxedHeight) {
                    return@withContext YouTubeExtractionResult.AdaptivePair(
                        videoUrl = bestVideoOnly.content,
                        audioUrl = bestAudio.content,
                        fallbackMuxedUrl = bestMuxed?.content,
                        title = title,
                        author = author,
                        thumbnailUrl = thumbUrl,
                        durationSec = durationSec
                    )
                }
            }

            if (bestMuxed != null) {
                return@withContext YouTubeExtractionResult.SingleStream(
                    url = bestMuxed.content,
                    title = title,
                    author = author,
                    thumbnailUrl = thumbUrl,
                    durationSec = durationSec,
                    isAudio = false,
                    fileExtension = "mp4"
                )
            }

            return@withContext YouTubeExtractionResult.Failure(
                "Für dieses YouTube-Video wurde kein abspielbarer Stream gefunden."
            )
        } catch (e: AgeRestrictedContentException) {
            YouTubeExtractionResult.Failure("Dieses YouTube-Video ist altersbeschränkt.", isPermanent = true)
        } catch (e: PrivateContentException) {
            YouTubeExtractionResult.Failure("Dieses YouTube-Video ist privat.", isPermanent = true)
        } catch (e: PaidContentException) {
            YouTubeExtractionResult.Failure("Dieses YouTube-Video erfordert ein kostenpflichtiges Abo.", isPermanent = true)
        } catch (e: GeographicRestrictionException) {
            YouTubeExtractionResult.Failure("Dieses YouTube-Video ist in deiner Region gesperrt.", isPermanent = true)
        } catch (e: ContentNotAvailableException) {
            YouTubeExtractionResult.Failure("Dieses YouTube-Video ist nicht verfügbar oder wurde gelöscht.", isPermanent = true)
        } catch (e: Exception) {
            Log.e(TAG, "YouTube extraction failed for $normalizedUrl: ${e.message}", e)
            YouTubeExtractionResult.Failure(
                "YouTube-Analyse fehlgeschlagen: ${e.localizedMessage ?: "Unbekannter Fehler"}",
                isPermanent = false
            )
        }
    }
}
