package com.purebrowser.ui.menu

import com.purebrowser.ui.components.browserCombinedClickable
import com.purebrowser.ui.components.browserFocusRing
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.purebrowser.ui.shell.SiteInformationAnchor
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.security.SecurityLevel
import com.purebrowser.userscript.UserScriptStatus
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.components.BrowserTileCard
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.theme.BrowserColors

/**
 * Browser menu: four purpose-built zones instead of a flat grid.
 *
 * 1. the page's ID card, 2. the four libraries, 3. a 2x4 matrix in which switches and panel
 * launchers are visibly different, 4. the exit / more / settings bar at the thumb edge. The exit
 * is deliberately not the bottom-right-most target: double-tapping the menu button must land on
 * Settings, not on quitting the browser.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun MenuSheet(
    isIncognito: Boolean,
    isFilterEnabled: Boolean,
    globalFilterEnabled: Boolean,
    blockedCount: Int,
    mediaCount: Int,
    hasCastSession: Boolean,
    isDesktopMode: Boolean,
    isBrowserFullscreen: Boolean,
    isCurrentPageBookmarked: Boolean,
    canUsePageActions: Boolean,
    onShowSiteInfo: () -> Unit,
    onToggleIncognito: () -> Unit,
    onToggleFilter: (Boolean) -> Unit,
    onBlockElement: () -> Unit = {},
    onToggleDesktopMode: () -> Unit,
    onToggleBrowserFullscreen: (Boolean) -> Unit,
    onOpenFind: () -> Unit,
    onOpenTranslation: () -> Unit = {},
    onOpenMedia: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleBookmark: () -> Unit,
    onOpenMoreTools: () -> Unit = {},
    onSharePage: () -> Unit = {},
    onShowPageQr: () -> Unit = {},
    isLocalPage: Boolean = false,
    siteTitle: String = "",
    siteUrl: String? = null,
    onOpenSiteSettings: (() -> Unit)? = null,
    hasCertificate: () -> Boolean = { false },
    siteHost: String = "",
    siteIcon: Bitmap? = null,
    securityLevel: SecurityLevel = SecurityLevel.SECURE,
    isTranslateActive: Boolean = false,
    onToggleReader: () -> Unit = {},
    onExit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scrollState = rememberScrollState()

    BrowserBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }.testTag("browser_menu")) {
            SiteSummaryCard(
                title = if (canUsePageActions) {
                    siteTitle.ifBlank { stringResource(R.string.menu_title) }
                } else {
                    stringResource(R.string.ui_pure_browser)
                },
                host = if (canUsePageActions) siteHost else "",
                icon = siteIcon,
                securityLevel = securityLevel,
                isLocalPage = isLocalPage,
                isCurrentPageBookmarked = isCurrentPageBookmarked,
                canUsePageActions = canUsePageActions,
                onShowSiteInfo = onShowSiteInfo,
                url = siteUrl,
                onOpenSiteSettings = onOpenSiteSettings,
                hasCertificate = hasCertificate,
                onToggleBookmark = onToggleBookmark,
                onSharePage = onSharePage,
                onShowPageQr = onShowPageQr,
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                LibraryCapsules(
                    onOpenBookmarks = onOpenBookmarks,
                    onOpenHistory = onOpenHistory,
                    onOpenDownloads = onOpenDownloads,
                    onOpenFind = onOpenFind,
                )
                Spacer(Modifier.height(14.dp))
                ModeGrid(
                    isIncognito = isIncognito,
                    isLocalPage = isLocalPage,
                    isDesktopMode = isDesktopMode,
                    isTranslateActive = isTranslateActive,
                    isBrowserFullscreen = isBrowserFullscreen,
                    isFilterEnabled = isFilterEnabled,
                    globalFilterEnabled = globalFilterEnabled,
                    blockedCount = blockedCount,
                    mediaCount = mediaCount,
                    hasCastSession = hasCastSession,
                    canUsePageActions = canUsePageActions,
                    onToggleIncognito = onToggleIncognito,
                    onToggleDesktopMode = onToggleDesktopMode,
                    onToggleReader = onToggleReader,
                    onOpenTranslation = onOpenTranslation,
                    onToggleBrowserFullscreen = onToggleBrowserFullscreen,
                    onToggleFilter = onToggleFilter,
                    onBlockElement = onBlockElement,
                    onOpenMedia = onOpenMedia,
                )
                Spacer(Modifier.height(18.dp))
                FooterRow(
                    onExit = onExit,
                    onOpenMoreTools = onOpenMoreTools,
                    onOpenSettings = onOpenSettings,
                )
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SiteSummaryCard(
    url: String?,
    onOpenSiteSettings: (() -> Unit)?,
    hasCertificate: () -> Boolean,
    title: String,
    host: String,
    icon: Bitmap?,
    securityLevel: SecurityLevel,
    isLocalPage: Boolean,
    isCurrentPageBookmarked: Boolean,
    canUsePageActions: Boolean,
    onShowSiteInfo: () -> Unit,
    onToggleBookmark: () -> Unit,
    onSharePage: () -> Unit,
    onShowPageQr: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val favicon = icon?.takeUnless { it.isRecycled }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val compactIdentity = canUsePageActions && maxWidth < 360.dp
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, BrowserColors.cardBorder),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Actions keep their touch targets; title and host share the remaining width.
            SiteInformationAnchor(url, hasCertificate, onShowSiteInfo, onOpenSiteSettings,
                modifier = Modifier.weight(1f), preferAbove = true) { open ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .browserFocusRing(MaterialTheme.shapes.small, canUsePageActions, inset = true)
                        .clip(MaterialTheme.shapes.small)
                        .browserCombinedClickable(enabled = canUsePageActions, role = Role.Button, onClick = open)
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!compactIdentity || favicon != null) {
                        Box(Modifier.size(if (compactIdentity) 20.dp else 38.dp), contentAlignment = Alignment.Center) {
                            when {
                                !canUsePageActions -> Image(painterResource(R.drawable.ic_launcher_foreground), null,
                                    Modifier.requiredSize(68.dp))
                                favicon != null -> Image(remember(favicon) { favicon.asImageBitmap() }, null,
                                    Modifier.size(if (compactIdentity) 20.dp else 28.dp))
                                else -> Icon(painterResource(if (isLocalPage) R.drawable.ic_ui_file else R.drawable.ic_ui_globe),
                                    null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.width(if (compactIdentity) 6.dp else 10.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (canUsePageActions) Row(verticalAlignment = Alignment.CenterVertically) {
                            // The site card and the omnibar read the same SecurityLevel, so a
                            // certificate failure cannot look like a plain-HTTP warning here.
                            val (icon, tint) = if (isLocalPage) R.drawable.ic_ui_file to colors.onSurfaceVariant else when (securityLevel) {
                                SecurityLevel.SECURE -> R.drawable.ic_ui_info to colors.onSurfaceVariant
                                SecurityLevel.INSECURE, SecurityLevel.WARNING ->
                                    R.drawable.ic_ui_warning to BrowserColors.warning
                                SecurityLevel.DANGEROUS ->
                                    R.drawable.ic_ui_warning to colors.error
                            }
                            Icon(
                                painter = painterResource(icon),
                                contentDescription = stringResource(if (isLocalPage) R.string.local_html_file else when (securityLevel) {
                                    SecurityLevel.SECURE -> R.string.ui_secure_connection
                                    SecurityLevel.INSECURE -> R.string.ui_insecure_connection
                                    SecurityLevel.WARNING -> R.string.ui_connection_warning
                                    SecurityLevel.DANGEROUS -> R.string.ui_dangerous_connection
                                }),
                                modifier = Modifier.size(12.dp),
                                tint = tint,
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = host.ifBlank { stringResource(R.string.menu_title) },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Row {
                QuickIcon(
                    icon = if (isCurrentPageBookmarked) R.drawable.ic_ui_bookmark_filled else R.drawable.ic_ui_bookmark_add,
                    description = stringResource(if (isCurrentPageBookmarked) R.string.menu_remove_bookmark else R.string.menu_add_bookmark),
                    enabled = canUsePageActions && !isLocalPage,
                    active = isCurrentPageBookmarked,
                    onClick = onToggleBookmark,
                )
                QuickIcon(
                    icon = R.drawable.ic_ui_share,
                    description = stringResource(R.string.menu_share_page),
                    enabled = canUsePageActions,
                    onClick = onSharePage,
                )
                QuickIcon(
                    icon = R.drawable.ic_ui_qr,
                    description = stringResource(R.string.menu_page_qr),
                    enabled = canUsePageActions && !isLocalPage,
                    onClick = onShowPageQr,
                )
            }
        }
    }
    }
}

@Composable
private fun QuickIcon(
    icon: Int,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    active: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(48.dp)
            .browserFocusRing(CircleShape, enabled)
            .clip(CircleShape)
            .browserCombinedClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = description,
            modifier = Modifier.size(20.dp),
            tint = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                active -> colors.onSurface
                else -> colors.onSurfaceVariant
            },
        )
    }
}

@Composable
private fun LibraryCapsules(
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenFind: () -> Unit,
) {
    val entries = listOf(
        Triple(R.drawable.ic_ui_bookmark, R.string.menu_bookmarks, onOpenBookmarks),
        Triple(R.drawable.ic_ui_history, R.string.menu_history, onOpenHistory),
        Triple(R.drawable.ic_ui_download, R.string.menu_downloads, onOpenDownloads),
        Triple(R.drawable.ic_ui_search, R.string.menu_find, onOpenFind),
    )
    val labels = entries.map { stringResource(it.second) }
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val widestLabel = remember(labels, style, measurer) {
        labels.maxOf { measurer.measure(it, style, softWrap = false).size.width }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cellWidth = with(density) { ((maxWidth - 24.dp) / 4 - 8.dp).toPx() }
        val columns = if (density.fontScale > 1.5f || widestLabel > cellWidth) 2 else 4
        Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            entries.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (icon, label, action) ->
                        LibraryCapsule(icon, stringResource(label), action, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryCapsule(icon: Int, label: String, onClick: () -> Unit, modifier: Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 62.dp).browserFocusRing(MaterialTheme.shapes.medium),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/**
 * The 2x4 matrix: four boolean switches and four panel launchers, no empty cell.
 *
 * Every tile is the same [BrowserTileCard]; [BrowserTileCard] alone decides whether the row
 * announces itself as a switch or as a button, so the visual and the TalkBack semantics cannot
 * drift apart.
 */
