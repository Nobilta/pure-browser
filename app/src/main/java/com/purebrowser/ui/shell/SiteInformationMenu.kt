package com.purebrowser.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.purebrowser.R
import com.purebrowser.core.UrlUtils
import com.purebrowser.text.LocalHtmlDocument
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.theme.BrowserColors

/** Shared site overview; certificate details remain a separate, deliberate action. */
@Composable
internal fun SiteInformationAnchor(
    url: String?,
    hasCertificate: () -> Boolean,
    onDetails: () -> Unit,
    onSiteSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    preferAbove: Boolean = false,
    content: @Composable (open: () -> Unit) -> Unit,
) {
    val visibility = remember(url) { MutableTransitionState(false) }
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val insets = browserSheetInsets()
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val left = maxOf(with(density) { 20.dp.roundToPx() }, insets.getLeft(density, layoutDirection))
    val right = maxOf(with(density) { 20.dp.roundToPx() }, insets.getRight(density, layoutDirection))
    val top = maxOf(with(density) { 8.dp.roundToPx() }, insets.getTop(density))
    val bottom = maxOf(with(density) { 8.dp.roundToPx() }, insets.getBottom(density))
    val gap = with(density) { 8.dp.roundToPx() }
    val position = remember(preferAbove, left, right, top, bottom, gap) {
        SiteInformationPosition(preferAbove, left, right, top, bottom, gap)
    }
    val openRequested = visibility.currentState || visibility.targetState
    val showLocal = LocalHtmlDocument.isLocalUrl(url)
    val showCertificate = UrlUtils.isHttps(url.orEmpty()) && hasCertificate()
    val hasContent = showLocal || showCertificate || onSiteSettings != null
    LaunchedEffect(openRequested, hasContent) { if (!hasContent) visibility.targetState = false }
    Box(modifier) {
        content {
            val canOpen = showLocal || (UrlUtils.isHttps(url.orEmpty()) && hasCertificate()) || onSiteSettings != null
            if (canOpen) visibility.targetState = true
        }
        if (openRequested && hasContent) Popup(
            popupPositionProvider = position,
            onDismissRequest = { visibility.targetState = false },
            properties = PopupProperties(focusable = true),
        ) {
            AnimatedVisibility(visibility,
                enter = fadeIn(BrowserMotion.localArrive()),
                exit = fadeOut(BrowserMotion.localDepart())) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shadowElevation = 3.dp,
                    border = BorderStroke(1.dp, BrowserColors.cardBorder),
                ) {
                    val maxWidth = with(density) { (window.width - left - right).coerceAtLeast(1).toDp() }.coerceAtMost(320.dp)
                    Column(Modifier
                        .widthIn(min = 220.dp.coerceAtMost(maxWidth), max = maxWidth)
                        .width(IntrinsicSize.Max)
                        .heightIn(max = with(density) { (window.height - top - bottom).coerceAtLeast(1).toDp() })
                        .verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                        if (showLocal) Text(
                            stringResource(R.string.local_html_file),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                        if (showCertificate) BrowserDropdownMenuItem(
                            text = { Text(stringResource(R.string.view_ssl_certificate), style = MaterialTheme.typography.bodyMedium) },
                            onClick = { visibility.targetState = false; onDetails() },
                        )
                        if (onSiteSettings != null) {
                            if (showLocal || showCertificate) HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = 0.5.dp)
                            BrowserDropdownMenuItem(
                                text = { Text(stringResource(R.string.site_settings), style = MaterialTheme.typography.bodyMedium) },
                                onClick = { visibility.targetState = false; onSiteSettings() },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Prefer the entry's opening direction, then the other side, keeping the popup in the safe window. */
internal class SiteInformationPosition(
    private val above: Boolean,
    private val left: Int, private val right: Int,
    private val top: Int, private val bottom: Int, private val gap: Int,
) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val below = anchorBounds.bottom + gap
        val over = anchorBounds.top - gap - popupContentSize.height
        val maxY = (windowSize.height - bottom - popupContentSize.height).coerceAtLeast(top)
        val y = (if (above) listOf(over, below) else listOf(below, over)).firstOrNull { it in top..maxY }
            ?: (if (above) over else below).coerceIn(top, maxY)
        return IntOffset(x.coerceIn(left, (windowSize.width - right - popupContentSize.width).coerceAtLeast(left)), y)
    }
}
