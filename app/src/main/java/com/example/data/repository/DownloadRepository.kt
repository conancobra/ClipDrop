package com.example.data.repository

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import com.example.data.engine.AudioMp3Converter
import com.example.data.engine.CobaltDownloaderEngine
import com.example.data.engine.ExtractionResult
import com.example.data.engine.SunoExtractorService
import com.example.data.engine.VideoAudioMuxer
import com.example.data.engine.VideoMetadataExtractor
import com.example.data.engine.WebViewSunoBridge
import com.example.data.engine.YouTubeExtractionResult
import com.example.data.engine.YouTubeExtractorEngine
import com.example.data.local.DownloadDao
import com.example.data.model.DownloadItem
import com.example.data.model.DownloadStatus
import com.example.data.model.PlatformType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.DecimalFormat
import java.util.concurrent.TimeUnit

data class ActiveDownloadState(
    val isRunning: Boolean = false,
    val downloadId: Long = 0,
    val url: String = "",
    val title: String = "",
    val platform: PlatformType = PlatformType.OTHER,
    val progress: Float = 0f,
    val speed: String = "",
    val status: DownloadStatus = DownloadStatus.PENDING,
    val statusText: String = "",
    val localFilePath: String? = null
)

class DownloadRepository(
    private val context: Context,
    private val dao: DownloadDao,
    private val extractor: VideoMetadataExtractor = VideoMetadataExtractor(),
    val cobaltEngine: CobaltDownloaderEngine = CobaltDownloaderEngine(context),
    private val youTubeExtractor: YouTubeExtractorEngine = YouTubeExtractorEngine(),
    val sunoWebViewBridge: WebViewSunoBridge = WebViewSunoBridge(),
    private val sunoExtractor: SunoExtractorService = SunoExtractorService(webViewBridge = sunoWebViewBridge),
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    val allDownloads: Flow<List<DownloadItem>> = dao.getAllDownloads()

    private val _activeDownload = MutableStateFlow(ActiveDownloadState())
    val activeDownload = _activeDownload.asStateFlow()

    private val _convertingMp3Ids = MutableStateFlow<Set<Long>>(emptySet())
    val convertingMp3Ids = _convertingMp3Ids.asStateFlow()

    private var activeJob: Job? = null
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    init {
        scope.launch {
            try {
                dao.cleanupIncompleteDownloads()
            } catch (e: Exception) {
                Log.e("DownloadRepo", "Cleanup incomplete error: ${e.message}")
            }
            migrateExistingDownloadsToMediaStore()
        }
    }

    fun startDownload(url: String, quality: String = "1080p") {
        if (_activeDownload.value.isRunning) return

        activeJob?.cancel()
        activeJob = scope.launch {
            val cleanUrl = PlatformType.extractUrlFromText(url) ?: url.trim()
            val platform = PlatformType.fromUrl(cleanUrl)
            var targetFile: File? = null
            val tempFiles = mutableListOf<File>()

            _activeDownload.value = ActiveDownloadState(
                isRunning = true,
                url = cleanUrl,
                title = if (platform == PlatformType.SUNO) "Analysiere Suno-Link..." else "Analysiere Video-Link...",
                platform = platform,
                progress = 0.05f,
                speed = "Initialisiere",
                status = DownloadStatus.ANALYZING,
                statusText = "Extrahiere Metadaten..."
            )

            try {
                val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                    ?: File(context.filesDir, "movies")
                if (!moviesDir.exists()) moviesDir.mkdirs()

                val isAudioRequested = quality.equals("MP3", ignoreCase = true) || platform == PlatformType.SUNO
                var effectiveQuality = if (platform == PlatformType.SUNO) "MP3" else quality
                var finalTitle = if (platform == PlatformType.SUNO) "Suno Track" else "Video von ${platform.displayName}"
                var finalAuthor = platform.displayName
                var finalThumb = ""
                var finalDurationSec = 0
                var finalExtension = if (isAudioRequested) "mp3" else "mp4"
                var isAudioOutput = isAudioRequested

                if (platform == PlatformType.YOUTUBE) {
                    _activeDownload.value = _activeDownload.value.copy(
                        status = DownloadStatus.ANALYZING,
                        statusText = "Analysiere YouTube-Streams..."
                    )

                    val ytResult = youTubeExtractor.extractYouTube(cleanUrl, quality)
                    var downloaded = false
                    var lastYtError = "YouTube-Download fehlgeschlagen."

                    if (ytResult !is YouTubeExtractionResult.Failure) {
                        try {
                            val resultFile = executeYouTubeResult(
                                ytResult = ytResult,
                                moviesDir = moviesDir,
                                tempFiles = tempFiles,
                                convertAudioToMp3 = isAudioRequested
                            ) { title, author, thumb, dur, ext, isAudio ->
                                finalTitle = title
                                finalAuthor = author
                                finalThumb = thumb
                                finalDurationSec = dur
                                finalExtension = ext
                                isAudioOutput = isAudio
                            }
                            targetFile = resultFile
                            downloaded = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            lastYtError = e.localizedMessage ?: lastYtError
                            Log.w("DownloadRepo", "Primary YouTube download failed: $lastYtError")
                            targetFile?.takeIf { it.exists() }?.delete()
                            targetFile = null
                        }
                    } else {
                        lastYtError = ytResult.errorMessage
                        if (ytResult.isPermanent) {
                            throw IOException(ytResult.errorMessage)
                        }
                    }

                    // Backup 1: Direct multi-client InnerTube extraction (ANDROID_VR / IOS / TVHTML5)
                    if (!downloaded) {
                        _activeDownload.value = _activeDownload.value.copy(
                            status = DownloadStatus.ANALYZING,
                            progress = 0.06f,
                            statusText = "Versuche alternativen YouTube-Client..."
                        )
                        val innerResult = youTubeExtractor.extractViaInnerTube(cleanUrl, quality)
                        if (innerResult !is YouTubeExtractionResult.Failure) {
                            try {
                                val resultFile = executeYouTubeResult(
                                    ytResult = innerResult,
                                    moviesDir = moviesDir,
                                    tempFiles = tempFiles,
                                    convertAudioToMp3 = isAudioRequested
                                ) { title, author, thumb, dur, ext, isAudio ->
                                    finalTitle = title
                                    finalAuthor = author
                                    finalThumb = thumb
                                    finalDurationSec = dur
                                    finalExtension = ext
                                    isAudioOutput = isAudio
                                }
                                targetFile = resultFile
                                downloaded = true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                lastYtError = e.localizedMessage ?: lastYtError
                                Log.w("DownloadRepo", "InnerTube fallback download failed: $lastYtError")
                                targetFile?.takeIf { it.exists() }?.delete()
                                targetFile = null
                            }
                        }
                    }

                    // Backup 2: Cobalt engine fallback
                    if (!downloaded) {
                        _activeDownload.value = _activeDownload.value.copy(
                            status = DownloadStatus.ANALYZING,
                            progress = 0.07f,
                            statusText = "Versuche Ersatz-Server..."
                        )
                        val info = try { extractor.extractInfo(cleanUrl) } catch (_: Exception) { null }
                        if (info != null) {
                            finalTitle = info.title
                            finalAuthor = info.author
                            finalThumb = info.thumbnailUrl
                        }

                        when (val extraction = cobaltEngine.extractMedia(cleanUrl, quality)) {
                            is ExtractionResult.Success -> {
                                if (extraction.title.isNotBlank()) finalTitle = extraction.title
                                finalExtension = if (isAudioRequested || extraction.filename.endsWith(".mp3")) "mp3" else "mp4"
                                isAudioOutput = finalExtension == "mp3"
                                val cleanPrefix = cleanFilePrefix(finalTitle)
                                val outFile = File(moviesDir, "${cleanPrefix}_${System.currentTimeMillis()}.$finalExtension")
                                    .also { targetFile = it }

                                _activeDownload.value = _activeDownload.value.copy(
                                    title = finalTitle,
                                    status = DownloadStatus.DOWNLOADING,
                                    progress = 0.10f,
                                    statusText = "Lade Video herunter..."
                                )
                                downloadStreamToFile(
                                    streamUrl = extraction.directDownloadUrl,
                                    destFile = outFile,
                                    progressStart = 0.10f,
                                    progressEnd = 0.98f,
                                    stagePrefix = if (isAudioOutput) "Audio" else "Video"
                                )
                                downloaded = true
                            }
                            is ExtractionResult.Failure -> {
                                throw IOException(lastYtError)
                            }
                        }
                    }

                    if (!downloaded || targetFile == null) {
                        throw IOException(lastYtError)
                    }
                } else if (platform == PlatformType.SUNO) {
                    val resolved = sunoExtractor.resolveTrack(cleanUrl) { stage ->
                        _activeDownload.value = _activeDownload.value.copy(
                            status = DownloadStatus.ANALYZING,
                            statusText = stage
                        )
                    }

                    finalTitle = resolved.title
                    finalAuthor = resolved.artist
                    finalThumb = resolved.coverImageUrl.orEmpty()
                    finalDurationSec = resolved.durationSeconds ?: 0
                    finalExtension = "mp3"
                    isAudioOutput = true
                    effectiveQuality = "MP3"

                    val ts = System.currentTimeMillis()
                    val cleanPrefix = cleanFilePrefix(finalTitle)
                    val outMp3 = File(moviesDir, "${cleanPrefix}_$ts.mp3")

                    val decryptedFile = resolved.decryptedFilePath?.let { File(it) }
                        ?.takeIf { it.exists() && it.length() >= 24_000L }
                        ?.also { tempFiles.add(it) }

                    var sourceAudioFile: File? = null
                    var sourceExtension = "mp3"

                    if (decryptedFile != null && VideoAudioMuxer.isValidMediaFile(decryptedFile, requireVideoTrack = false)) {
                        val header = ByteArray(64)
                        val readLen = decryptedFile.inputStream().use { it.read(header) }.coerceAtLeast(0)
                        val (ext, _) = sunoExtractor.detectAudioContainer(
                            headerBytes = header.copyOf(readLen),
                            contentType = resolved.decryptedMimeType,
                            sourceUrl = resolved.mp3Url
                        )
                        sourceAudioFile = decryptedFile
                        sourceExtension = ext
                    }

                    if (sourceAudioFile == null) {
                        val rawAudioFile = File(moviesDir, ".tmp_suno_raw_${cleanPrefix}_$ts.bin")
                            .also { tempFiles.add(it) }
                        _activeDownload.value = _activeDownload.value.copy(
                            title = finalTitle,
                            status = DownloadStatus.DOWNLOADING,
                            progress = 0.14f,
                            speed = "Audio",
                            statusText = "Lade Suno-Track herunter..."
                        )
                        val dlStart = System.currentTimeMillis()
                        val dlResult = sunoExtractor.downloadAudioToFile(
                            mp3Url = resolved.mp3Url,
                            refererUrl = resolved.canonicalUrl,
                            targetFile = rawAudioFile,
                            onProgress = { downloadedBytes, totalBytes ->
                                updateProgressUi(
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes,
                                    startTime = dlStart,
                                    progressStart = 0.14f,
                                    progressEnd = 0.78f,
                                    stagePrefix = "Suno Audio"
                                )
                            }
                        )
                        if (!VideoAudioMuxer.isValidMediaFile(rawAudioFile, requireVideoTrack = false)) {
                            throw IOException("Die heruntergeladene Suno-Audiodatei ist beschädigt oder leer.")
                        }
                        sourceAudioFile = rawAudioFile
                        sourceExtension = dlResult.extension
                    }

                    if (sourceExtension.equals("mp3", ignoreCase = true)) {
                        _activeDownload.value = _activeDownload.value.copy(
                            title = finalTitle,
                            status = DownloadStatus.DOWNLOADING,
                            progress = 0.92f,
                            speed = "MP3",
                            statusText = "Speichere MP3..."
                        )
                        sourceAudioFile.copyTo(outMp3, overwrite = true)
                    } else {
                        _activeDownload.value = _activeDownload.value.copy(
                            title = finalTitle,
                            status = DownloadStatus.DOWNLOADING,
                            progress = 0.80f,
                            speed = "MP3",
                            statusText = "Konvertiere Suno-Track zu MP3..."
                        )
                        AudioMp3Converter.convertMediaToMp3(sourceAudioFile, outMp3) { p ->
                            _activeDownload.value = _activeDownload.value.copy(
                                progress = (0.80f + p * 0.18f).coerceIn(0.80f, 0.98f)
                            )
                        }
                    }
                    targetFile = outMp3
                } else {
                    // Non-YouTube platforms (TikTok, Instagram, Facebook, X, Reddit, Pinterest, direct media)
                    val info = try { extractor.extractInfo(cleanUrl) } catch (_: Exception) { null }
                    if (info != null) {
                        finalTitle = info.title
                        finalAuthor = info.author
                        finalThumb = info.thumbnailUrl
                        finalDurationSec = info.durationSec
                    }

                    _activeDownload.value = _activeDownload.value.copy(
                        title = finalTitle,
                        status = DownloadStatus.ANALYZING,
                        statusText = "Löse Video-Stream auf..."
                    )

                    val isDirectMedia = cleanUrl.lowercase().let {
                        it.endsWith(".mp4") || it.endsWith(".webm") || it.endsWith(".mp3") || it.endsWith(".m4a")
                    }

                    val directDownloadUrl: String
                    val directFilename: String?

                    if (isDirectMedia) {
                        directDownloadUrl = cleanUrl
                        directFilename = cleanUrl.substringAfterLast("/").substringBefore("?")
                    } else {
                        when (val extraction = cobaltEngine.extractMedia(cleanUrl, quality)) {
                            is ExtractionResult.Success -> {
                                directDownloadUrl = extraction.directDownloadUrl
                                directFilename = extraction.filename
                                if (extraction.title.isNotBlank()) {
                                    finalTitle = extraction.title
                                }
                            }
                            is ExtractionResult.Failure -> {
                                throw IOException(extraction.errorMessage)
                            }
                        }
                    }

                    if (directDownloadUrl.isBlank()) {
                        throw IOException("Download-URL konnte nicht ermittelt werden.")
                    }

                    finalExtension = when {
                        isAudioRequested || directFilename?.endsWith(".mp3") == true -> "mp3"
                        directFilename?.endsWith(".m4a") == true -> "m4a"
                        else -> "mp4"
                    }
                    isAudioOutput = finalExtension == "mp3" || finalExtension == "m4a"

                    val cleanPrefix = cleanFilePrefix(finalTitle)
                    val outFile = File(moviesDir, "${cleanPrefix}_${System.currentTimeMillis()}.$finalExtension")
                        .also { targetFile = it }

                    _activeDownload.value = _activeDownload.value.copy(
                        title = finalTitle,
                        status = DownloadStatus.DOWNLOADING,
                        progress = 0.08f,
                        statusText = "Lade Video herunter..."
                    )

                    downloadStreamToFile(
                        streamUrl = directDownloadUrl,
                        destFile = outFile,
                        progressStart = 0.08f,
                        progressEnd = 0.98f,
                        stagePrefix = if (isAudioOutput) "Audio" else "Video"
                    )
                }

                // Strictly verify that the downloaded file is a real, non-empty, playable media file!
                val completedFile = targetFile ?: throw IOException("Keine Ausgabedatei erstellt.")
                if (!VideoAudioMuxer.isValidMediaFile(completedFile, requireVideoTrack = !isAudioOutput)) {
                    completedFile.delete()
                    throw IOException("Die heruntergeladene Datei ist leer oder ungültig.")
                }

                val finalSizeBytes = completedFile.length()
                val publicMediaUri = exportToPublicGallery(completedFile, finalTitle, isAudioOutput)

                val completedItem = DownloadItem(
                    url = cleanUrl,
                    title = finalTitle,
                    author = finalAuthor,
                    platform = platform.name,
                    thumbnailUrl = finalThumb,
                    localFilePath = completedFile.absolutePath,
                    publicMediaUri = publicMediaUri,
                    fileSizeBytes = finalSizeBytes,
                    durationSec = finalDurationSec,
                    quality = effectiveQuality,
                    status = DownloadStatus.COMPLETED.name,
                    progress = 1.0f,
                    downloadSpeed = "Fertig",
                    timestamp = System.currentTimeMillis()
                )
                val insertedId = dao.insertDownload(completedItem)

                _activeDownload.value = _activeDownload.value.copy(
                    isRunning = false,
                    downloadId = insertedId,
                    title = finalTitle,
                    progress = 1.0f,
                    status = DownloadStatus.COMPLETED,
                    statusText = if (isAudioOutput) "Gespeichert in Musik/ClipDrop!" else "Gespeichert in Galerie & Filme/ClipDrop!",
                    speed = "Fertig",
                    localFilePath = completedFile.absolutePath
                )

                delay(2500)
                if (_activeDownload.value.status == DownloadStatus.COMPLETED) {
                    resetActiveDownload()
                }
            } catch (e: CancellationException) {
                targetFile?.takeIf { it.exists() }?.delete()
                _activeDownload.value = ActiveDownloadState(
                    isRunning = false,
                    status = DownloadStatus.CANCELLED,
                    statusText = "Download abgebrochen"
                )
                delay(2000)
                if (_activeDownload.value.status == DownloadStatus.CANCELLED) {
                    resetActiveDownload()
                }
            } catch (e: Exception) {
                targetFile?.takeIf { it.exists() }?.delete()
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unbekannter Download-Fehler"
                Log.e("DownloadRepo", "Download failed for $cleanUrl: $msg", e)
                _activeDownload.value = ActiveDownloadState(
                    isRunning = false,
                    url = cleanUrl,
                    platform = platform,
                    status = DownloadStatus.FAILED,
                    statusText = msg
                )
                delay(3500)
                if (_activeDownload.value.status == DownloadStatus.FAILED) {
                    resetActiveDownload()
                }
            } finally {
                if (platform == PlatformType.SUNO) {
                    sunoWebViewBridge.cancelActiveTask()
                }
                for (tmp in tempFiles) {
                    try {
                        if (tmp.exists()) tmp.delete()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun executeYouTubeResult(
        ytResult: YouTubeExtractionResult,
        moviesDir: File,
        tempFiles: MutableList<File>,
        convertAudioToMp3: Boolean,
        onMetadata: (title: String, author: String, thumb: String, dur: Int, ext: String, isAudio: Boolean) -> Unit
    ): File {
        return when (ytResult) {
            is YouTubeExtractionResult.AdaptivePair -> {
                onMetadata(ytResult.title, ytResult.author, ytResult.thumbnailUrl, ytResult.durationSec, "mp4", false)
                val cleanPrefix = cleanFilePrefix(ytResult.title)
                val ts = System.currentTimeMillis()
                val tempVideo = File(moviesDir, ".tmp_v_${cleanPrefix}_$ts.mp4").also { tempFiles.add(it) }
                val tempAudio = File(moviesDir, ".tmp_a_${cleanPrefix}_$ts.m4a").also { tempFiles.add(it) }
                val outFile = File(moviesDir, "${cleanPrefix}_$ts.mp4")

                val adaptiveSucceeded = try {
                    _activeDownload.value = _activeDownload.value.copy(
                        title = ytResult.title,
                        status = DownloadStatus.DOWNLOADING,
                        progress = 0.08f,
                        statusText = "Lade YouTube-Video (HD)..."
                    )
                    downloadStreamToFile(
                        streamUrl = ytResult.videoUrl,
                        destFile = tempVideo,
                        progressStart = 0.08f,
                        progressEnd = 0.72f,
                        stagePrefix = "Video"
                    )

                    _activeDownload.value = _activeDownload.value.copy(
                        statusText = "Lade Audiospur..."
                    )
                    downloadStreamToFile(
                        streamUrl = ytResult.audioUrl,
                        destFile = tempAudio,
                        progressStart = 0.72f,
                        progressEnd = 0.92f,
                        stagePrefix = "Audio"
                    )

                    _activeDownload.value = _activeDownload.value.copy(
                        progress = 0.94f,
                        speed = "Muxing",
                        statusText = "Füge Video & Ton zusammen..."
                    )
                    VideoAudioMuxer.muxVideoAndAudio(
                        videoPath = tempVideo.absolutePath,
                        audioPath = tempAudio.absolutePath,
                        outputPath = outFile.absolutePath
                    )
                    VideoAudioMuxer.isValidMediaFile(outFile, requireVideoTrack = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("DownloadRepo", "Adaptive stream failed (${e.message}), checking progressive fallback")
                    false
                }

                if (!adaptiveSucceeded) {
                    outFile.takeIf { it.exists() }?.delete()
                    val fallbackUrl = ytResult.fallbackMuxedUrl
                        ?: throw IOException("YouTube HD-Stream konnte nicht geladen werden (HTTP 403/Limit).")

                    _activeDownload.value = _activeDownload.value.copy(
                        title = ytResult.title,
                        status = DownloadStatus.DOWNLOADING,
                        progress = 0.12f,
                        statusText = "Lade Standard-Stream..."
                    )
                    downloadStreamToFile(
                        streamUrl = fallbackUrl,
                        destFile = outFile,
                        progressStart = 0.12f,
                        progressEnd = 0.98f,
                        stagePrefix = "Video"
                    )
                }
                outFile
            }

            is YouTubeExtractionResult.SingleStream -> {
                val ts = System.currentTimeMillis()
                val cleanPrefix = cleanFilePrefix(ytResult.title)
                if (ytResult.isAudio && convertAudioToMp3 && ytResult.fileExtension != "mp3") {
                    val tempAudio = File(moviesDir, ".tmp_aud_${cleanPrefix}_$ts.${ytResult.fileExtension}")
                        .also { tempFiles.add(it) }
                    val outMp3 = File(moviesDir, "${cleanPrefix}_$ts.mp3")

                    onMetadata(ytResult.title, ytResult.author, ytResult.thumbnailUrl, ytResult.durationSec, "mp3", true)

                    _activeDownload.value = _activeDownload.value.copy(
                        title = ytResult.title,
                        status = DownloadStatus.DOWNLOADING,
                        progress = 0.08f,
                        statusText = "Lade Audiospur..."
                    )
                    downloadStreamToFile(
                        streamUrl = ytResult.url,
                        destFile = tempAudio,
                        progressStart = 0.08f,
                        progressEnd = 0.78f,
                        stagePrefix = "Audio"
                    )

                    _activeDownload.value = _activeDownload.value.copy(
                        progress = 0.80f,
                        speed = "MP3",
                        statusText = "Konvertiere zu MP3..."
                    )
                    AudioMp3Converter.convertMediaToMp3(tempAudio, outMp3) { p ->
                        _activeDownload.value = _activeDownload.value.copy(
                            progress = (0.80f + p * 0.18f).coerceIn(0.80f, 0.98f)
                        )
                    }
                    outMp3
                } else {
                    val outFile = File(moviesDir, "${cleanPrefix}_$ts.${ytResult.fileExtension}")
                    onMetadata(
                        ytResult.title,
                        ytResult.author,
                        ytResult.thumbnailUrl,
                        ytResult.durationSec,
                        ytResult.fileExtension,
                        ytResult.isAudio
                    )

                    _activeDownload.value = _activeDownload.value.copy(
                        title = ytResult.title,
                        status = DownloadStatus.DOWNLOADING,
                        progress = 0.08f,
                        statusText = if (ytResult.isAudio) "Lade Audio herunter..." else "Lade YouTube-Video..."
                    )
                    downloadStreamToFile(
                        streamUrl = ytResult.url,
                        destFile = outFile,
                        progressStart = 0.08f,
                        progressEnd = 0.98f,
                        stagePrefix = if (ytResult.isAudio) "Audio" else "Video"
                    )
                    outFile
                }
            }

            is YouTubeExtractionResult.Failure -> throw IOException(ytResult.errorMessage)
        }
    }

    /**
     * Converts an already-downloaded video item in Mediathek into a genuine MP3 file,
     * exports it to Music/ClipDrop, and registers it in Mediathek alongside the video.
     */
    suspend fun convertExistingDownloadToMp3(item: DownloadItem): Result<DownloadItem> = withContext(Dispatchers.IO) {
        if (isAudioItem(item)) {
            return@withContext Result.failure(IllegalStateException("Diese Datei ist bereits eine Audiodatei."))
        }

        val sourcePath = item.localFilePath
        if (sourcePath.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException("Lokale Videodatei nicht gefunden."))
        }
        val sourceFile = File(sourcePath)
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return@withContext Result.failure(IllegalStateException("Videodatei existiert nicht mehr auf dem Gerät."))
        }

        _convertingMp3Ids.value = _convertingMp3Ids.value + item.id
        var mp3File: File? = null

        try {
            val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: File(context.filesDir, "movies")
            if (!moviesDir.exists()) moviesDir.mkdirs()

            val cleanPrefix = cleanFilePrefix(item.title)
            val targetMp3 = File(moviesDir, "${cleanPrefix}_mp3_${System.currentTimeMillis()}.mp3")
                .also { mp3File = it }

            AudioMp3Converter.convertMediaToMp3(sourceFile, targetMp3)

            if (!VideoAudioMuxer.isValidMediaFile(targetMp3, requireVideoTrack = false)) {
                targetMp3.delete()
                return@withContext Result.failure(IOException("Konvertierte MP3-Datei ist ungültig."))
            }

            val publicMediaUri = exportToPublicGallery(targetMp3, item.title, isAudio = true)
            val mp3Item = DownloadItem(
                url = item.url,
                title = "${item.title} (MP3)",
                author = item.author,
                platform = item.platform,
                thumbnailUrl = item.thumbnailUrl,
                localFilePath = targetMp3.absolutePath,
                publicMediaUri = publicMediaUri,
                fileSizeBytes = targetMp3.length(),
                durationSec = item.durationSec,
                quality = "MP3",
                status = DownloadStatus.COMPLETED.name,
                progress = 1.0f,
                downloadSpeed = "Fertig",
                timestamp = System.currentTimeMillis()
            )
            val insertedId = dao.insertDownload(mp3Item)
            Result.success(mp3Item.copy(id = insertedId))
        } catch (e: Exception) {
            mp3File?.takeIf { it.exists() }?.delete()
            Log.e("DownloadRepo", "MP3 conversion error: ${e.message}", e)
            Result.failure(e)
        } finally {
            _convertingMp3Ids.value = _convertingMp3Ids.value - item.id
        }
    }

    private fun downloadStreamToFile(
        streamUrl: String,
        destFile: File,
        progressStart: Float,
        progressEnd: Float,
        stagePrefix: String
    ) {
        val matchedUserAgent = YouTubeExtractorEngine.resolveUserAgentForUrl(streamUrl)
        val isGoogleVideo = streamUrl.contains("googlevideo.com")
        var lastException: Exception? = null

        // Attempt 1: direct stream; Attempt 2: chunked Range requests on googlevideo.com or retry
        for (attempt in 1..2) {
            try {
                if (attempt == 2 && isGoogleVideo) {
                    downloadGoogleVideoInChunks(
                        streamUrl = streamUrl,
                        userAgent = matchedUserAgent,
                        destFile = destFile,
                        progressStart = progressStart,
                        progressEnd = progressEnd,
                        stagePrefix = stagePrefix
                    )
                } else {
                    downloadSingleGet(
                        streamUrl = streamUrl,
                        userAgent = matchedUserAgent,
                        destFile = destFile,
                        progressStart = progressStart,
                        progressEnd = progressEnd,
                        stagePrefix = stagePrefix
                    )
                }

                if (destFile.exists() && destFile.length() > 0L) {
                    return
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = e
                Log.w("DownloadRepo", "Download attempt $attempt failed for $stagePrefix: ${e.message}")
                destFile.takeIf { it.exists() }?.delete()
            }
        }

        throw lastException ?: IOException("Download fehlgeschlagen.")
    }

    private fun downloadSingleGet(
        streamUrl: String,
        userAgent: String,
        destFile: File,
        progressStart: Float,
        progressEnd: Float,
        stagePrefix: String
    ) {
        val downloadRequest = Request.Builder()
            .url(streamUrl)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .build()

        httpClient.newCall(downloadRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Server antwortete mit Statuscode: ${response.code}")
            }

            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.startsWith("text/") ||
                contentType.contains("html") ||
                contentType.contains("json") ||
                contentType.contains("xml")
            ) {
                throw IOException("Server lieferte keine gültige Mediendatei ($contentType).")
            }

            val body = response.body ?: throw IOException("Server-Antwort ist leer.")
            val totalBytes = body.contentLength()

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(32768)
                    var bytesRead: Int
                    var downloadedBytes = 0L
                    val startTime = System.currentTimeMillis()
                    var lastUiUpdateMs = 0L

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        downloadedBytes += bytesRead

                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 120L || (totalBytes > 0 && downloadedBytes >= totalBytes)) {
                            lastUiUpdateMs = now
                            updateProgressUi(downloadedBytes, totalBytes, startTime, progressStart, progressEnd, stagePrefix)
                        }
                    }
                }
            }
        }
    }

    private fun downloadGoogleVideoInChunks(
        streamUrl: String,
        userAgent: String,
        destFile: File,
        progressStart: Float,
        progressEnd: Float,
        stagePrefix: String
    ) {
        val chunkSize = 2L * 1024L * 1024L // 2 MB chunks to avoid YouTube connection resets/throttling
        var offset = 0L
        var totalSize = -1L
        val startTime = System.currentTimeMillis()

        FileOutputStream(destFile).use { output ->
            while (totalSize < 0 || offset < totalSize) {
                val endByte = if (totalSize > 0) minOf(offset + chunkSize - 1, totalSize - 1) else offset + chunkSize - 1
                val chunkReq = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", userAgent)
                    .header("Accept", "*/*")
                    .header("Range", "bytes=$offset-$endByte")
                    .build()

                var bytesThisChunk = 0L
                httpClient.newCall(chunkReq).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IOException("Server antwortete mit Statuscode: ${resp.code}")
                    }
                    val contentRange = resp.header("Content-Range")
                    if (contentRange != null && contentRange.contains("/")) {
                        val parsedTotal = contentRange.substringAfter("/").toLongOrNull()
                        if (parsedTotal != null && parsedTotal > 0) {
                            totalSize = parsedTotal
                        }
                    } else if (totalSize < 0 && resp.code == 200) {
                        totalSize = resp.body?.contentLength() ?: -1L
                    }

                    val body = resp.body ?: throw IOException("Leerer Chunk.")
                    body.byteStream().use { input ->
                        val buffer = ByteArray(32768)
                        var n: Int
                        while (input.read(buffer).also { n = it } != -1) {
                            output.write(buffer, 0, n)
                            bytesThisChunk += n
                            offset += n
                            updateProgressUi(offset, totalSize, startTime, progressStart, progressEnd, stagePrefix)
                        }
                    }
                }

                if (bytesThisChunk == 0L) break
                if (totalSize < 0 && bytesThisChunk < chunkSize) break
            }
        }
    }

    private fun updateProgressUi(
        downloadedBytes: Long,
        totalBytes: Long,
        startTime: Long,
        progressStart: Float,
        progressEnd: Float,
        stagePrefix: String
    ) {
        val now = System.currentTimeMillis()
        val rawRatio = if (totalBytes > 0) {
            (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
        } else {
            (1f - 1f / (1f + downloadedBytes / (4f * 1024f * 1024f))).coerceIn(0.05f, 0.95f)
        }

        val scaledProgress = (progressStart + (progressEnd - progressStart) * rawRatio)
            .coerceIn(progressStart, progressEnd)

        val elapsedSec = ((now - startTime) / 1000.0).coerceAtLeast(0.1)
        val mbps = (downloadedBytes / (1024.0 * 1024.0)) / elapsedSec
        val speedStr = "${DecimalFormat("#0.0").format(mbps)} MB/s"

        val downloadedMB = downloadedBytes / (1024.0 * 1024.0)
        val statusMsg = if (totalBytes > 0) {
            val totalMB = totalBytes / (1024.0 * 1024.0)
            "$stagePrefix: ${DecimalFormat("#0.0").format(downloadedMB)} MB / ${DecimalFormat("#0.0").format(totalMB)} MB"
        } else {
            "$stagePrefix: ${DecimalFormat("#0.0").format(downloadedMB)} MB geladen"
        }

        _activeDownload.value = _activeDownload.value.copy(
            progress = scaledProgress,
            speed = speedStr,
            statusText = statusMsg
        )
    }

    fun resetActiveDownload() {
        _activeDownload.value = ActiveDownloadState(
            isRunning = false,
            status = DownloadStatus.PENDING,
            statusText = ""
        )
    }

    fun cancelActiveDownload() {
        sunoWebViewBridge.cancelActiveTask()
        activeJob?.cancel()
        _activeDownload.value = ActiveDownloadState(isRunning = false, status = DownloadStatus.CANCELLED)
    }

    suspend fun deleteDownload(item: DownloadItem) = withContext(Dispatchers.IO) {
        val isAudio = isAudioItem(item)
        var expectedSize = item.fileSizeBytes

        if (!item.localFilePath.isNullOrBlank()) {
            val file = File(item.localFilePath)
            if (file.exists()) {
                if (expectedSize <= 0L) expectedSize = file.length()
                file.delete()
            }
        }

        deleteFromPublicGallery(item, isAudio, expectedSize)
        dao.deleteDownload(item)
    }

    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        val items = dao.getAllDownloadsList()
        for (item in items) {
            deleteDownload(item)
        }
        dao.clearAll()
    }

    fun isAudioItem(item: DownloadItem): Boolean {
        val path = item.localFilePath.orEmpty().lowercase()
        return item.quality.equals("MP3", ignoreCase = true) ||
            path.endsWith(".mp3") ||
            path.endsWith(".m4a") ||
            path.endsWith(".webm")
    }

    private fun mimeTypeForFile(file: File): String {
        return when (file.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "webm" -> "audio/webm"
            else -> "video/mp4"
        }
    }

    fun openVideo(item: DownloadItem) {
        if (item.localFilePath.isNullOrBlank()) return
        val file = File(item.localFilePath)
        if (!file.exists()) return

        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val mimeType = if (isAudioItem(item)) "audio/*" else "video/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            // Fallback
        }
    }

    fun getFolderDocumentsUri(isAudio: Boolean): Uri {
        val relativePath = if (isAudio) {
            "${Environment.DIRECTORY_MUSIC}/ClipDrop"
        } else {
            "${Environment.DIRECTORY_MOVIES}/ClipDrop"
        }
        return DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:$relativePath"
        )
    }

    fun openMediaFolder(isAudio: Boolean): Boolean {
        val folderUri = getFolderDocumentsUri(isAudio)

        // Ensure directory exists on legacy/writable paths if possible
        try {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                ),
                "ClipDrop"
            )
            if (!publicDir.exists()) publicDir.mkdirs()
        } catch (_: Exception) {}

        val mimeCandidates = listOf(
            DocumentsContract.Document.MIME_TYPE_DIR,
            "resource/folder"
        )

        for (mime in mimeCandidates) {
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(folderUri, mime)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
                // Try next handler
            }
        }
        return false
    }

    fun openContentUri(uri: Uri, isAudio: Boolean) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (isAudio) "audio/*" else "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun openGallery() {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                type = "video/*"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Galerie öffnen").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            try {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_APP_GALLERY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (_: Exception) {}
        }
    }

    fun openDownloadsFolder() {
        try {
            val intent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            openGallery()
        }
    }

    private fun cleanFilePrefix(title: String): String {
        return title.replace(Regex("[^a-zA-Z0-9.-]"), "_").take(35).ifBlank { "clipdrop" }
    }

    fun exportToPublicGallery(file: File, title: String, isAudio: Boolean): String? {
        val extension = file.extension.ifBlank { if (isAudio) "mp3" else "mp4" }
        val mimeType = mimeTypeForFile(file)
        val cleanTitle = cleanFilePrefix(title)
        val fileName = "${cleanTitle}_${file.nameWithoutExtension.substringAfterLast("_", System.currentTimeMillis().toString())}.$extension"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val collectionUri = if (isAudio) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }

                findExistingMediaStoreUris(collectionUri, cleanTitle, file.length(), isAudio).firstOrNull()?.let { existingUri ->
                    return existingUri.toString()
                }

                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        if (isAudio) "${Environment.DIRECTORY_MUSIC}/ClipDrop" else "${Environment.DIRECTORY_MOVIES}/ClipDrop"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val itemUri = context.contentResolver.insert(collectionUri, contentValues)
                if (itemUri != null) {
                    context.contentResolver.openOutputStream(itemUri)?.use { output ->
                        file.inputStream().use { input ->
                            input.copyTo(output)
                        }
                    }
                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    context.contentResolver.update(itemUri, contentValues, null, null)

                    Log.d("DownloadRepo", "Exported to MediaStore: $itemUri")
                    return itemUri.toString()
                }
            } catch (e: Exception) {
                Log.e("DownloadRepo", "Failed to export via MediaStore: ${e.message}")
            }
        }

        try {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                ),
                "ClipDrop"
            )
            if (!publicDir.exists()) publicDir.mkdirs()
            val destFile = File(publicDir, fileName)
            if (!destFile.exists()) {
                file.copyTo(destFile, overwrite = false)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    arrayOf(mimeType),
                    null
                )
            }
            return destFile.absolutePath
        } catch (e: Exception) {
            Log.e("DownloadRepo", "Failed to copy to public dir: ${e.message}")
            return null
        }
    }

    private fun findExistingMediaStoreUris(
        collectionUri: Uri,
        cleanTitlePrefix: String,
        expectedSize: Long,
        isAudio: Boolean
    ): List<Uri> {
        val foundUris = mutableListOf<Uri>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return foundUris

        try {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            val targetFolder = if (isAudio) "${Environment.DIRECTORY_MUSIC}/ClipDrop" else "${Environment.DIRECTORY_MOVIES}/ClipDrop"
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%$targetFolder%")

            context.contentResolver.query(
                collectionUri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: ""
                    val size = cursor.getLong(sizeCol)

                    val prefixMatch = cleanTitlePrefix.isNotBlank() && name.startsWith(cleanTitlePrefix)
                    val sizeMatch = expectedSize <= 0L || size == expectedSize

                    if (prefixMatch && sizeMatch) {
                        foundUris.add(android.content.ContentUris.withAppendedId(collectionUri, id))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("DownloadRepo", "Query MediaStore error: ${e.message}")
        }
        return foundUris
    }

    private fun deleteFromPublicGallery(item: DownloadItem, isAudio: Boolean, expectedSize: Long) {
        val cleanTitle = cleanFilePrefix(item.title)

        if (!item.publicMediaUri.isNullOrBlank()) {
            try {
                if (item.publicMediaUri.startsWith("content://")) {
                    context.contentResolver.delete(Uri.parse(item.publicMediaUri), null, null)
                } else {
                    val pubFile = File(item.publicMediaUri)
                    if (pubFile.exists()) {
                        pubFile.delete()
                        MediaScannerConnection.scanFile(context, arrayOf(pubFile.absolutePath), null, null)
                    }
                }
            } catch (e: Exception) {
                Log.e("DownloadRepo", "Error deleting publicMediaUri: ${e.message}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collectionUri = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val matchingUris = findExistingMediaStoreUris(collectionUri, cleanTitle, expectedSize, isAudio)
            for (uri in matchingUris) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {}
            }
        } else {
            try {
                val publicDir = File(
                    Environment.getExternalStoragePublicDirectory(
                        if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                    ),
                    "ClipDrop"
                )
                if (publicDir.exists()) {
                    publicDir.listFiles()?.forEach { f ->
                        if (f.name.startsWith(cleanTitle) && (expectedSize <= 0L || f.length() == expectedSize)) {
                            f.delete()
                            MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), null, null)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun migrateExistingDownloadsToMediaStore() = withContext(Dispatchers.IO) {
        try {
            val list = dao.getAllDownloadsList()
            val activeKeys = mutableSetOf<String>()

            for (item in list) {
                val isAudio = isAudioItem(item)
                val file = item.localFilePath?.let { File(it) }

                if (file != null && file.exists() && VideoAudioMuxer.isValidMediaFile(file, requireVideoTrack = !isAudio)) {
                    val cleanTitle = cleanFilePrefix(item.title)
                    val fileSize = if (item.fileSizeBytes > 0) item.fileSizeBytes else file.length()
                    activeKeys.add("${cleanTitle}_${fileSize}")

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val collectionUri = if (isAudio) {
                            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        } else {
                            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        }
                        val existingUris = findExistingMediaStoreUris(collectionUri, cleanTitle, fileSize, isAudio)

                        if (existingUris.isNotEmpty()) {
                            val primaryUri = existingUris.first()
                            for (dupUri in existingUris.drop(1)) {
                                try {
                                    context.contentResolver.delete(dupUri, null, null)
                                } catch (_: Exception) {}
                            }
                            if (item.publicMediaUri != primaryUri.toString()) {
                                dao.updateDownload(item.copy(publicMediaUri = primaryUri.toString()))
                            }
                        } else if (item.publicMediaUri.isNullOrBlank()) {
                            val exportedUri = exportToPublicGallery(file, item.title, isAudio)
                            if (!exportedUri.isNullOrBlank()) {
                                dao.updateDownload(item.copy(publicMediaUri = exportedUri))
                            }
                        }
                    } else if (item.publicMediaUri.isNullOrBlank()) {
                        val exportedPath = exportToPublicGallery(file, item.title, isAudio)
                        if (!exportedPath.isNullOrBlank()) {
                            dao.updateDownload(item.copy(publicMediaUri = exportedPath))
                        }
                    }
                } else {
                    dao.deleteDownload(item)
                }
            }

            cleanupOrphanedAndDuplicateClipDropMedia(activeKeys)
        } catch (e: Exception) {
            Log.e("DownloadRepo", "Migration error: ${e.message}")
        }
    }

    private fun cleanupOrphanedAndDuplicateClipDropMedia(activeKeys: Set<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val collections = listOf(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_MOVIES}/ClipDrop",
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_MUSIC}/ClipDrop"
        )

        for ((collectionUri, folder) in collections) {
            try {
                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE
                )
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf("%$folder%")
                val seenSignature = mutableSetOf<String>()

                context.contentResolver.query(
                    collectionUri,
                    projection,
                    selection,
                    selectionArgs,
                    "${MediaStore.MediaColumns.DATE_ADDED} ASC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: ""
                        val size = cursor.getLong(sizeCol)
                        val prefix = name.substringBeforeLast("_")
                        val signature = "${prefix}_${size}"
                        val uri = android.content.ContentUris.withAppendedId(collectionUri, id)

                        if (!activeKeys.contains(signature) || !seenSignature.add(signature)) {
                            try {
                                context.contentResolver.delete(uri, null, null)
                            } catch (_: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("DownloadRepo", "Cleanup error: ${e.message}")
            }
        }
    }

    fun shareVideo(item: DownloadItem) {
        if (item.localFilePath.isNullOrBlank()) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, item.url)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Video-Link teilen").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            return
        }

        val file = File(item.localFilePath)
        if (!file.exists()) return

        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val mimeType = if (isAudioItem(item)) "audio/*" else "video/*"
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Datei teilen").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            // Fallback
        }
    }
}
