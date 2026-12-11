package com.example.data.model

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
