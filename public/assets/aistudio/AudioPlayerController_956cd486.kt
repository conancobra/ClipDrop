package com.example.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import com.example.data.debug.DiagnosticLogger
import com.example.data.local.DownloadedTrackEntity
import com.example.data.model.PlayerUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class AudioPlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val logger: DiagnosticLogger? = null,
    private val onPlaybackError: (String) -> Unit
) {
    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            val player = mediaPlayer
            if (player != null && runCatching { player.isPlaying }.getOrDefault(false)) {
                runCatching { player.pause() }
                stopProgressPolling()
                _state.update { it.copy(isPlaying = false) }
            }
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var progressJob: Job? = null
    private var fallbackJob: Job? = null
    private var activePlaybackCacheFile: File? = null
    private var currentQueue: List<DownloadedTrackEntity> = emptyList()

    fun updateQueue(tracks: List<DownloadedTrackEntity>) {
        currentQueue = tracks
    }

    fun playTrack(track: DownloadedTrackEntity, queue: List<DownloadedTrackEntity> = currentQueue) {
        if (queue.isNotEmpty()) {
            currentQueue = queue
        }
        val activeTrack = _state.value.currentTrack
        if (activeTrack?.id == track.id && mediaPlayer != null) {
            if (!_state.value.isBuffering) {
                togglePlayPause()
            }
            return
        }

        fallbackJob?.cancel()
        fallbackJob = null
        releaseMediaPlayer(abandonFocus = false)
        logger?.log("Player", "Lade Track '${track.fileName}' (${track.localUriString})")
        _state.update {
            it.copy(
                currentTrack = track,
                isPlaying = false,
                isBuffering = true,
                positionMs = 0L,
                durationMs = (track.durationSeconds ?: 0) * 1000L
            )
        }

        startMediaPlayer(track = track, cachedFile = null)
    }

    private fun startMediaPlayer(track: DownloadedTrackEntity, cachedFile: File?) {
        val isFallback = cachedFile != null
        try {
            requestPlaybackAudioFocus()
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setVolume(1.0f, 1.0f)

                if (cachedFile != null) {
                    FileInputStream(cachedFile).use { fis ->
                        setDataSource(fis.fd)
                    }
                } else {
                    val uri = Uri.parse(track.localUriString)
                    val afd = runCatching {
                        context.contentResolver.openAssetFileDescriptor(uri, "r")
                    }.getOrNull()
                    if (afd != null) {
                        afd.use { descriptor ->
                            if (descriptor.declaredLength < 0) {
                                setDataSource(descriptor.fileDescriptor)
                            } else {
                                setDataSource(
                                    descriptor.fileDescriptor,
                                    descriptor.startOffset,
                                    descriptor.declaredLength
                                )
                            }
                        }
                    } else {
                        setDataSource(context, uri)
                    }
                }

                setOnPreparedListener { mp ->
                    val actualDuration = mp.duration.takeIf { it > 0 }?.toLong()
                        ?: ((track.durationSeconds ?: 0) * 1000L)
                    logger?.log(
                        "Player",
                        "Bereit (fallback=$isFallback): dur=${actualDuration}ms für ${track.fileName}"
                    )
                    mp.setVolume(1.0f, 1.0f)
                    mp.start()
                    _state.update {
                        it.copy(
                            isPlaying = true,
                            isBuffering = false,
                            durationMs = actualDuration,
                            positionMs = 0L
                        )
                    }
                    startProgressPolling()
                }
                setOnCompletionListener {
                    stopProgressPolling()
                    val hasNext = findAdjacentTrack(offset = 1) != null
                    if (hasNext) {
                        skipNext()
                    } else {
                        _state.update {
                            it.copy(isPlaying = false, positionMs = 0L)
                        }
                    }
                }
                setOnErrorListener { _, what, extra ->
                    logger?.log(
                        "PlayerError",
                        "MediaPlayer Fehler what=$what, extra=$extra (fallback=$isFallback) für ${track.fileName}"
                    )
                    stopProgressPolling()
                    releaseMediaPlayer(abandonFocus = isFallback)
                    if (!isFallback) {
                        retryWithLocalCacheFile(track)
                    } else {
                        _state.update {
                            it.copy(isPlaying = false, isBuffering = false)
                        }
                        onPlaybackError("Diese Audiodatei konnte nicht abgespielt werden (Code $what/$extra).")
                    }
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
        } catch (t: Throwable) {
            logger?.log(
                "PlayerError",
                "Exception bei setDataSource (fallback=$isFallback): ${t.javaClass.simpleName}: ${t.message}"
            )
            releaseMediaPlayer(abandonFocus = isFallback)
            if (!isFallback) {
                retryWithLocalCacheFile(track)
            } else {
                _state.update {
                    it.copy(currentTrack = null, isPlaying = false, isBuffering = false)
                }
                onPlaybackError("Datei nicht mehr zugänglich. Prüfe deinen Download-Ordner.")
            }
        }
    }

    private fun retryWithLocalCacheFile(track: DownloadedTrackEntity) {
        logger?.log("Player", "Starte lokalen Cache-Fallback für '${track.fileName}'")
        fallbackJob?.cancel()
        fallbackJob = scope.launch {
            val copiedFile = withContext(Dispatchers.IO) {
                runCatching {
                    val uri = Uri.parse(track.localUriString)
                    val ext = track.fileName.substringAfterLast('.', "mp3")
                        .lowercase()
                        .ifBlank { "mp3" }
                    val tempFile = File(context.cacheDir, "play_cache_${track.id}_${System.currentTimeMillis()}.$ext")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tempFile, false).use { output ->
                            input.copyTo(output)
                            output.flush()
                        }
                    } ?: return@runCatching null
                    tempFile.takeIf { it.exists() && it.length() > 0L }
                }.getOrNull()
            }

            if (!isActive || _state.value.currentTrack?.id != track.id) {
                runCatching { copiedFile?.delete() }
                return@launch
            }

            if (copiedFile != null) {
                runCatching { activePlaybackCacheFile?.delete() }
                activePlaybackCacheFile = copiedFile
                startMediaPlayer(track = track, cachedFile = copiedFile)
            } else {
                abandonPlaybackAudioFocus()
                _state.update {
                    it.copy(currentTrack = null, isPlaying = false, isBuffering = false)
                }
                onPlaybackError("Datei nicht mehr zugänglich. Prüfe deinen Download-Ordner.")
            }
        }
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        if (_state.value.isBuffering) return
        if (player.isPlaying) {
            player.pause()
            stopProgressPolling()
            _state.update { it.copy(isPlaying = false) }
        } else {
            requestPlaybackAudioFocus()
            player.setVolume(1.0f, 1.0f)
            player.start()
            _state.update { it.copy(isPlaying = true) }
            startProgressPolling()
        }
    }

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        val clamped = positionMs.coerceIn(0L, _state.value.durationMs.coerceAtLeast(1L))
        runCatching {
            player.seekTo(clamped.toInt())
            _state.update { it.copy(positionMs = clamped) }
        }
    }

    fun skipNext() {
        val next = findAdjacentTrack(offset = 1) ?: return
        playTrack(next, currentQueue)
    }

    fun skipPrevious() {
        if (_state.value.positionMs > 3000L) {
            seekTo(0L)
            return
        }
        val prev = findAdjacentTrack(offset = -1) ?: return
        playTrack(prev, currentQueue)
    }

    fun setExpanded(expanded: Boolean) {
        _state.update { it.copy(isExpandedSheetOpen = expanded) }
    }

    fun dismiss() {
        fallbackJob?.cancel()
        fallbackJob = null
        stopProgressPolling()
        releaseMediaPlayer(abandonFocus = true)
        _state.value = PlayerUiState()
    }

    fun release() {
        fallbackJob?.cancel()
        fallbackJob = null
        stopProgressPolling()
        releaseMediaPlayer(abandonFocus = true)
    }

    private fun requestPlaybackAudioFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusReq = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .build()
                    .also { audioFocusRequest = it }
                manager.requestAudioFocus(focusReq)
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        }
    }

    private fun abandonPlaybackAudioFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(audioFocusChangeListener)
            }
        }
    }

    private fun findAdjacentTrack(offset: Int): DownloadedTrackEntity? {
        val current = _state.value.currentTrack ?: return null
        if (currentQueue.isEmpty()) return null
        val index = currentQueue.indexOfFirst { it.id == current.id }
        if (index == -1) return null
        val targetIndex = index + offset
        return currentQueue.getOrNull(targetIndex)
    }

    private fun startProgressPolling() {
        stopProgressPolling()
        progressJob = scope.launch {
            while (isActive) {
                val player = mediaPlayer
                if (player != null && runCatching { player.isPlaying }.getOrDefault(false)) {
                    val pos = runCatching { player.currentPosition.toLong() }.getOrDefault(0L)
                    val dur = runCatching { player.duration.toLong() }.getOrDefault(_state.value.durationMs)
                    _state.update {
                        it.copy(
                            positionMs = pos,
                            durationMs = if (dur > 0) dur else it.durationMs
                        )
                    }
                }
                delay(250L)
            }
        }
    }

    private fun stopProgressPolling() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun releaseMediaPlayer(abandonFocus: Boolean = true) {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { activePlaybackCacheFile?.delete() }
        activePlaybackCacheFile = null
        if (abandonFocus) {
            abandonPlaybackAudioFocus()
        }
    }
}
