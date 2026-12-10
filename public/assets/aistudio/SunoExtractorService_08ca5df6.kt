package com.example.data.network

import com.example.data.debug.DiagnosticLogger
import com.example.data.model.ResolvedSunoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class AudioDownloadResult(
    val bytesWritten: Long,
    val extension: String,
    val mimeType: String,
    val sourceUrl: String
)

class SunoExtractorService(
    private val client: OkHttpClient = defaultClient(),
    private val webViewBridge: WebViewSunoBridge? = null,
    private val logger: DiagnosticLogger? = null
) {
    companion object {
        private val SUNO_URL_REGEX = Regex(
            pattern = """https?://(?:www\.|app\.)?(?:suno\.com|suno\.ai)/(?:s|song)/[A-Za-z0-9_-]+(?:\?[^\s"<>]*)?""",
            option = RegexOption.IGNORE_CASE
        )

        private val BARE_SUNO_URL_REGEX = Regex(
            pattern = """(?:www\.|app\.)?(?:suno\.com|suno\.ai)/(?:s|song)/[A-Za-z0-9_-]+(?:\?[^\s"<>]*)?""",
            option = RegexOption.IGNORE_CASE
        )

        private val UUID_REGEX = Regex(
            pattern = """[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"""
        )

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private class CloudflareBlockedException(val code: Int) :
        IOException("Suno-Zugriff durch Sicherheitsprüfung blockiert (HTTP $code).")

    fun extractSunoUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        SUNO_URL_REGEX.find(trimmed)?.let { return it.value.trimEnd('.', ',', ')', ']', '"', '\'') }
        BARE_SUNO_URL_REGEX.find(trimmed)?.let {
            return "https://${it.value.trimEnd('.', ',', ')', ']', '"', '\'')}"
        }
        return null
    }

    internal fun isUsableAudioUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        if (lower.contains("forbidden") ||
            lower.contains("/sil-") ||
            lower.contains("sil-100") ||
            lower.contains("silence") ||
            lower.contains("blank.mp3") ||
            lower.contains("empty.mp3")
        ) {
            return false
        }
        return lower.startsWith("http")
    }

    internal fun hasSignedQueryParams(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("Key-Pair-Id=", ignoreCase = true) ||
            url.contains("Signature=", ignoreCase = true) ||
            url.contains("Policy=", ignoreCase = true) ||
            url.contains("token=", ignoreCase = true)
    }

    private fun isCandidateDirectlyReachable(url: String?): Boolean {
        if (!isUsableAudioUrl(url)) return false
        val target = url!!
        if (hasSignedQueryParams(target)) return true
        return verifyUrlReachable(target)
    }

    suspend fun resolveTrack(
        rawUrl: String,
        onStageChange: (String) -> Unit
    ): ResolvedSunoTrack = withContext(Dispatchers.IO) {
        logger?.log("Resolve", "Eingabe: $rawUrl")
        val normalizedUrl = extractSunoUrl(rawUrl)
            ?: throw IllegalArgumentException("Ungültiger Suno-Link. Bitte nutze z. B. https://suno.com/s/… oder https://suno.com/song/…")
        logger?.log("Resolve", "Normalisierte URL: $normalizedUrl")

        onStageChange("Kurzlink-Weiterleitung wird aufgelöst…")

        var songUuid: String? = extractUuidFromString(normalizedUrl)
        var finalUrl = normalizedUrl
        var html = ""
        var webViewMeta: PartialTrackMetadata? = null

        // Strategy 1: Lightweight oEmbed check
        val oEmbedMeta = fetchOEmbed(normalizedUrl)
        if (songUuid == null) {
            songUuid = oEmbedMeta?.songUuid
        }
        logger?.log("Resolve", "Nach oEmbed: songUuid=$songUuid, title=${oEmbedMeta?.title}")

        // Strategy 2: Direct HTTP fetch with browser headers & session cookies
        var blockedByCloudflare = false
        try {
            val targetToFetch = songUuid?.let { "https://suno.com/song/$it" } ?: normalizedUrl
            val firstFetch = fetchHtmlPage(targetToFetch)
            if (isCloudflareChallenge(firstFetch.statusCode, firstFetch.body)) {
                logger?.log("Resolve", "Cloudflare Challenge erkannt bei $targetToFetch")
                blockedByCloudflare = true
            } else {
                finalUrl = firstFetch.finalUrl
                html = firstFetch.body
                songUuid = songUuid
                    ?: extractUuidFromString(finalUrl)
                    ?: extractCanonicalSongUrl(html)?.let { extractUuidFromString(it) }
                    ?: extractUuidFromMetaOrScript(html)

                logger?.log("Resolve", "Direkt-HTML OK: finalUrl=$finalUrl, songUuid=$songUuid, len=${html.length}")

                if (songUuid != null && !finalUrl.contains(songUuid, ignoreCase = true)) {
                    runCatching { fetchHtmlPage("https://suno.com/song/$songUuid") }.getOrNull()?.let { second ->
                        if (!isCloudflareChallenge(second.statusCode, second.body) && second.body.isNotBlank()) {
                            finalUrl = second.finalUrl
                            html = second.body
                        }
                    }
                }
            }
        } catch (cb: CloudflareBlockedException) {
            logger?.log("Resolve", "CloudflareBlockedException: HTTP ${cb.code}")
            blockedByCloudflare = true
        } catch (t: Throwable) {
            logger?.log("Resolve", "fetchHtmlPage Exception: ${t.javaClass.simpleName}: ${t.message}")
        }

        val initialHtmlParsed = if (songUuid != null && html.isNotBlank()) {
            parseFromHtml(html, songUuid)
        } else {
            PartialTrackMetadata()
        }
        val initialApiParsed = songUuid?.let { fetchClipFromApi(it) }

        val embedHtmlParsed = if (songUuid != null &&
            !isUsableAudioUrl(initialHtmlParsed.mp3Url) &&
            !isUsableAudioUrl(initialApiParsed?.mp3Url)
        ) {
            runCatching {
                val embedFetch = fetchHtmlPage("https://suno.com/embed/$songUuid")
                logger?.log("Resolve", "Embed HTML len=${embedFetch.body.length}")
                parseFromHtml(embedFetch.body, songUuid)
            }.getOrNull()
        } else {
            null
        }

        val preWebViewMp3 = listOf(
            initialApiParsed?.mp3Url,
            initialHtmlParsed.mp3Url,
            embedHtmlParsed?.mp3Url
        ).distinct().firstOrNull { isCandidateDirectlyReachable(it) }

        logger?.log(
            "Resolve",
            "Pre-WebView Quellen -> apiMp3=${initialApiParsed?.mp3Url}, htmlMp3=${initialHtmlParsed.mp3Url}, embedMp3=${embedHtmlParsed?.mp3Url}, reachable=$preWebViewMp3"
        )

        // Strategy 3: Real Chromium WebView resolver if blocked OR no usable signed MP3 URL was found yet
        if ((blockedByCloudflare || songUuid == null || preWebViewMp3 == null) && webViewBridge != null) {
            onStageChange("Signierter Audio-Stream wird im Studio-Browser ermittelt…")
            logger?.log("Resolve", "Starte WebView-Stream-Auflösung (blocked=$blockedByCloudflare, uuid=$songUuid, preMp3=$preWebViewMp3)")
            val wvResult = withContext(Dispatchers.Main) {
                webViewBridge.resolveWithWebView(
                    url = normalizedUrl,
                    knownSongUuid = songUuid
                )
            }
            finalUrl = wvResult.finalUrl.ifBlank { finalUrl }
            songUuid = songUuid ?: wvResult.songUuid ?: extractUuidFromString(finalUrl)
            if (!wvResult.htmlSnapshot.isNullOrBlank() && html.isBlank()) {
                html = wvResult.htmlSnapshot
            }
            webViewMeta = PartialTrackMetadata(
                mp3Url = wvResult.mp3Url?.takeIf { isUsableAudioUrl(it) },
                title = wvResult.title,
                artist = wvResult.artist,
                tags = wvResult.tags,
                coverImageUrl = wvResult.coverImageUrl,
                durationSeconds = wvResult.durationSeconds,
                decryptedFilePath = wvResult.decryptedFilePath,
                decryptedMimeType = wvResult.decryptedMimeType
            )
            logger?.log("Resolve", "WebView-Ergebnis: uuid=$songUuid, mp3=${webViewMeta.mp3Url}, decrypted=${wvResult.decryptedFilePath != null}, title=${wvResult.title}")
        }

        if (songUuid == null) {
            throw IOException("Die Song-ID konnte aus diesem Suno-Link nicht ermittelt werden. Ist der Track öffentlich?")
        }

        onStageChange("MP3-Audioquelle & Metadaten werden verifiziert…")

        val htmlParsed = if (initialHtmlParsed.title != null || html.isBlank()) initialHtmlParsed else parseFromHtml(html, songUuid)
        val refreshedApiParsed = if (webViewMeta != null &&
            webViewMeta.decryptedFilePath == null &&
            !isUsableAudioUrl(initialApiParsed?.mp3Url)
        ) {
            fetchClipFromApi(songUuid)
        } else {
            null
        }
        val apiParsed = refreshedApiParsed ?: initialApiParsed ?: fetchClipFromApi(songUuid)

        val preferApiOverEncryptedWv = webViewMeta?.decryptedFilePath == null &&
            (webViewMeta?.mp3Url?.contains(".m4a", ignoreCase = true) == true ||
                webViewMeta?.mp3Url?.contains("cloudfront.net", ignoreCase = true) == true) &&
            isUsableAudioUrl(refreshedApiParsed?.mp3Url)

        var mp3Url = if (preferApiOverEncryptedWv) {
            listOf(
                refreshedApiParsed?.mp3Url,
                webViewMeta?.mp3Url,
                preWebViewMp3,
                apiParsed?.mp3Url,
                htmlParsed.mp3Url,
                embedHtmlParsed?.mp3Url
            )
        } else {
            listOf(
                webViewMeta?.mp3Url,
                preWebViewMp3,
                apiParsed?.mp3Url,
                htmlParsed.mp3Url,
                embedHtmlParsed?.mp3Url
            )
        }.firstOrNull { isUsableAudioUrl(it) }

        if (!isUsableAudioUrl(mp3Url)) {
            onStageChange("CDN-Stream wird verifiziert…")
            mp3Url = verifyCdnFallback(songUuid)
        }

        if (!isUsableAudioUrl(mp3Url)) {
            throw IOException("Kein freigegebener MP3-Stream gefunden (Suno hat /api/forbidden gemeldet und keinen signierten Stream geliefert).")
        }

        val canonicalUrl = "https://suno.com/song/$songUuid"
        val resolvedTitle = cleanTitle(
            apiParsed?.title?.takeIf { it.isNotBlank() }
                ?: htmlParsed.title?.takeIf { it.isNotBlank() }
                ?: webViewMeta?.title?.takeIf { it.isNotBlank() && !it.equals("Suno", ignoreCase = true) }
                ?: oEmbedMeta?.title?.takeIf { it.isNotBlank() }
                ?: "Suno Track ${songUuid.take(8)}"
        )
        val resolvedArtist = apiParsed?.artist?.takeIf { it.isNotBlank() }
            ?: htmlParsed.artist?.takeIf { it.isNotBlank() }
            ?: webViewMeta?.artist?.takeIf { it.isNotBlank() }
            ?: oEmbedMeta?.artist?.takeIf { it.isNotBlank() }
            ?: "Suno AI"
        val resolvedTags = apiParsed?.tags?.takeIf { it.isNotBlank() }
            ?: htmlParsed.tags?.takeIf { it.isNotBlank() }
            ?: webViewMeta?.tags?.takeIf { it.isNotBlank() }
            ?: "Suno MP3"
        val resolvedCover = apiParsed?.coverImageUrl?.takeIf { it.isNotBlank() }
            ?: htmlParsed.coverImageUrl?.takeIf { it.isNotBlank() }
            ?: webViewMeta?.coverImageUrl?.takeIf { it.isNotBlank() }
            ?: oEmbedMeta?.coverImageUrl?.takeIf { it.isNotBlank() }
        val resolvedDuration = apiParsed?.durationSeconds
            ?: htmlParsed.durationSeconds
            ?: webViewMeta?.durationSeconds

        logger?.log("Resolve", "Aufgelöst: title='$resolvedTitle', mp3Url='$mp3Url'")

        ResolvedSunoTrack(
            songUuid = songUuid,
            sourceUrl = normalizedUrl,
            canonicalUrl = canonicalUrl,
            title = resolvedTitle,
            artist = resolvedArtist,
            tags = resolvedTags,
            coverImageUrl = resolvedCover,
            mp3Url = mp3Url!!,
            durationSeconds = resolvedDuration,
            decryptedFilePath = webViewMeta?.decryptedFilePath,
            decryptedMimeType = webViewMeta?.decryptedMimeType
        )
    }

    suspend fun downloadAudioToFile(
        mp3Url: String,
        refererUrl: String,
        targetFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): AudioDownloadResult = withContext(Dispatchers.IO) {
        val songUuid = extractUuidFromString(mp3Url) ?: extractUuidFromString(refererUrl)
        val candidateUrls = buildList {
            if (isUsableAudioUrl(mp3Url)) {
                if (mp3Url.contains(".m4a", ignoreCase = true)) {
                    val mp3Twin = mp3Url.replace(Regex("""\.m4a(?=$|\?)""", RegexOption.IGNORE_CASE), ".mp3")
                    if (mp3Twin != mp3Url) add(mp3Twin)
                }
                add(mp3Url)
            }
            if (songUuid != null) {
                add("https://cdn1.suno.ai/$songUuid.mp3")
                add("https://cdn2.suno.ai/$songUuid.mp3")
            }
        }.distinct()

        logger?.log("Download", "Starte Audio-Download. Kandidaten=$candidateUrls")
        var lastErrorCode: Int? = null
        val rejectedEncryptedCandidates = mutableSetOf<String>()

        for (candidate in candidateUrls) {
            val headerModes = listOf(true, false)
            for (useRefererAndCookie in headerModes) {
                if (candidate in rejectedEncryptedCandidates) break
                val cookie = if (useRefererAndCookie) SunoSessionHeaders.cookieHeaderFor(candidate) else null
                val requestBuilder = Request.Builder()
                    .url(candidate)
                    .header("User-Agent", SunoSessionHeaders.userAgent)
                    .header("Accept", "*/*")

                if (useRefererAndCookie) {
                    requestBuilder
                        .header("Referer", refererUrl.ifBlank { "https://suno.com/" })
                        .header("Origin", "https://suno.com")
                    cookie?.let { requestBuilder.header("Cookie", it) }
                }

                val result = runCatching {
                    client.newCall(requestBuilder.build()).execute().use { response ->
                        val ct = response.header("content-type").orEmpty()
                        val server = response.header("server").orEmpty()
                        val cfRay = response.header("cf-ray").orEmpty()
                        val cl = response.body?.contentLength() ?: -1L
                        logger?.log(
                            "DownloadHTTP",
                            "GET $candidate (headers=$useRefererAndCookie, hasCookie=${!cookie.isNullOrBlank()}) -> HTTP ${response.code}, ct=$ct, len=$cl, server=$server, cfRay=$cfRay"
                        )
                        if (response.isSuccessful) {
                            val lowerCt = ct.lowercase()
                            if (lowerCt.contains("text/html") ||
                                lowerCt.contains("application/xml") ||
                                lowerCt.contains("text/xml") ||
                                lowerCt.contains("application/json")
                            ) {
                                logger?.log("DownloadHTTP", "Überspringe Nicht-Audio Content-Type '$ct' für $candidate")
                                return@use null
                            }

                            val body = response.body ?: throw IOException("Leere Antwort vom Audio-Server.")
                            val totalBytes = body.contentLength()
                            if (totalBytes in 1 until 24_000L) {
                                logger?.log("DownloadHTTP", "Überspringe Platzhalter/zu kleine Datei ($totalBytes Bytes) für $candidate")
                                return@use null
                            }

                            var downloadedBytes = 0L
                            val minValidAudioBytes = 24_000
                            val probeBuffer = ByteArray(minValidAudioBytes)
                            var probeFilled = 0
                            val streamBuffer = ByteArray(8192)

                            body.byteStream().use { input ->
                                while (probeFilled < minValidAudioBytes) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(probeBuffer, probeFilled, minValidAudioBytes - probeFilled)
                                    if (read == -1) break
                                    probeFilled += read
                                }

                                if (probeFilled < minValidAudioBytes) {
                                    logger?.log("DownloadHTTP", "Antwort zu klein ($probeFilled Bytes < $minValidAudioBytes Bytes) -> verwerfe $candidate")
                                    return@use null
                                }

                                val headerPreview = probeBuffer.copyOfRange(0, minOf(probeFilled, 64))
                                    .toString(Charsets.UTF_8)
                                    .trimStart()
                                    .lowercase()
                                if (headerPreview.startsWith("<!doctype") ||
                                    headerPreview.startsWith("<html") ||
                                    headerPreview.startsWith("<?xml") ||
                                    headerPreview.startsWith("{")
                                ) {
                                    logger?.log("DownloadHTTP", "Antwort ist Text/Markup statt Audio -> verwerfe $candidate")
                                    return@use null
                                }

                                val magicHex = probeBuffer.copyOfRange(0, minOf(probeFilled, 16))
                                    .joinToString(" ") { "%02x".format(it) }
                                val magicAscii = probeBuffer.copyOfRange(0, minOf(probeFilled, 16))
                                    .map { b -> val c = b.toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }
                                    .joinToString("")
                                logger?.log("DownloadMagic", "Bytes[0..15]: $magicHex ($magicAscii)")

                                if (!hasValidAudioContainerSignature(probeBuffer, probeFilled, ct, candidate)) {
                                    logger?.log("DownloadHTTP", "Antwort hat keine gültige Audio-Signatur (vermutlich verschlüsselt) -> überspringe $candidate")
                                    rejectedEncryptedCandidates += candidate
                                    return@use null
                                }

                                FileOutputStream(targetFile, false).use { output ->
                                    output.write(probeBuffer, 0, probeFilled)
                                    downloadedBytes += probeFilled
                                    onProgress(downloadedBytes, totalBytes)

                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(streamBuffer)
                                        if (read == -1) break
                                        output.write(streamBuffer, 0, read)
                                        downloadedBytes += read
                                        onProgress(downloadedBytes, totalBytes)
                                    }
                                    output.flush()
                                }
                            }

                            val (ext, mime) = detectAudioContainer(probeBuffer, ct, candidate)
                            logger?.log("DownloadHTTP", "Erfolg über OkHttp: $downloadedBytes Bytes ($ext / $mime) von $candidate")
                            AudioDownloadResult(
                                bytesWritten = downloadedBytes,
                                extension = ext,
                                mimeType = mime,
                                sourceUrl = candidate
                            )
                        } else {
                            lastErrorCode = response.code
                            val errSnippet = runCatching { response.body?.string()?.take(250) }.getOrNull().orEmpty()
                            if (errSnippet.isNotBlank()) {
                                logger?.log("DownloadHTTP", "Fehler-Body (${response.code}): ${errSnippet.replace("\n", " ")}")
                            }
                            null
                        }
                    }
                }.onFailure { err ->
                    logger?.log("DownloadHTTP", "Exception für $candidate: ${err.javaClass.simpleName}: ${err.message}")
                }.getOrNull()

                if (result != null && result.bytesWritten > 0L) {
                    return@withContext result
                }
            }
        }

        val webViewCandidates = candidateUrls.filterNot { it in rejectedEncryptedCandidates }
        if (webViewBridge != null && webViewCandidates.isNotEmpty()) {
            logger?.log("Download", "Alle OkHttp-Versuche fehlgeschlagen (lastCode=$lastErrorCode) -> starte WebView-Download für $webViewCandidates")
            val wvResult = FileOutputStream(targetFile, false).use { output ->
                withContext(Dispatchers.Main) {
                    webViewBridge.downloadMp3WithWebView(
                        candidateUrls = webViewCandidates,
                        refererUrl = refererUrl,
                        outputStream = output,
                        onProgress = onProgress
                    )
                }
            }
            val header = ByteArray(64)
            val readLen = targetFile.inputStream().use { it.read(header) }.coerceAtLeast(0)
            val (ext, mime) = detectAudioContainer(header.copyOf(readLen), wvResult.contentType, wvResult.sourceUrl)
            return@withContext AudioDownloadResult(
                bytesWritten = wvResult.bytesWritten,
                extension = ext,
                mimeType = mime,
                sourceUrl = wvResult.sourceUrl
            )
        }

        if (rejectedEncryptedCandidates.isNotEmpty()) {
            throw IOException("Der Audio-Stream war verschlüsselt und konnte nicht entschlüsselt werden. Bitte den Link erneut analysieren und im Browser abspielen lassen.")
        }
        throw IOException("Audio-Download fehlgeschlagen (HTTP ${lastErrorCode ?: 403}).")
    }

    internal fun hasValidAudioContainerSignature(
        probeBuffer: ByteArray,
        length: Int,
        contentType: String?,
        sourceUrl: String
    ): Boolean {
        if (length < 12) return false
        val headerLimit = minOf(length, 64)
        val asciiHeader = probeBuffer.copyOfRange(0, headerLimit).toString(Charsets.ISO_8859_1)
        val hasMp4Box = asciiHeader.contains("ftyp") ||
            asciiHeader.contains("styp") ||
            asciiHeader.contains("moov") ||
            asciiHeader.contains("moof")
        if (hasMp4Box) return true

        val ct = contentType.orEmpty().lowercase()
        val expectsMp4 = ct.contains("mp4") || ct.contains("m4a") || sourceUrl.contains(".m4a", ignoreCase = true)
        if (expectsMp4) {
            return false
        }

        if (asciiHeader.startsWith("ID3") ||
            asciiHeader.startsWith("OggS") ||
            asciiHeader.startsWith("RIFF") ||
            asciiHeader.startsWith("fLaC")
        ) {
            return true
        }

        if (probeBuffer[0] == 0x1A.toByte() &&
            probeBuffer[1] == 0x45.toByte() &&
            probeBuffer[2] == 0xDF.toByte() &&
            probeBuffer[3] == 0xA3.toByte()
        ) {
            return true
        }

        val scanLimit = minOf(length - 1, 512)
        for (i in 0 until scanLimit) {
            if ((probeBuffer[i].toInt() and 0xFF) == 0xFF &&
                (probeBuffer[i + 1].toInt() and 0xE0) == 0xE0
            ) {
                return true
            }
        }
        return false
    }

    internal fun detectAudioContainer(
        headerBytes: ByteArray,
        contentType: String?,
        sourceUrl: String
    ): Pair<String, String> {
        val asciiHeader = headerBytes.copyOfRange(0, minOf(headerBytes.size, 32))
            .toString(Charsets.ISO_8859_1)
        val ct = contentType.orEmpty().lowercase()

        // 1. Magic-Byte-Signatur hat höchste Priorität
        if (asciiHeader.contains("ftyp") ||
            asciiHeader.contains("styp") ||
            asciiHeader.contains("moov") ||
            asciiHeader.contains("moof")
        ) {
            return "m4a" to "audio/mp4"
        }

        val hasMp3Sync = headerBytes.size >= 2 &&
            (headerBytes[0].toInt() and 0xFF) == 0xFF &&
            (headerBytes[1].toInt() and 0xE0) == 0xE0
        if (asciiHeader.startsWith("ID3") || hasMp3Sync) {
            return "mp3" to "audio/mpeg"
        }

        if (asciiHeader.startsWith("OggS")) {
            return "ogg" to "audio/ogg"
        }

        if (asciiHeader.startsWith("RIFF")) {
            return "wav" to "audio/wav"
        }

        if (headerBytes.size >= 4 &&
            headerBytes[0] == 0x1A.toByte() &&
            headerBytes[1] == 0x45.toByte() &&
            headerBytes[2] == 0xDF.toByte() &&
            headerBytes[3] == 0xA3.toByte()
        ) {
            return "webm" to "audio/webm"
        }

        // 2. HTTP / Blob Content-Type
        when {
            ct.contains("mpeg") || ct.contains("mp3") -> return "mp3" to "audio/mpeg"
            ct.contains("mp4") || ct.contains("m4a") -> return "m4a" to "audio/mp4"
            ct.contains("aac") -> return "aac" to "audio/aac"
            ct.contains("ogg") -> return "ogg" to "audio/ogg"
            ct.contains("wav") -> return "wav" to "audio/wav"
            ct.contains("webm") -> return "webm" to "audio/webm"
        }

        // 3. URL-Endung als Fallback
        return when {
            sourceUrl.contains(".m4a", ignoreCase = true) -> "m4a" to "audio/mp4"
            sourceUrl.contains(".aac", ignoreCase = true) -> "aac" to "audio/aac"
            sourceUrl.contains(".ogg", ignoreCase = true) -> "ogg" to "audio/ogg"
            sourceUrl.contains(".wav", ignoreCase = true) -> "wav" to "audio/wav"
            else -> "mp3" to "audio/mpeg"
        }
    }

    private data class HtmlFetchResult(
        val statusCode: Int,
        val finalUrl: String,
        val body: String
    )

    private data class OEmbedMetadata(
        val songUuid: String?,
        val title: String?,
        val artist: String?,
        val coverImageUrl: String?
    )

    private data class PartialTrackMetadata(
        val mp3Url: String? = null,
        val title: String? = null,
        val artist: String? = null,
        val tags: String? = null,
        val coverImageUrl: String? = null,
        val durationSeconds: Int? = null,
        val decryptedFilePath: String? = null,
        val decryptedMimeType: String? = null
    )

    private fun fetchOEmbed(url: String): OEmbedMetadata? {
        return runCatching {
            val encoded = URLEncoder.encode(url, "UTF-8")
            val oembedUrl = "https://suno.com/api/oembed?url=$encoded"
            val request = Request.Builder()
                .url(oembedUrl)
                .header("User-Agent", SunoSessionHeaders.userAgent)
                .header("Accept", "application/json")
                .build()

            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                logger?.log("oEmbed", "GET $oembedUrl -> HTTP ${response.code}, body=${raw.take(240).replace("\n", " ")}")
                if (!response.isSuccessful || raw.isBlank()) return@use null
                val json = JSONObject(raw)
                val htmlSnippet = json.optString("html", "")
                val thumb = json.optString("thumbnail_url", "").takeIf { it.isNotBlank() }
                val uuid = extractUuidFromString(htmlSnippet) ?: thumb?.let { extractUuidFromString(it) }
                OEmbedMetadata(
                    songUuid = uuid,
                    title = json.optString("title").takeIf { it.isNotBlank() },
                    artist = json.optString("author_name").takeIf { it.isNotBlank() },
                    coverImageUrl = thumb
                )
            }
        }.onFailure { err ->
            logger?.log("oEmbed", "Exception: ${err.message}")
        }.getOrNull()
    }

    private fun fetchHtmlPage(url: String): HtmlFetchResult {
        val cookie = SunoSessionHeaders.cookieHeaderFor(url)
        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", SunoSessionHeaders.userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Upgrade-Insecure-Requests", "1")

        cookie?.let { requestBuilder.header("Cookie", it) }

        client.newCall(requestBuilder.build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            val server = response.header("server").orEmpty()
            val cfRay = response.header("cf-ray").orEmpty()
            val cfMitigated = response.header("cf-mitigated").orEmpty()
            logger?.log(
                "HttpHtml",
                "GET $url -> HTTP ${response.code} (final=${response.request.url}), server=$server, cfRay=$cfRay, cfMitigated=$cfMitigated, hasCookie=${!cookie.isNullOrBlank()}, bodyLen=${body.length}"
            )
            if (response.code == 403 || response.code == 429 || response.code == 503) {
                logger?.log("HttpHtml", "Block-Snippet: ${body.take(240).replace("\n", " ")}")
                throw CloudflareBlockedException(response.code)
            }
            if (!response.isSuccessful && response.code !in 300..399) {
                throw IOException("Suno-Seite nicht erreichbar (HTTP ${response.code}).")
            }
            return HtmlFetchResult(
                statusCode = response.code,
                finalUrl = response.request.url.toString(),
                body = body
            )
        }
    }

    private fun isCloudflareChallenge(statusCode: Int, html: String): Boolean {
        if (statusCode == 403 || statusCode == 429 || statusCode == 503) return true
        return html.contains("Just a moment", ignoreCase = true) ||
            html.contains("cf-turnstile", ignoreCase = true) ||
            html.contains("Checking your browser", ignoreCase = true)
    }

    private fun extractUuidFromString(value: String): String? =
        UUID_REGEX.find(value)?.value?.lowercase()

    private fun extractCanonicalSongUrl(html: String): String? {
        val canonicalMatch = Regex(
            """<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.getOrNull(1)
            ?: Regex(
                """<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)
            ?: Regex(
                """http-equiv=["']refresh["'][^>]+url=([^"'\s>]+)""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.getOrNull(1)

        return canonicalMatch?.let(::unescapeHtml)
    }

    private fun extractUuidFromMetaOrScript(html: String): String? {
        val songLinkRegex = Regex("""https?://suno\.com/song/([0-9a-fA-F-]{36})""")
        songLinkRegex.find(html)?.groupValues?.getOrNull(1)?.let { return it.lowercase() }

        val audioCdnRegex = Regex("""https?://cdn\d*\.suno\.ai/([0-9a-fA-F-]{36})\.mp3""")
        audioCdnRegex.find(html)?.groupValues?.getOrNull(1)?.let { return it.lowercase() }

        return null
    }

    private fun parseFromHtml(html: String, songUuid: String): PartialTrackMetadata {
        if (html.isBlank()) return PartialTrackMetadata()

        val unescapedPayload = html
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\\\u0026", "&")
            .replace("\\u0026", "&")

        val ogAudio = extractMetaContent(html, "og:audio:secure_url")
            ?: extractMetaContent(html, "og:audio")
        val ogTitle = extractMetaContent(html, "og:title")
            ?: extractMetaContent(html, "twitter:title")
        val ogImage = extractMetaContent(html, "og:image")
            ?: extractMetaContent(html, "twitter:image")
        val ogDescription = extractMetaContent(html, "og:description")
            ?: extractMetaContent(html, "description")

        val audioMatches = Regex(
            """https?://(?:cdn\d*\.suno\.ai|audiopipe\.suno\.ai|studio-api\.prod\.suno\.com)[^"'\s\\<>]*(?:\.mp3|item_id=|audio)[^"'\s\\<>]*""",
            RegexOption.IGNORE_CASE
        ).findAll(unescapedPayload).map { it.value }.distinct().take(6).toList()

        if (audioMatches.isNotEmpty()) {
            logger?.log("HtmlParse", "Audio-URL-Treffer in HTML: $audioMatches")
        }

        val jsonAudioUrl = audioMatches.firstOrNull { isUsableAudioUrl(it) }
            ?: Regex(""""audio_url"\s*:\s*"(https?://[^"]+)"""")
                .findAll(unescapedPayload)
                .map { it.groupValues[1] }
                .firstOrNull { isUsableAudioUrl(it) }

        val jsonTitle = Regex(""""title"\s*:\s*"([^"]{1,140})"""")
            .findAll(unescapedPayload)
            .map { it.groupValues[1] }
            .firstOrNull { candidate ->
                candidate.isNotBlank() &&
                    !candidate.equals("Suno", ignoreCase = true) &&
                    !candidate.startsWith("http", ignoreCase = true)
            }

        val jsonArtist = Regex(""""display_name"\s*:\s*"([^"]{1,80})"""")
            .find(unescapedPayload)?.groupValues?.getOrNull(1)
            ?: Regex(""""handle"\s*:\s*"([^"]{1,80})"""")
                .find(unescapedPayload)?.groupValues?.getOrNull(1)

        val jsonTags = Regex(""""tags"\s*:\s*"([^"]{1,160})"""")
            .find(unescapedPayload)?.groupValues?.getOrNull(1)

        val jsonCover = Regex(""""image_large_url"\s*:\s*"(https?://[^"]+)"""")
            .find(unescapedPayload)?.groupValues?.getOrNull(1)
            ?: Regex(""""image_url"\s*:\s*"(https?://[^"]+)"""")
                .find(unescapedPayload)?.groupValues?.getOrNull(1)

        val jsonDuration = Regex(""""duration"\s*:\s*(\d+(?:\.\d+)?)""")
            .find(unescapedPayload)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toInt()

        val parsedArtistFromTitle = ogTitle?.let { extractArtistFromOgTitle(it) }

        return PartialTrackMetadata(
            mp3Url = listOf(jsonAudioUrl, ogAudio).mapNotNull { it?.let(::unescapeHtml) }
                .firstOrNull { isUsableAudioUrl(it) },
            title = (jsonTitle ?: ogTitle)?.let(::unescapeHtml),
            artist = (jsonArtist ?: parsedArtistFromTitle)?.let(::unescapeHtml),
            tags = (jsonTags ?: ogDescription)?.take(100)?.let(::unescapeHtml),
            coverImageUrl = (jsonCover ?: ogImage)?.let(::unescapeHtml),
            durationSeconds = jsonDuration
        )
    }

    private fun fetchClipFromApi(songUuid: String): PartialTrackMetadata? {
        val endpoints = listOf(
            "https://studio-api.prod.suno.com/api/clip/$songUuid",
            "https://suno.com/api/clip/$songUuid"
        )
        for (endpoint in endpoints) {
            val result = runCatching {
                val requestBuilder = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", SunoSessionHeaders.userAgent)
                    .header("Accept", "application/json")
                    .header("Origin", "https://suno.com")
                    .header("Referer", "https://suno.com/song/$songUuid")

                SunoSessionHeaders.cookieHeaderFor(endpoint)?.let { cookie ->
                    requestBuilder.header("Cookie", cookie)
                }

                client.newCall(requestBuilder.build()).execute().use { response ->
                    val rawJson = response.body?.string().orEmpty()
                    logger?.log("ClipAPI_HTTP", "GET $endpoint -> HTTP ${response.code}, body=${rawJson.take(260).replace("\n", " ")}")
                    if (!response.isSuccessful || rawJson.isBlank()) return@use null
                    val obj = JSONObject(rawJson)
                    val meta = obj.optJSONObject("metadata")

                    val audioUrl = obj.optString("audio_url").takeIf { isUsableAudioUrl(it) }
                    val title = obj.optString("title").takeIf { it.isNotBlank() }
                    val displayName = obj.optString("display_name").takeIf { it.isNotBlank() }
                        ?: obj.optString("handle").takeIf { it.isNotBlank() }
                    val tags = meta?.optString("tags")?.takeIf { it.isNotBlank() }
                    val cover = obj.optString("image_large_url").takeIf { it.isNotBlank() }
                        ?: obj.optString("image_url").takeIf { it.isNotBlank() }
                    val duration = meta?.optDouble("duration", -1.0)
                        ?.takeIf { !it.isNaN() && it > 0 }?.toInt()

                    PartialTrackMetadata(
                        mp3Url = audioUrl,
                        title = title,
                        artist = displayName,
                        tags = tags,
                        coverImageUrl = cover,
                        durationSeconds = duration
                    )
                }
            }.getOrNull()

            if (result != null && (isUsableAudioUrl(result.mp3Url) || !result.title.isNullOrBlank())) {
                return result
            }
        }
        return null
    }

    private fun verifyUrlReachable(candidate: String): Boolean {
        if (!isUsableAudioUrl(candidate)) return false
        return runCatching {
            val requestBuilder = Request.Builder()
                .url(candidate)
                .head()
                .header("User-Agent", SunoSessionHeaders.userAgent)
            SunoSessionHeaders.cookieHeaderFor(candidate)?.let { cookie ->
                requestBuilder.header("Cookie", cookie)
            }
            client.newCall(requestBuilder.build()).execute().use { response ->
                val len = response.header("Content-Length")?.toLongOrNull() ?: -1L
                logger?.log("CdnHead", "HEAD $candidate -> HTTP ${response.code}, len=$len")
                response.isSuccessful && (len < 0L || len >= 24_000L)
            }
        }.getOrDefault(false)
    }

    private fun verifyCdnFallback(songUuid: String): String? {
        val candidates = listOf(
            "https://cdn1.suno.ai/$songUuid.mp3",
            "https://cdn2.suno.ai/$songUuid.mp3"
        )
        return candidates.firstOrNull { verifyUrlReachable(it) }
    }

    private fun extractMetaContent(html: String, key: String): String? {
        val escapedKey = Regex.escape(key)
        val patternA = Regex(
            """<meta[^>]+(?:property|name)=["']$escapedKey["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        val patternB = Regex(
            """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']$escapedKey["']""",
            RegexOption.IGNORE_CASE
        )
        return (patternA.find(html) ?: patternB.find(html))?.groupValues?.getOrNull(1)
    }

    private fun extractArtistFromOgTitle(ogTitle: String): String? {
        val byIndex = ogTitle.lastIndexOf(" by ")
        if (byIndex != -1) {
            return ogTitle.substring(byIndex + 4)
                .removeSuffix("| Suno")
                .removeSuffix("- Suno")
                .trim()
                .takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s*\|\s*Suno.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+by\s+@?[A-Za-z0-9_.\-\s]+$"""), "")
            .trim()
            .ifBlank { "Suno Track" }
    }

    private fun unescapeHtml(value: String): String {
        return value
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
    }
}
