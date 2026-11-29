package com.wa2c.android.cifsdocumentsprovider.common.values

/**
 * Thumbnail prefetch progress (fork addition)
 */
data class ThumbnailPrefetchProgress(
    /** Folder name */
    val folderName: String,
    /** Processed thumbnails */
    val done: Int,
    /** Thumbnails to process */
    val total: Int,
    /** True when all thumbnails are processed */
    val finished: Boolean = false,
)
