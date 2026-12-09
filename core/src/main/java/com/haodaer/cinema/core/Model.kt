package com.haodaer.cinema.core

enum class Kind { MOVIE, EPISODE }

data class VideoItem(
    val uri: String,
    val title: String,
    val kind: Kind,
    val showName: String?,
    val season: Int?,
    val episode: Int?,
    val modified: Long,
    val sourceId: String = "",
    // v0.14.4: file size in bytes, collected by the scanner walks
    // (0 = the transport did not report one). Backs the 文件大小
    // sort; durations live in DurationCache (CoverArt) instead —
    // they need a retriever probe, not a directory listing.
    val sizeBytes: Long = 0
)
