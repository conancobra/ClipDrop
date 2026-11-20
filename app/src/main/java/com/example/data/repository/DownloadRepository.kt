package com.example.data.repository

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import com.example.data.engine.CobaltDownloaderEngine
import com.example.data.engine.ExtractionResult
import com.example.data.engine.VideoAudioMuxer
import com.example.data.engine.VideoMetadataExtractor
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
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    val allDownloads: Flow<List<DownloadItem>> = dao.getAllDownloads()

    private val _activeDownload = MutableStateFlow(ActiveDownloadState())
    val activeDownload = _activeDownload.asStateFlow()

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
            // Remove any failed/broken/incomplete database entries from previous sessions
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
                title = "Analysiere Video-Link...",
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

                val isAudioRequested = quality.equals("MP3", ignoreCase = true)
                var finalTitle = "Video von ${platform.displayName}"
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

                    when (val ytResult = youTubeExtractor.extractYouTube(cleanUrl, quality)) {
                        is YouTubeExtractionResult.AdaptivePair -> {
                            finalTitle = ytResult.title
                            finalAuthor = ytResult.author
                            finalThumb = ytResult.thumbnailUrl
                            finalDurationSec = ytResult.durationSec
                            finalExtension = "mp4"
                            isAudioOutput = false

                            val cleanPrefix = cleanFilePrefix(finalTitle)
                            val ts = System.currentTimeMillis()
                            val tempVideo = File(moviesDir, ".tmp_v_${cleanPrefix}_$ts.mp4").also { tempFiles.add(it) }
                            val tempAudio = File(moviesDir, ".tmp_a_${cleanPrefix}_$ts.m4a").also { tempFiles.add(it) }
                            val outFile = File(moviesDir, "${cleanPrefix}_$ts.mp4").also { targetFile = it }

                            _activeDownload.value = _activeDownload.value.copy(
                                title = finalTitle,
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

                            val muxSuccess = try {
                                VideoAudioMuxer.muxVideoAndAudio(
                                    videoPath = tempVideo.absolutePath,
                                    audioPath = tempAudio.absolutePath,
                                    outputPath = outFile.absolutePath
                                )
                                VideoAudioMuxer.isValidMediaFile(outFile, requireVideoTrack = true)
                            } catch (muxErr: Exception) {
                                Log.w("DownloadRepo", "Adaptive mux failed: ${muxErr.message}")
                                false
                            }

                            if (!muxSuccess) {
                                outFile.delete()
                                val fallbackUrl = ytResult.fallbackMuxedUrl
                                    ?: throw IOException("Video- und Audiospur konnten nicht kombiniert werden.")

                                _activeDownload.value = _activeDownload.value.copy(
                                    progress = 0.15f,
                                    statusText = "Lade Standard-Stream..."
                                )
                                downloadStreamToFile(
                                    streamUrl = fallbackUrl,
                                    destFile = outFile,
                                    progressStart = 0.15f,
                                    progressEnd = 0.98f,
                                    stagePrefix = "Video"
                                )
                            }
                        }

                        is YouTubeExtractionResult.SingleStream -> {
                            finalTitle = ytResult.title
                            finalAuthor = ytResult.author
                            finalThumb = ytResult.thumbnailUrl
                            finalDurationSec = ytResult.durationSec
                            finalExtension = ytResult.fileExtension
                            isAudioOutput = ytResult.isAudio

                            val cleanPrefix = cleanFilePrefix(finalTitle)
                            val outFile = File(moviesDir, "${cleanPrefix}_${System.currentTimeMillis()}.$finalExtension")
                                .also { targetFile = it }

                            _activeDownload.value = _activeDownload.value.copy(
                                title = finalTitle,
                                status = DownloadStatus.DOWNLOADING,
                                progress = 0.08f,
                                statusText = if (isAudioOutput) "Lade Audio herunter..." else "Lade YouTube-Video..."
                            )

                            downloadStreamToFile(
                                streamUrl = ytResult.url,
                                destFile = outFile,
                                progressStart = 0.08f,
                                progressEnd = 0.98f,
                                stagePrefix = if (isAudioOutput) "Audio" else "Video"
                            )
                        }

                        is YouTubeExtractionResult.Failure -> {
                            if (ytResult.isPermanent) {
                                throw IOException(ytResult.errorMessage)
                            }

                            // Fallback to Cobalt only if transient extractor failure
                            Log.w("DownloadRepo", "YouTubeExtractor failed (${ytResult.errorMessage}), trying Cobalt fallback")
                            val info = try { extractor.extractInfo(cleanUrl) } catch (_: Exception) { null }
                            if (info != null) {
                                finalTitle = info.title
                                finalAuthor = info.author
                                finalThumb = info.thumbnailUrl
                            }

                            val extraction = cobaltEngine.extractMedia(cleanUrl, quality)
                            when (extraction) {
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
                                        stagePrefix = "Video"
                                    )
                                }
                                is ExtractionResult.Failure -> {
                                    throw IOException(ytResult.errorMessage)
                                }
                            }
                        }
                    }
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

                // Step 3: Strictly verify that the downloaded file is a real, non-empty, playable media file!
                val completedFile = targetFile ?: throw IOException("Keine Ausgabedatei erstellt.")
                if (!VideoAudioMuxer.isValidMediaFile(completedFile, requireVideoTrack = !isAudioOutput)) {
                    completedFile.delete()
                    throw IOException("Die heruntergeladene Datei ist leer oder ungültig.")
                }

                val finalSizeBytes = completedFile.length()

                // Step 4: Export to public MediaStore (Filme/ClipDrop or Musik/ClipDrop)
                val publicMediaUri = exportToPublicGallery(completedFile, finalTitle, isAudioOutput)

                // Step 5: ONLY NOW insert into Room Mediathek database — failed downloads are NEVER saved!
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
                    quality = quality,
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
                for (tmp in tempFiles) {
                    try {
                        if (tmp.exists()) tmp.delete()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun downloadStreamToFile(
        streamUrl: String,
        destFile: File,
        progressStart: Float,
        progressEnd: Float,
        stagePrefix: String
    ) {
        val downloadRequest = Request.Builder()
            .url(streamUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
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
                            val rawRatio = if (totalBytes > 0) {
                                (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
                            } else {
                                // Smooth asymptotic progress for chunked responses without Content-Length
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
                    }
                }
            }
        }

        if (!destFile.exists() || destFile.length() <= 0L) {
            throw IOException("Heruntergeladene Datei ist leer.")
        }
    }

    fun resetActiveDownload() {
        _activeDownload.value = ActiveDownloadState(
            isRunning = false,
            status = DownloadStatus.PENDING,
            statusText = ""
        )
    }

    fun cancelActiveDownload() {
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

    private fun isAudioItem(item: DownloadItem): Boolean {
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
        val extension = file.extension.ifBlank { if (isAudio) "m4a" else "mp4" }
        val mimeType = mimeTypeForFile(file)
        val cleanTitle = cleanFilePrefix(title)
        val fileName = "${cleanTitle}_${file.nameWithoutExtension.substringAfterLast("_", System.currentTimeMillis().toString())}.$extension"

        // Android 10+ (API 29+) MediaStore API
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val collectionUri = if (isAudio) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }

                // Check if an identical file (prefix + size) is already registered in MediaStore to prevent duplicates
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

        // Fallback for Android 9 or direct filesystem:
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
                    // Remove corrupted or missing-file entry from Mediathek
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
