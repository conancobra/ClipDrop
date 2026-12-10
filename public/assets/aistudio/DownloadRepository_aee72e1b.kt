package com.example.data.repository

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.data.debug.DiagnosticLogger
import com.example.data.local.DownloadedTrackDao
import com.example.data.local.DownloadedTrackEntity
import com.example.data.model.ResolvedSunoTrack
import com.example.data.network.AudioDownloadResult
import com.example.data.network.SunoExtractorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class DownloadRepository(
    private val context: Context,
    private val trackDao: DownloadedTrackDao,
    private val extractorService: SunoExtractorService = SunoExtractorService(),
    private val logger: DiagnosticLogger? = null
) {
    val allTracks: Flow<List<DownloadedTrackEntity>> = trackDao.observeAllTracks()

    fun extractSunoUrl(rawInput: String): String? = extractorService.extractSunoUrl(rawInput)

    suspend fun flushDiagnosticLog(): Uri? = logger?.flushToDownloads(context)

    fun getDiagnosticLogText(): String = logger?.getLogText().orEmpty()

    fun getLastDiagnosticLogUri(): Uri? = logger?.lastSavedUri

    suspend fun resolveSunoLink(
        rawUrl: String,
        onStageChange: (String) -> Unit
    ): Pair<ResolvedSunoTrack, DownloadedTrackEntity?> {
        logger?.startNewSession("Link-Analyse: $rawUrl")
        return try {
            val resolved = extractorService.resolveTrack(rawUrl, onStageChange)
            val existing = trackDao.getBySongUuid(resolved.songUuid)
                ?.takeIf { isTrackFileAvailable(it.localUriString) }
            resolved to existing
        } catch (t: Throwable) {
            logger?.log("ResolveError", "${t.javaClass.simpleName}: ${t.message}")
            throw t
        } finally {
            logger?.flushToDownloads(context)
        }
    }

    suspend fun downloadAndSaveMp3(
        track: ResolvedSunoTrack,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadedTrackEntity = withContext(Dispatchers.IO) {
        logger?.log("RepoDownload", "Starte Speichern für ${track.title} (${track.mp3Url}, hasDecrypted=${track.decryptedFilePath != null})")
        val tempFile = File(context.cacheDir, "tp_dl_${track.songUuid}_${System.currentTimeMillis()}.bin")
        val decryptedFile = track.decryptedFilePath?.let { File(it) }
            ?.takeIf { it.exists() && it.length() >= 24_000L }

        try {
            var sourceFileToPublish: File = tempFile
            var downloadResult: AudioDownloadResult? = null
            var inspectResult: AudioInspectResult? = null

            if (decryptedFile != null) {
                val decBytes = decryptedFile.length()
                val header = ByteArray(64)
                val readLen = decryptedFile.inputStream().use { it.read(header) }.coerceAtLeast(0)
                val magicHex = header.copyOf(minOf(readLen, 16)).joinToString(" ") { "%02x".format(it) }
                val magicAscii = header.copyOf(minOf(readLen, 16))
                    .map { b -> val c = b.toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }
                    .joinToString("")
                logger?.log("DownloadMagic", "DecryptedBlob[0..15]: $magicHex ($magicAscii)")

                val (ext, mime) = extractorService.detectAudioContainer(
                    headerBytes = header.copyOf(readLen),
                    contentType = track.decryptedMimeType,
                    sourceUrl = track.mp3Url
                )
                val decInspect = inspectAudioFile(decryptedFile)
                logger?.log(
                    "RepoInspect",
                    "DecryptedBlob-Prüfung: ext=$ext, mime=$mime, valid=${decInspect.isPlayable}, tracks=${decInspect.trackSummary}, dur=${decInspect.durationSeconds}s, err=${decInspect.errorDetail}"
                )
                if (decInspect.isPlayable) {
                    onProgress(decBytes, decBytes)
                    sourceFileToPublish = decryptedFile
                    inspectResult = decInspect
                    downloadResult = AudioDownloadResult(
                        bytesWritten = decBytes,
                        extension = ext,
                        mimeType = mime,
                        sourceUrl = track.mp3Url
                    )
                } else {
                    logger?.log("RepoDownload", "DecryptedBlob nicht direkt abspielbar -> versuche HTTP-Fallback")
                }
            }

            if (downloadResult == null || inspectResult == null) {
                val httpResult = extractorService.downloadAudioToFile(
                    mp3Url = track.mp3Url,
                    refererUrl = track.canonicalUrl,
                    targetFile = tempFile,
                    onProgress = onProgress
                )
                val httpInspect = inspectAudioFile(tempFile)
                logger?.log(
                    "RepoInspect",
                    "Audio-Prüfung: ext=${httpResult.extension}, mime=${httpResult.mimeType}, valid=${httpInspect.isPlayable}, tracks=${httpInspect.trackSummary}, dur=${httpInspect.durationSeconds}s"
                )
                if (!httpInspect.isPlayable) {
                    throw IOException("Die heruntergeladene Audiodatei ist beschädigt oder nicht abspielbar (${httpInspect.errorDetail ?: "kein Audio-Track"}).")
                }
                sourceFileToPublish = tempFile
                downloadResult = httpResult
                inspectResult = httpInspect
            }

            val fileName = buildSanitizedFileName(
                title = track.title,
                songUuid = track.songUuid,
                extension = downloadResult.extension
            )

            val localUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishViaMediaStore(
                    sourceFile = sourceFileToPublish,
                    fileName = fileName,
                    mimeType = downloadResult.mimeType
                )
            } else {
                publishViaLegacyDownloads(
                    sourceFile = sourceFileToPublish,
                    fileName = fileName,
                    mimeType = downloadResult.mimeType
                )
            }

            logger?.log("RepoDownload", "Erfolgreich gespeichert: uri=$localUri, fileName=$fileName, mime=${downloadResult.mimeType}, bytes=${downloadResult.bytesWritten}")
            val detectedDuration = track.durationSeconds ?: inspectResult.durationSeconds ?: extractDurationSeconds(localUri)

            val entity = DownloadedTrackEntity(
                songUuid = track.songUuid,
                sourceUrl = track.canonicalUrl,
                title = track.title,
                artist = track.artist,
                tags = track.tags,
                coverImageUrl = track.coverImageUrl,
                localUriString = localUri.toString(),
                fileName = fileName,
                fileSizeBytes = downloadResult.bytesWritten,
                durationSeconds = detectedDuration
            )
            val insertedId = trackDao.insertTrack(entity)
            entity.copy(id = insertedId)
        } catch (t: Throwable) {
            logger?.log("RepoDownloadError", "${t.javaClass.simpleName}: ${t.message}")
            throw t
        } finally {
            runCatching { tempFile.delete() }
            runCatching { decryptedFile?.delete() }
            logger?.flushToDownloads(context)
        }
    }

    suspend fun deleteTrack(track: DownloadedTrackEntity, deleteLocalFile: Boolean = false) =
        withContext(Dispatchers.IO) {
            if (deleteLocalFile) {
                runCatching {
                    val uri = Uri.parse(track.localUriString)
                    when (uri.scheme) {
                        "content" -> context.contentResolver.delete(uri, null, null)
                        "file" -> uri.path?.let { File(it).delete() }
                    }
                }
            }
            trackDao.deleteTrackById(track.id)
        }

    fun isTrackFileAvailable(uriString: String): Boolean {
        return runCatching {
            val uri = Uri.parse(uriString)
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true }
                ?: context.contentResolver.openInputStream(uri)?.use { true }
                ?: false
        }.getOrDefault(false)
    }

    private data class AudioInspectResult(
        val isPlayable: Boolean,
        val durationSeconds: Int?,
        val trackSummary: String,
        val errorDetail: String? = null
    )

    private fun inspectAudioFile(file: File): AudioInspectResult {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) {
                return AudioInspectResult(
                    isPlayable = false,
                    durationSeconds = null,
                    trackSummary = "0 Tracks",
                    errorDetail = "0 Tracks in Container"
                )
            }
            val summaries = mutableListOf<String>()
            var durationSec: Int? = null
            var hasAudioTrack = false
            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) hasAudioTrack = true
                val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else -1
                val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else -1
                val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L
                if (durUs > 0 && durationSec == null) {
                    durationSec = (durUs / 1_000_000L).toInt().takeIf { it > 0 }
                }
                summaries += "$mime(${sampleRate}Hz,${channels}ch)"
            }
            AudioInspectResult(
                isPlayable = hasAudioTrack,
                durationSeconds = durationSec,
                trackSummary = summaries.joinToString(", "),
                errorDetail = if (hasAudioTrack) null else "Kein Audio-Track ($summaries)"
            )
        } catch (t: Throwable) {
            AudioInspectResult(
                isPlayable = false,
                durationSeconds = null,
                trackSummary = "error",
                errorDetail = "${t.javaClass.simpleName}: ${t.message}"
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun publishViaMediaStore(
        sourceFile: File,
        fileName: String,
        mimeType: String
    ): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TonePull")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Datei konnte im Download-Ordner nicht angelegt werden.")

        return try {
            resolver.openOutputStream(itemUri)?.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output)
                }
                output.flush()
            } ?: throw IOException("Ausgabestream für Download konnte nicht geöffnet werden.")

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)
            itemUri
        } catch (t: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun publishViaLegacyDownloads(
        sourceFile: File,
        fileName: String,
        mimeType: String
    ): Uri {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(downloadsDir, "TonePull").apply {
            if (!exists() && !mkdirs()) {
                throw IOException("Ordner Downloads/TonePull konnte nicht erstellt werden.")
            }
        }
        val finalFile = ensureUniqueFile(targetDir, fileName)
        FileOutputStream(finalFile).use { output ->
            sourceFile.inputStream().use { input ->
                input.copyTo(output)
            }
            output.flush()
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(finalFile.absolutePath),
            arrayOf(mimeType),
            null
        )
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", finalFile)
        }.getOrElse {
            Uri.fromFile(finalFile)
        }
    }

    private fun extractDurationSeconds(uri: Uri): Int? {
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                ms?.let { (it / 1000L).toInt() }?.takeIf { it > 0 }
            } finally {
                retriever.release()
            }
        }.getOrNull()
    }

    private fun buildSanitizedFileName(title: String, songUuid: String, extension: String): String {
        val cleanTitle = title
            .replace(Regex("""[\\/:*?"<>|]"""), "")
            .replace(Regex("""\s+"""), "_")
            .trim('_')
            .take(48)
            .ifBlank { "Suno_Track" }
        val suffix = songUuid.take(6)
        val safeExt = extension.lowercase().trimStart('.').ifBlank { "mp3" }
        return "${cleanTitle}_${suffix}.$safeExt"
    }

    private fun ensureUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIdx = fileName.lastIndexOf('.')
        val base = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$index$ext")
            index++
        }
        return candidate
    }
}
