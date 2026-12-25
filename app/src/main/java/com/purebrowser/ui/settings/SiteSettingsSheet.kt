package com.purebrowser.ui.settings

import com.purebrowser.ui.shell.userItemMotion
import com.purebrowser.ui.components.BrowserDropdownMenuItem
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.BrowserTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Velocity
import com.purebrowser.R
import com.purebrowser.core.VideoFit
import com.purebrowser.core.UserAgent
import androidx.compose.ui.platform.LocalContext
import com.purebrowser.site.*
import kotlin.math.roundToInt
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.BrowserDropdownMenu
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.components.BrowserGroupCard
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.theme.BrowserColors

// A downward fling at the top of this long form must not dismiss unsaved edits.
// Keep the header and footer available for dragging the sheet.
private object SiteFormScroll : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        Offset(0f, available.y.coerceAtLeast(0f))

    override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
        Velocity(0f, available.y.coerceAtLeast(0f))
}

private val SiteSettingsSaver = listSaver<SiteSettings, String>(
    save = { value -> listOf(
        value.filtering.toString(), value.javaScript.toString(), value.images.toString(),
        value.thirdPartyCookies.toString(), value.desktop.toString(), value.textZoom.toString(),
        value.camera.name, value.microphone.name, value.location.name, value.protectedMedia.name,
        value.externalApps.name, value.webDarkening.toString(), value.desktopWidth.toString(),
        value.enhancedPlayback?.toString().orEmpty(), value.videoMirror?.toString().orEmpty(),
        value.videoFit?.name.orEmpty(), value.userAgent.orEmpty(), value.downloads.name,
    ) },
    restore = { values -> SiteSettings(
        filtering = values[0].toBoolean(), javaScript = values[1].toBoolean(), images = values[2].toBoolean(),
        thirdPartyCookies = values[3].toBoolean(), desktop = values[4].toBoolean(), textZoom = values[5].toInt(),
        camera = SitePermission.valueOf(values[6]), microphone = SitePermission.valueOf(values[7]),
        location = SitePermission.valueOf(values[8]), protectedMedia = SitePermission.valueOf(values[9]),
        externalApps = SitePermission.valueOf(values[10]), webDarkening = values[11].toBoolean(),
        desktopWidth = values[12].toInt(),
        enhancedPlayback = values[13].ifEmpty { null }?.toBoolean(),
        videoMirror = values[14].ifEmpty { null }?.toBoolean(),
        videoFit = values[15].ifEmpty { null }?.let(VideoFit::valueOf),
        userAgent = values.getOrNull(16)?.ifEmpty { null },
        downloads = if (values.getOrNull(17) == DownloadPermission.BLOCK.name)
            DownloadPermission.BLOCK else DownloadPermission.ASK,
    ) },
)