@Composable
private fun ModeGrid(
    isIncognito: Boolean,
    isLocalPage: Boolean,
    isDesktopMode: Boolean,
    isTranslateActive: Boolean,
    isBrowserFullscreen: Boolean,
    isFilterEnabled: Boolean,
    globalFilterEnabled: Boolean,
    blockedCount: Int,
    mediaCount: Int,
    hasCastSession: Boolean,
    canUsePageActions: Boolean,
    onToggleIncognito: () -> Unit,
    onToggleDesktopMode: () -> Unit,
    onToggleReader: () -> Unit,
    onOpenTranslation: () -> Unit,
    onToggleBrowserFullscreen: (Boolean) -> Unit,
    onToggleFilter: (Boolean) -> Unit,
    onBlockElement: () -> Unit,
    onOpenMedia: () -> Unit,
) {
    val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val singleColumn = fontScale > 1.5f && maxWidth < 600.dp
    MenuControlRows(if (singleColumn) 1 else 2, listOf(
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_incognito,
            title = stringResource(if (isIncognito) R.string.menu_incognito_exit_short else R.string.menu_incognito_short),
            active = isIncognito,
            isToggle = true,
            onClick = onToggleIncognito,
            modifier = modifier,
        ) },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_monitor,
            title = stringResource(R.string.menu_desktop_site),
            enabled = canUsePageActions && !isLocalPage,
            active = isDesktopMode,
            isToggle = true,
            onClick = onToggleDesktopMode,
            modifier = modifier,
        ) },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_reader,
            title = stringResource(R.string.reader_mode),
            active = false,
            isToggle = false,
            enabled = canUsePageActions,
            onClick = onToggleReader,
            modifier = modifier,
        ) },
        { modifier ->
            val status = if (isTranslateActive) stringResource(R.string.menu_translation_active) else ""
            BrowserTileCard(
                iconRes = R.drawable.ic_ui_translate,
                title = stringResource(R.string.menu_translate),
                active = isTranslateActive,
                subtitle = status,
                isToggle = false,
                highlightActive = true,
                enabled = canUsePageActions,
                onClick = onOpenTranslation,
                modifier = modifier.semantics { if (isTranslateActive) stateDescription = status },
            )
        },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_shield,
            title = stringResource(R.string.menu_site_adblock),
            active = globalFilterEnabled && isFilterEnabled,
            isToggle = globalFilterEnabled,
            enabled = canUsePageActions,
            subtitle = if (!globalFilterEnabled) stringResource(R.string.filter_global_off)
                else if (!isFilterEnabled) stringResource(R.string.filter_site_off)
                else stringResource(R.string.menu_adblock_blocked, blockedCount),
            onClick = { onToggleFilter(!isFilterEnabled) },
            modifier = modifier,
        ) },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_block,
            title = stringResource(R.string.menu_block_element),
            active = false,
            isToggle = false,
            enabled = canUsePageActions && !isLocalPage,
            onClick = onBlockElement,
            modifier = modifier,
        ) },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_cast,
            title = stringResource(R.string.menu_cast),
            active = hasCastSession,
            isToggle = false,
            enabled = mediaCount > 0 || hasCastSession,
            subtitle = castSubtitle(hasCastSession, mediaCount),
            onClick = onOpenMedia,
            modifier = modifier,
        ) },
        { modifier -> BrowserTileCard(
            iconRes = R.drawable.ic_ui_fullscreen,
            title = stringResource(R.string.browser_fullscreen),
            active = isBrowserFullscreen,
            isToggle = true,
            onClick = { onToggleBrowserFullscreen(!isBrowserFullscreen) },
            modifier = modifier,
        ) },
    ))
    }
}

