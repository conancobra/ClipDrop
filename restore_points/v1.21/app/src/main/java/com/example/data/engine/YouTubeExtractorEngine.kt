package com.example.data.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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
                YouTubeExtractorEngine.resolveUserAgentForUrl(url)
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
        private const val UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val UA_IOS =
            "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"
        private const val UA_ANDROID_VR =
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        private const val UA_ANDROID =
            "com.google.android.youtube/19.45.38 (Linux; U; Android 14; en_US) gzip"
        private const val UA_TV =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"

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

        /**
         * Matches the exact User-Agent expected by YouTube's googlevideo CDN based on the `c=` client query param.
         * Mismatched User-Agents cause immediate HTTP 403 Forbidden errors.
         */
        fun resolveUserAgentForUrl(url: String): String {
            if (!url.contains("googlevideo.com") && !url.contains("youtube.com")) {
                return UA_DESKTOP
            }
            val clientParam = Regex("[?&]c=([^&]+)").find(url)?.groupValues?.getOrNull(1)?.uppercase()
            return when {
                clientParam == "IOS" || clientParam == "IOS_MUSIC" -> UA_IOS
                clientParam == "ANDROID_VR" -> UA_ANDROID_VR
                clientParam?.startsWith("ANDROID") == true -> UA_ANDROID
                clientParam?.startsWith("TVHTML5") == true -> UA_TV
                else -> UA_DESKTOP
            }
        }
    }

    private fun extractVideoId(rawUrl: String): String? {
        val idMatcher = Pattern.compile("(?:v=|youtu\\.be/|shorts/|embed/|live/)([a-zA-Z0-9_-]{11})")
            .matcher(rawUrl.trim())
        return if (idMatcher.find()) idMatcher.group(1) else null
    }

    private fun normalizeYouTubeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val videoId = extractVideoId(trimmed)
        return if (!videoId.isNullOrBlank()) {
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

        val newPipeResult = tryNewPipeExtraction(normalizedUrl, quality)
        if (newPipeResult !is YouTubeExtractionResult.Failure || newPipeResult.isPermanent) {
            return@withContext newPipeResult
        }

        // If NewPipeExtractor hit a transient/403/rate error, fall back to direct InnerTube clients
        Log.w(TAG, "NewPipeExtractor failed (${newPipeResult.errorMessage}), trying direct InnerTube fallback")
        val innerTubeResult = extractViaInnerTube(normalizedUrl, quality)
        if (innerTubeResult !is YouTubeExtractionResult.Failure) {
            return@withContext innerTubeResult
        }

        return@withContext newPipeResult
    }

    private fun tryNewPipeExtraction(normalizedUrl: String, quality: String): YouTubeExtractionResult {
        return try {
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
                    return YouTubeExtractionResult.SingleStream(
                        url = bestAudio.content,
                        title = title,
                        author = author,
                        thumbnailUrl = thumbUrl,
                        durationSec = durationSec,
                        isAudio = true,
                        fileExtension = ext
                    )
                }
                return YouTubeExtractionResult.Failure(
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

            if (bestVideoOnly != null && bestAudio != null) {
                val adaptiveHeight = parseHeight(bestVideoOnly)
                if (bestMuxed == null || adaptiveHeight > muxedHeight) {
                    return YouTubeExtractionResult.AdaptivePair(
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
                return YouTubeExtractionResult.SingleStream(
                    url = bestMuxed.content,
                    title = title,
                    author = author,
                    thumbnailUrl = thumbUrl,
                    durationSec = durationSec,
                    isAudio = false,
                    fileExtension = "mp4"
                )
            }

            YouTubeExtractionResult.Failure(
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
        } catch (e: ReCaptchaException) {
            YouTubeExtractionResult.Failure(
                "YouTube hat die Anfrage vorübergehend blockiert (Rate-Limit / Bot-Schutz).",
                isPermanent = false
            )
        } catch (e: Exception) {
            Log.e(TAG, "NewPipe extraction failed for $normalizedUrl: ${e.message}", e)
            YouTubeExtractionResult.Failure(
                "YouTube-Analyse fehlgeschlagen: ${e.localizedMessage ?: "Unbekannter Fehler"}",
                isPermanent = false
            )
        }
    }

    /**
     * Direct YouTube InnerTube `/player` extractor trying multiple official client profiles
     * (`ANDROID_VR`, `IOS`, `TVHTML5_SIMPLY_EMBEDDED_PLAYER`) as an independent backup when
     * NewPipeExtractor or its extracted URL encounters HTTP 403 / throttling.
     */
    suspend fun extractViaInnerTube(rawUrl: String, quality: String): YouTubeExtractionResult = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(rawUrl)
            ?: return@withContext YouTubeExtractionResult.Failure("Ungültige YouTube-Video-ID.")

        val clients = listOf(
            Triple(
                "ANDROID_VR",
                UA_ANDROID_VR,
                JSONObject().apply {
                    put("clientName", "ANDROID_VR")
                    put("clientVersion", "1.60.19")
                    put("androidSdkVersion", 32)
                    put("osName", "Android")
                    put("osVersion", "12L")
                    put("hl", "de")
                    put("gl", "DE")
                }
            ),
            Triple(
                "IOS",
                UA_IOS,
                JSONObject().apply {
                    put("clientName", "IOS")
                    put("clientVersion", "19.45.4")
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "18.1.0.22B83")
                    put("hl", "de")
                    put("gl", "DE")
                }
            ),
            Triple(
                "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                UA_TV,
                JSONObject().apply {
                    put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
                    put("clientVersion", "2.0")
                    put("hl", "de")
                    put("gl", "DE")
                }
            )
        )

        var lastError = "YouTube InnerTube-Server blockiert die Anfrage aktuell."

        for ((clientName, userAgent, clientObj) in clients) {
            try {
                val contextObj = JSONObject().put("client", clientObj)
                if (clientName == "TVHTML5_SIMPLY_EMBEDDED_PLAYER") {
                    contextObj.put(
                        "thirdParty",
                        JSONObject().put("embedUrl", "https://www.youtube.com/watch?v=$videoId")
                    )
                }

                val payload = JSONObject().apply {
                    put("context", contextObj)
                    put("videoId", videoId)
                    put("racyCheckOk", true)
                    put("contentCheckOk", true)
                }

                val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = okhttp3.Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", userAgent)
                    .header("Origin", "https://www.youtube.com")
                    .post(body)
                    .build()

                client.newCall(request).execute().use { response ->
                    val responseStr = response.body?.string()
                    if (!response.isSuccessful || responseStr.isNullOrBlank()) {
                        lastError = "YouTube antwortete mit Status ${response.code}"
                        return@use
                    }

                    val json = JSONObject(responseStr)
                    val playability = json.optJSONObject("playabilityStatus")
                    val playStatus = playability?.optString("status") ?: ""
                    if (playStatus == "ERROR" || playStatus == "UNPLAYABLE" || playStatus == "LOGIN_REQUIRED") {
                        val reason = playability?.optString("reason") ?: ""
                        if (reason.isNotBlank()) lastError = reason
                        return@use
                    }

                    val streamingData = json.optJSONObject("streamingData") ?: return@use
                    val videoDetails = json.optJSONObject("videoDetails")
                    val title = videoDetails?.optString("title")?.takeIf { it.isNotBlank() } ?: "YouTube Video"
                    val author = videoDetails?.optString("author")?.takeIf { it.isNotBlank() } ?: "YouTube"
                    val durationSec = videoDetails?.optString("lengthSeconds")?.toIntOrNull() ?: 0
                    val thumbUrl = "https://img.youtube.com/vi/$videoId/hqdefault.jpg"

                    val formats = streamingData.optJSONArray("formats") ?: JSONArray()
                    val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats") ?: JSONArray()

                    data class ParsedFormat(
                        val url: String,
                        val mimeType: String,
                        val height: Int,
                        val bitrate: Int
                    )

                    fun parseArray(arr: JSONArray): List<ParsedFormat> {
                        val list = mutableListOf<ParsedFormat>()
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val directUrl = obj.optString("url")
                            if (directUrl.isBlank()) continue
                            list.add(
                                ParsedFormat(
                                    url = directUrl,
                                    mimeType = obj.optString("mimeType"),
                                    height = obj.optInt("height", 0),
                                    bitrate = obj.optInt("bitrate", 0)
                                )
                            )
                        }
                        return list
                    }

                    val muxedList = parseArray(formats).filter { it.mimeType.contains("video/mp4") }
                    val adaptiveList = parseArray(adaptiveFormats)
                    val audioM4aList = adaptiveList.filter { it.mimeType.contains("audio/mp4") }
                    val videoMp4List = adaptiveList.filter {
                        it.mimeType.contains("video/mp4") &&
                            (it.mimeType.contains("avc1") || !it.mimeType.contains("av01"))
                    }.ifEmpty { adaptiveList.filter { it.mimeType.contains("video/mp4") } }

                    val isAudioOnly = quality.equals("MP3", ignoreCase = true)
                    if (isAudioOnly) {
                        val bestAudio = audioM4aList.maxByOrNull { it.bitrate }
                        if (bestAudio != null) {
                            return@withContext YouTubeExtractionResult.SingleStream(
                                url = bestAudio.url,
                                title = title,
                                author = author,
                                thumbnailUrl = thumbUrl,
                                durationSec = durationSec,
                                isAudio = true,
                                fileExtension = "m4a"
                            )
                        }
                    } else {
                        val targetHeight = when (quality) {
                            "720p" -> 720
                            "1080p" -> 1080
                            else -> 2160
                        }
                        val bestMuxed = muxedList
                            .filter { it.height in 1..targetHeight }
                            .maxByOrNull { it.height }
                            ?: muxedList.maxByOrNull { it.height }

                        val bestVideo = videoMp4List
                            .filter { it.height in 1..targetHeight }
                            .maxByOrNull { it.height }
                            ?: videoMp4List.minByOrNull { it.height }
                        val bestAudio = audioM4aList.maxByOrNull { it.bitrate }

                        if (bestVideo != null && bestAudio != null &&
                            (bestMuxed == null || bestVideo.height > bestMuxed.height)
                        ) {
                            return@withContext YouTubeExtractionResult.AdaptivePair(
                                videoUrl = bestVideo.url,
                                audioUrl = bestAudio.url,
                                fallbackMuxedUrl = bestMuxed?.url,
                                title = title,
                                author = author,
                                thumbnailUrl = thumbUrl,
                                durationSec = durationSec
                            )
                        }

                        if (bestMuxed != null) {
                            return@withContext YouTubeExtractionResult.SingleStream(
                                url = bestMuxed.url,
                                title = title,
                                author = author,
                                thumbnailUrl = thumbUrl,
                                durationSec = durationSec,
                                isAudio = false,
                                fileExtension = "mp4"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "InnerTube client $clientName failed: ${e.message}")
                lastError = e.localizedMessage ?: lastError
            }
        }

        YouTubeExtractionResult.Failure(lastError)
    }
}
