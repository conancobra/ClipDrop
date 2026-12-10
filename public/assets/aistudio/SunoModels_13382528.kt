package com.example.data.model

import com.example.data.local.DownloadedTrackEntity

data class ResolvedSunoTrack(
    val songUuid: String,
    val sourceUrl: String,
    val canonicalUrl: String,
    val title: String,
    val artist: String,
    val tags: String,
    val coverImageUrl: String?,
    val mp3Url: String,
    val durationSeconds: Int?,
    val decryptedFilePath: String? = null,
    val decryptedMimeType: String? = null
)

sealed interface ResolveUiState {
    data object Idle : ResolveUiState
    data class Resolving(val stageMessage: String) : ResolveUiState
    data class Ready(
        val track: ResolvedSunoTrack,
        val existingDownload: DownloadedTrackEntity? = null
    ) : ResolveUiState
    data class Downloading(
        val track: ResolvedSunoTrack,
        val progress: Float,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : ResolveUiState
    data class Completed(
        val track: ResolvedSunoTrack,
        val savedTrack: DownloadedTrackEntity
    ) : ResolveUiState
    data class Error(
        val message: String,
        val retryUrl: String? = null
    ) : ResolveUiState
}

data class PlayerUiState(
    val currentTrack: DownloadedTrackEntity? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isExpandedSheetOpen: Boolean = false
)

enum class StudioTab {
    Downloader,
    History
}