@Composable
fun SiteSettingsSheet(origin: String, settings: SiteSettings, busy: Boolean,
    onSave: ((SiteSettings) -> SiteSettings, () -> Unit) -> Unit, onReset: (() -> Unit) -> Unit, onDismiss: () -> Unit,
    onClearSiteData: ((close: () -> Unit) -> Unit)? = null, defaultEnhancedPlayback: Boolean = true,
    needsRepair: Boolean = false, onRepair: () -> Unit = {}, blockThirdPartyCookies: Boolean = false) {
    // Keep unsaved edits while another surface (for example a remembered permission decision)
    // updates this origin's stored settings; only switching origin starts a new draft. The draft is
    // saveable so rotation/Activity recreation does not discard edits.
    // The baseline must survive the same recreation as the draft; otherwise a field that changed
    // externally while the sheet was open looks like a user edit after restoration.
    val initial = rememberSaveable(origin, saver = SiteSettingsSaver) { settings }
    var draft by rememberSaveable(origin, stateSaver = SiteSettingsSaver) { mutableStateOf(settings) }
    var confirmReset by remember { mutableStateOf(false) }
    var editingUserAgent by rememberSaveable { mutableStateOf(false) }
    var userAgentDraft by rememberSaveable { mutableStateOf("") }
    var editingTextZoom by rememberSaveable { mutableStateOf(false) }
    var textZoomDraft by rememberSaveable { mutableFloatStateOf(100f) }
    val context = LocalContext.current
    val defaultAgent = remember(context) { android.webkit.WebSettings.getDefaultUserAgent(context) }
    BrowserBottomSheet(onDismissRequest = onDismiss, dismissEnabled = !busy) {
        val dismiss = browserSheetDismiss()
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f)) {
            BrowserSheetHeader(stringResource(R.string.site_settings), onBack = { if (!busy) dismiss() })
            Column(Modifier.weight(1f)
                .nestedScroll(SiteFormScroll)
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(horizontal = 16.dp, vertical = 4.dp)) {
                if (needsRepair) SiteStorageRepairNotice(busy, onRepair)
                BrowserGroupCard() {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        SiteToggle(stringResource(R.string.site_filtering), draft.filtering, !busy) { draft = draft.copy(filtering = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(R.string.site_javascript), draft.javaScript, !busy) { draft = draft.copy(javaScript = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(R.string.site_images), draft.images, !busy) { draft = draft.copy(images = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(if (blockThirdPartyCookies) R.string.site_third_party_cookies_blocked else R.string.site_third_party_cookies),
                            draft.thirdPartyCookies && !blockThirdPartyCookies, !busy && !blockThirdPartyCookies) { draft = draft.copy(thirdPartyCookies = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(R.string.menu_desktop_site), draft.desktop, !busy) { draft = draft.copy(desktop = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteDropdownRow(
                            label = stringResource(R.string.site_user_agent),
                            valueLabel = UserAgent.presetFor(draft.userAgent)?.label ?: stringResource(
                                if (draft.userAgent == null) R.string.site_user_agent_default else R.string.site_user_agent_custom,
                            ),
                            enabled = !busy,
                            options = listOf("default") + UserAgent.Preset.entries.map { it.name } + "custom",
                            optionLabel = { choice -> when (choice) {
                                "default" -> stringResource(R.string.site_user_agent_default)
                                "custom" -> stringResource(R.string.site_user_agent_custom)
                                else -> UserAgent.Preset.valueOf(choice).label
                            } },
                            onSelect = { choice -> when (choice) {
                                "default" -> draft = draft.copy(userAgent = null)
                                "custom" -> {
                                    userAgentDraft = draft.userAgent.orEmpty()
                                    editingUserAgent = true
                                }
                                else -> draft = draft.copy(userAgent = UserAgent.Preset.valueOf(choice).value(defaultAgent))
                            } },
                        )
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(R.string.site_web_darkening), draft.webDarkening, !busy) { draft = draft.copy(webDarkening = it) }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteValueRow(stringResource(R.string.site_text_zoom_title), !busy) {
                            BrowserSecondaryButton(onClick = {
                                textZoomDraft = draft.textZoom.toFloat()
                                editingTextZoom = true
                            }, enabled = !busy, modifier = Modifier.widthIn(max = it)) {
                                Text(stringResource(R.string.site_text_zoom_value, draft.textZoom))
                            }
                        }
                        BrowserGroupDivider(inset = 0.dp)
                        SiteToggle(stringResource(R.string.site_enhanced_playback), draft.useEnhancedPlayback(defaultEnhancedPlayback), !busy) {
                            draft = draft.copy(enhancedPlayback = it)
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                BrowserGroupCard(title = stringResource(R.string.site_permissions)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        SiteDropdownRow(
                            label = stringResource(R.string.external_apps),
                            valueLabel = stringResource(draft.externalApps.label()),
                            enabled = !busy,
                            options = SitePermission.entries,
                            optionLabel = { stringResource(it.label()) },
                            onSelect = { draft = draft.copy(externalApps = it) },
                        )
                        BrowserGroupDivider(inset = 0.dp)
                        SiteDropdownRow(
                            label = stringResource(R.string.site_downloads),
                            valueLabel = stringResource(draft.downloads.label()),
                            enabled = !busy,
                            options = DownloadPermission.entries,
                            optionLabel = { stringResource(it.label()) },
                            onSelect = { draft = draft.copy(downloads = it) },
                        )
                        SiteCapability.entries.forEach { capability ->
                            BrowserGroupDivider(inset = 0.dp)
                            val capabilityLabel = stringResource(capability.label())
                            val currentLabel = stringResource(draft.permission(capability).label())
                            SiteDropdownRow(
                                label = capabilityLabel,
                                valueLabel = currentLabel,
                                enabled = !busy,
                                options = SitePermission.entries,
                                optionLabel = { stringResource(it.label()) },
                                onSelect = { permission -> draft = draft.withPermission(capability, permission) },
                            )
                        }
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BrowserActionPill(stringResource(R.string.site_reset), { confirmReset = true }, enabled = !busy && !needsRepair, destructive = true)
                    if (onClearSiteData != null) BrowserActionPill(
                        stringResource(R.string.clear_this_site), { onClearSiteData(dismiss) }, enabled = !busy, destructive = true,
                    )
                }
            }
            if (editingTextZoom) BrowserAlertDialog(
                onDismissRequest = { editingTextZoom = false },
                title = { Text(stringResource(R.string.site_text_zoom_title)) },
                text = {
                    Column {
                        val label = stringResource(R.string.site_text_zoom, textZoomDraft.roundToInt())
                        Text(label)
                        Slider(value = textZoomDraft, onValueChange = { textZoomDraft = it },
                            valueRange = 50f..200f, steps = 29,
                            colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
                            modifier = Modifier.browserFocusRing(CircleShape).semantics {
                                contentDescription = label
                            })
                    }
                },
                confirmButton = { BrowserTextButton(onClick = {
                    draft = draft.copy(textZoom = textZoomDraft.roundToInt())
                    editingTextZoom = false
                }) { Text(stringResource(R.string.action_confirm)) } },
                dismissButton = { BrowserTextButton(onClick = { editingTextZoom = false }) { Text(stringResource(R.string.action_cancel)) } },
            )
            if (editingUserAgent) {
                val invalidUserAgent = userAgentDraft.any(Char::isISOControl)
                BrowserAlertDialog(
                onDismissRequest = { editingUserAgent = false },
                title = { Text(stringResource(R.string.site_user_agent_dialog)) },
                text = {
                    BrowserTextField(
                        value = userAgentDraft,
                        onValueChange = { userAgentDraft = it.take(SiteSettingsRepository.MAX_USER_AGENT) },
                        label = stringResource(R.string.site_user_agent),
                        errorMessage = if (invalidUserAgent) stringResource(R.string.site_user_agent_invalid) else null,
                        placeholder = stringResource(R.string.site_user_agent_hint),
                    )
                },
                confirmButton = {
                    BrowserTextButton(
                        enabled = !invalidUserAgent,
                        onClick = {
                            draft = draft.copy(
                                userAgent = SiteSettingsRepository.normalizeUserAgent(userAgentDraft),
                            )
                            editingUserAgent = false
                        },
                    ) { Text(stringResource(R.string.action_confirm)) }
                },
                dismissButton = {
                    BrowserTextButton(onClick = { editingUserAgent = false }) { Text(stringResource(R.string.action_cancel)) }
                },
            )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BrowserActionPill(
                    text = stringResource(R.string.action_cancel),
                    enabled = !busy,
                    onClick = dismiss,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                BrowserPrimaryButton(
                    onClick = {
                        val submitted = draft
                        onSave({ current -> mergeSiteDraft(initial, submitted, current) }, dismiss)
                    },
                    enabled = !busy && !needsRepair,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.site_save_reload))
                }
            }
        }
        if (confirmReset) com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
            title = stringResource(R.string.site_reset),
            message = stringResource(R.string.site_reset_confirm, origin),
            confirmText = stringResource(R.string.site_reset),
            onConfirm = { confirmReset = false; onReset(dismiss) },
            onDismiss = { confirmReset = false },
        )
    }
}

@Composable
fun ManagedSitesSheet(sites: Map<String, SiteSettings>, onSelect: (String) -> Unit, onDismiss: () -> Unit,
    needsRepair: Boolean = false, busy: Boolean = false, onRepair: () -> Unit = {}) {
    var query by rememberSaveable { mutableStateOf("") }
    BrowserBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            BrowserSheetHeader(stringResource(R.string.site_settings), onBack = browserSheetDismiss())
            if (needsRepair) SiteStorageRepairNotice(busy, onRepair)
            LibrarySearchField(query, stringResource(R.string.site_search), onQueryChange = { query = it })
            val origins = remember(sites, query) { sites.keys.filter { it.contains(query, true) }.sorted() }
            if (origins.isEmpty()) Text(stringResource(if (sites.isEmpty()) R.string.site_none else R.string.library_no_results),
                modifier = Modifier.padding(vertical = 20.dp))
            if (origins.isNotEmpty()) Surface(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, BrowserColors.cardBorder),
            ) {
                LazyColumn(Modifier.fillMaxSize(), overscrollEffect = null) {
                    itemsIndexed(origins, key = { _, origin -> origin }) { index, origin ->
                        Column(userItemMotion()) {
                        BrowserListItem(
                            title = origin,
                            onClick = { onSelect(origin) },
                            containerColor = Color.Transparent,
                        )
                        if (index < origins.lastIndex) BrowserGroupDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SiteStorageRepairNotice(busy: Boolean, onRepair: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Text(stringResource(R.string.site_storage_unreadable), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 8.dp))
    BrowserTextButton(onClick = { confirm = true }, enabled = !busy, destructive = true) { Text(stringResource(R.string.site_repair)) }
    if (confirm) com.purebrowser.ui.shell.BrowserConfirmDialog(destructive = true,
        title = stringResource(R.string.site_repair),
        message = stringResource(R.string.site_repair_confirm),
        confirmText = stringResource(R.string.site_repair),
        onConfirm = { confirm = false; onRepair() },
        onDismiss = { confirm = false },
        enabled = !busy,
    )
}

@Composable
fun WebsitePermissionDialog(prompt: WebsitePermissions.Prompt, onRespond: (Boolean, Boolean) -> Unit) {
    var remember by remember(prompt) { mutableStateOf(false) }
    com.purebrowser.ui.shell.BrowserAlertDialog(onDismissRequest = { onRespond(false, false) },
        title = { Text(stringResource(R.string.site_permission_request)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prompt.origin, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.site_permission_request_summary), Modifier.padding(top = 12.dp))
                prompt.capabilities.forEach { Text("• " + stringResource(it.label()), Modifier.padding(vertical = 4.dp)) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).browserRowToggleable(remember, role = Role.Checkbox) { remember = it }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = remember, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (prompt.privateSession) R.string.site_remember_private else R.string.site_remember),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { BrowserTextButton(onClick = { onRespond(true, remember) }) { Text(stringResource(R.string.site_allow)) } },
        dismissButton = { BrowserTextButton(onClick = { onRespond(false, remember) }) { Text(stringResource(R.string.site_block)) } })
}

@Composable
private fun SiteToggle(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    // The form group already supplies the row inset.
    SettingsToggle(
        title = label, checked = checked, enabled = enabled, onChange = onChange,
        modifier = Modifier.heightIn(min = 56.dp),
        // Avoid stacking ListItem padding over the group content inset.
        contentPadding = PaddingValues(horizontal = 0.dp),
    )
}

/** Keep labels and choices in the same horizontal row, letting each wrap with large fonts. */
@Composable
private fun SiteValueRow(label: String, enabled: Boolean, choice: @Composable (androidx.compose.ui.unit.Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        val choiceWidth = maxWidth * .5f
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            choice(choiceWidth)
        }
    }
}

@Composable
private fun <T> SiteDropdownRow(
    label: String,
    valueLabel: String,
    enabled: Boolean,
    options: List<T>,
    optionLabel: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    SiteValueRow(label, enabled) { maxWidth ->
        Box {
            BrowserSecondaryButton(onClick = { expanded = true }, enabled = enabled,
                modifier = Modifier.widthIn(max = maxWidth).semantics { contentDescription = "$label: $valueLabel" }) {
                Text(valueLabel)
            }
            BrowserDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    val text = optionLabel(option)
                    val active = text == valueLabel
                    BrowserDropdownMenuItem(
                        text = { Text(text) },
                        modifier = Modifier.semantics {
                            selected = active
                            role = Role.RadioButton
                        },
                        trailingIcon = if (active) {
                            { Icon(painterResource(R.drawable.ic_ui_check), null, Modifier.size(18.dp)) }
                        } else null,
                        onClick = { onSelect(option); expanded = false },
                    )
                }
            }
        }
    }
}

private fun SiteCapability.label() = when (this) {
    SiteCapability.CAMERA -> R.string.site_camera
    SiteCapability.MICROPHONE -> R.string.site_microphone
    SiteCapability.LOCATION -> R.string.site_location
    SiteCapability.PROTECTED_MEDIA -> R.string.site_protected_media
}
private fun SitePermission.label() = when (this) {
    SitePermission.ASK -> R.string.site_ask
    SitePermission.ALLOW -> R.string.site_allow
    SitePermission.BLOCK -> R.string.site_block
}
private fun DownloadPermission.label() = when (this) {
    DownloadPermission.ASK -> R.string.site_ask
    DownloadPermission.BLOCK -> R.string.site_block
}

/**
 * Applies only fields the user changed in this sheet to the settings currently on disk. A permission
 * prompt can update this origin while the sheet is open; saving the whole stale `draft` would put the
 * old permission back.
 */
internal fun mergeSiteDraft(initial: SiteSettings, draft: SiteSettings, current: SiteSettings): SiteSettings {
    fun <T> changed(before: T, after: T, existing: T): T = if (after != before) after else existing
    return current.copy(
        filtering = changed(initial.filtering, draft.filtering, current.filtering),
        javaScript = changed(initial.javaScript, draft.javaScript, current.javaScript),
        images = changed(initial.images, draft.images, current.images),
        thirdPartyCookies = changed(initial.thirdPartyCookies, draft.thirdPartyCookies, current.thirdPartyCookies),
        desktop = changed(initial.desktop, draft.desktop, current.desktop),
        textZoom = changed(initial.textZoom, draft.textZoom, current.textZoom),
        camera = changed(initial.camera, draft.camera, current.camera),
        microphone = changed(initial.microphone, draft.microphone, current.microphone),
        location = changed(initial.location, draft.location, current.location),
        protectedMedia = changed(initial.protectedMedia, draft.protectedMedia, current.protectedMedia),
        externalApps = changed(initial.externalApps, draft.externalApps, current.externalApps),
        downloads = changed(initial.downloads, draft.downloads, current.downloads),
        webDarkening = changed(initial.webDarkening, draft.webDarkening, current.webDarkening),
        userAgent = changed(initial.userAgent, draft.userAgent, current.userAgent),
        enhancedPlayback = changed(initial.enhancedPlayback, draft.enhancedPlayback, current.enhancedPlayback),
    )
}
