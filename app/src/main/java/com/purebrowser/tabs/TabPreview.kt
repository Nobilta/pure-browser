package com.purebrowser.tabs

import kotlin.math.roundToInt

private const val FOUR_COLUMN_WIDTH_DP = 840
private const val LARGE_TEXT_SCALE = 1.5f

internal fun tabSheetMaxWidthDp(windowWidthDp: Int, fontScale: Float): Int =
    if (windowWidthDp >= FOUR_COLUMN_WIDTH_DP && fontScale <= LARGE_TEXT_SCALE) FOUR_COLUMN_WIDTH_DP else 640

/** Shared with the tab grid so captures have enough pixels for the actual card. */
internal fun tabGridColumns(windowWidthDp: Int, contentWidthDp: Float, fontScale: Float): Int = when {
    fontScale > LARGE_TEXT_SCALE -> if (contentWidthDp < 600f) 1 else 2
    windowWidthDp < 600 -> 2
    windowWidthDp < FOUR_COLUMN_WIDTH_DP -> 3
    else -> 4
}

internal data class TabPreviewCapture(val sourceWidth: Int, val sourceHeight: Int, val width: Int, val height: Int)

/** Crop before downsampling; never squeeze a tall viewport into a capped-height bitmap. */
internal fun tabPreviewCapture(viewWidth: Int, viewHeight: Int, density: Float,
    fontScale: Float, windowWidthDp: Int): TabPreviewCapture {
    val contentWidthDp = minOf(viewWidth / density, tabSheetMaxWidthDp(windowWidthDp, fontScale).toFloat()) - 32f
    val columns = tabGridColumns(windowWidthDp, contentWidthDp, fontScale)
    val cardWidth = ((contentWidthDp - (columns - 1) * 10f) / columns - 8f).coerceAtLeast(1f)
    val aspect = cardWidth / 118f
    val sourceWidth = minOf(viewWidth, (viewHeight * aspect).roundToInt()).coerceAtLeast(1)
    val sourceHeight = minOf(viewHeight, (sourceWidth / aspect).roundToInt()).coerceAtLeast(1)
    val scale = minOf(1f, cardWidth * density / sourceWidth)
    return TabPreviewCapture(sourceWidth, sourceHeight,
        (sourceWidth * scale).roundToInt().coerceAtLeast(1),
        (sourceHeight * scale).roundToInt().coerceAtLeast(1))
}