/**
 * The bottom bar: exit on the left, settings on the right.
 *
 * The right-most cell is the one a second tap on the menu button lands on, so it must be the safe
 * action. Exit keeps the white card face and borrows only the error colour for its glyph and label.
 */
@Composable
private fun FooterRow(onExit: () -> Unit, onOpenMoreTools: () -> Unit, onOpenSettings: () -> Unit) {
    val columns = if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.5f) 1 else 3
    MenuControlRows(columns, listOf(
        { modifier -> FooterAction(
            icon = R.drawable.ic_ui_exit,
            label = stringResource(R.string.menu_exit_short),
            destructive = true,
            onClick = onExit,
            modifier = modifier,
        ) },
        { modifier -> FooterAction(
            icon = R.drawable.ic_ui_more,
            label = stringResource(R.string.menu_more_tools),
            destructive = false,
            onClick = onOpenMoreTools,
            modifier = modifier,
        ) },
        { modifier -> FooterAction(
            icon = R.drawable.ic_ui_settings,
            label = stringResource(R.string.menu_settings),
            destructive = false,
            onClick = onOpenSettings,
            modifier = modifier,
        ) },
    ))
}


/** Measure equal-height controls at their allocated width, including CJK wrapping. */
@Composable
private fun MenuControlRows(columns: Int, controls: List<@Composable (Modifier) -> Unit>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        controls.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { control -> control(Modifier.weight(1f).fillMaxHeight()) }
            }
        }
    }
}

