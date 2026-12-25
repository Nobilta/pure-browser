package com.purebrowser.data

/**
 * A bookmark entry.
 */
data class Bookmark(
    val id: Long = 0,
    val title: String,
    val url: String,
    val faviconUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val folderId: Long = 0,
    val position: Long = 0,
)