@Composable
private fun FooterAction(
    icon: Int,
    label: String,
    destructive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).browserFocusRing(MaterialTheme.shapes.medium),
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (destructive) colors.error else colors.onSurfaceVariant,
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (destructive) colors.error else colors.onSurface,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
fun MoreToolsSheet(
    onViewLocalSource: (() -> Unit)? = null,
    hasLocalFolder: Boolean = false,
    onChooseLocalFolder: (() -> Unit)? = null,
    canUsePageActions: Boolean,
    userScriptStatus: UserScriptStatus?,
    onPinWebsite: () -> Unit,
    onManageUserScripts: () -> Unit,
    onScanQr: () -> Unit,
    onOpenDeveloperTools: () -> Unit,
    onClearData: () -> Unit,
    onPrintPage: () -> Unit = {},
    onSavePage: () -> Unit = {},
    onReadAloud: () -> Unit = {},
    canReadAloud: Boolean = canUsePageActions,
    onDismiss: () -> Unit,
) {
    BrowserBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }.testTag("browser_menu")) {
            BrowserSheetHeader(
                title = stringResource(R.string.menu_more_tools),
                onBack = com.purebrowser.ui.shell.browserSheetDismiss(),
            )
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BrowserGroupCard {
                    if (onViewLocalSource != null) {
                        BrowserListItem(iconRes = R.drawable.ic_ui_script, title = stringResource(R.string.local_html_source), onClick = onViewLocalSource)
                        BrowserGroupDivider()
                    }
                    if (onChooseLocalFolder != null) {
                        BrowserListItem(
                            iconRes = R.drawable.ic_ui_folder,
                            title = stringResource(if (hasLocalFolder) R.string.local_html_change_folder else R.string.local_html_load_assets),
                            onClick = onChooseLocalFolder,
                        )
                        BrowserGroupDivider()
                    }
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_play,
                        title = stringResource(R.string.speech_read_page),
                        enabled = canReadAloud,
                        onClick = onReadAloud,
                    )
                    BrowserGroupDivider()
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_download,
                        title = stringResource(R.string.menu_save_page),
                        enabled = canUsePageActions,
                        onClick = onSavePage,
                    )
                    BrowserGroupDivider()
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_print,
                        title = stringResource(R.string.menu_print),
                        enabled = canUsePageActions,
                        onClick = onPrintPage,
                    )
                    BrowserGroupDivider()
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_home,
                        title = stringResource(R.string.pin_website),
                        enabled = canUsePageActions,
                        onClick = onPinWebsite,
                    )
                }
                BrowserGroupCard {
                    BrowserListItem(iconRes = R.drawable.ic_ui_qr, title = stringResource(R.string.qr_scan), onClick = onScanQr)
                    BrowserGroupDivider()
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_script,
                        title = stringResource(R.string.script_title),
                        onClick = onManageUserScripts,
                        trailing = {
                            val count = userScriptStatus?.runningIds?.size ?: 0
                            Text(pluralStringResource(R.plurals.script_status_running_count, count, count),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        },
                    )
                    BrowserGroupDivider()
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_terminal,
                        title = stringResource(R.string.menu_developer_tools),
                        onClick = onOpenDeveloperTools,
                    )
                }
                BrowserGroupCard {
                    BrowserListItem(
                        iconRes = R.drawable.ic_ui_delete,
                        title = stringResource(R.string.menu_clear_data),
                        onClick = onClearData,
                        destructive = true,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun castSubtitle(hasCastSession: Boolean, mediaCount: Int): String = when {
    hasCastSession -> stringResource(R.string.menu_cast_active)
    mediaCount > 0 -> stringResource(R.string.menu_cast_found, mediaCount)
    else -> ""
}
