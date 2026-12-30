package com.purebrowser.ui.settings

import com.purebrowser.ui.shell.BrowserPageTransition
import androidx.compose.foundation.shape.CircleShape
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.components.BrowserIconButton
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.purebrowser.data.BrowserPreferences
import com.purebrowser.data.ThemeMode
import com.purebrowser.data.VideoPreferences
import com.purebrowser.core.PlaybackSpeed
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.update.UpdateRepository
import com.purebrowser.download.DownloadDestinationMode
import com.purebrowser.download.DownloadSettings
import com.purebrowser.home.HomepageMode
import com.purebrowser.search.SearchEngine
import com.purebrowser.ui.components.BrowserTextField
import androidx.compose.foundation.selection.selectableGroup
import kotlin.math.roundToInt
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.TextInputDialog
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.localizedResources

private val SettingsCategoryWidth = 248.dp

internal fun useTwoPaneSettings(width: Dp, height: Dp, fontScale: Float) =
    width >= 840.dp && height >= 480.dp && fontScale <= 1.5f

/** Category navigation stays mounted while pickers and filter lists are open. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
/** Visible summary for the secure DNS setting; null means no message. */
internal fun secureDnsSummaryRes(state: com.purebrowser.network.SecureDnsController.State): Int? = when {
    !state.supported -> R.string.secure_dns_unsupported
    state.error -> R.string.secure_dns_apply_failed
    else -> null
}

@Composable
internal fun TelemetryDetailsDialog(onDismiss: () -> Unit) {
    val resources = localizedResources()
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        scrollableContent = true,
        title = { Text(resources.getString(R.string.telemetry_details_title)) },
        text = {
            Text(
                text = resources.getString(R.string.telemetry_details_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            BrowserTextButton(onClick = onDismiss) { Text(resources.getString(R.string.ui_ok)) }
        },
    )
}

@Composable
fun SettingsSheet(
    childOpen: Boolean = false,
    restoreLastSession: Boolean,
    onRestoreLastSessionChange: (Boolean) -> Unit,
    isDefaultBrowser: Boolean,
    onSetDefaultBrowser: () -> Unit,
    currentSearchEngine: SearchEngine,
    availableSearchEngines: List<SearchEngine>,
    onSearchEngineChange: (SearchEngine) -> Unit,
    onAddCustomSearchEngine: (String, String, String?) -> Boolean,
    onRemoveCustomSearchEngine: (SearchEngine) -> Unit,
    currentImageSearchEngine: SearchEngine,
    availableImageSearchEngines: List<SearchEngine>,
    onImageSearchEngineChange: (SearchEngine) -> Unit,
    onAddCustomImageSearchEngine: (String, String) -> Boolean,
    onRemoveCustomImageSearchEngine: (SearchEngine) -> Unit,
    currentHomepageMode: HomepageMode,
    currentHomepage: String,
    onHomepageModeChange: (HomepageMode) -> Unit,
    onHomepageChange: (String) -> Boolean,
    onManageCustomFilters: () -> Unit,
    onManageUserScripts: () -> Unit,
    onOpenProject: (String) -> Unit,
    onManageSites: () -> Unit,
    onOpenTranslation: () -> Unit = {},
    downloadSettings: DownloadSettings,
    onUseSystemDownloadDirectory: () -> Unit,
    onChooseDownloadDirectory: () -> Unit,
    onDownloadThreadCountChange: (Int) -> Unit,
    onDownloadNetworkChange: (Boolean) -> Unit = {},
    onDownloadConcurrencyChange: (Int) -> Unit = {},
    onDownloadSpeedLimitChange: (Int) -> Unit = {},
    downloadNotificationsEnabled: Boolean = true,
    onDownloadNotifications: () -> Unit = {},
    externalDownloaderActions: ExternalDownloaderActions = ExternalDownloaderActions(),
    onOpenCloudSync: () -> Unit = {},
    preferences: BrowserPreferences,
    secureDnsState: com.purebrowser.network.SecureDnsController.State = com.purebrowser.network.SecureDnsController.State(),
    onPreferencesChange: (BrowserPreferences) -> Unit,
    isIncognito: Boolean = false,
    onIncognitoChange: (Boolean) -> Unit = {},
    onClearData: () -> Unit,
    onManagePasswords: () -> Unit = {},
    onExportSettings: () -> Unit = {},
    onImportSettings: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val textResources = localizedResources()
    val context = LocalContext.current
    val localeManager = if (android.os.Build.VERSION.SDK_INT >= 33)
        context.getSystemService(android.app.LocaleManager::class.java) else null
    val languageTag = if (android.os.Build.VERSION.SDK_INT >= 33)
        localeManager?.applicationLocales?.get(0)?.let { locale ->
            if (locale.language == "zh") {
                if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-Hant" else "zh-Hans"
            } else locale.language
        }.orEmpty() else ""
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showUpdate by rememberSaveable { mutableStateOf(false) }
    if (showUpdate) UpdatePanel { showUpdate = false }
    var showTelemetryDetails by rememberSaveable { mutableStateOf(false) }
    if (showTelemetryDetails) TelemetryDetailsDialog { showTelemetryDetails = false }
    var highlightTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var sectionName by rememberSaveable { mutableStateOf<String?>(null) }
    var picker by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerGeneration by rememberSaveable { mutableLongStateOf(0L) }
    val openPicker: (String) -> Unit = { pickerGeneration++; picker = it }
    val selected = SettingsCategory.entries.firstOrNull { it.name == sectionName }
    fun searchLabel(title: Int) = when (title) {
        R.string.download_concurrent -> textResources.getString(title, downloadSettings.maxConcurrentDownloads)
        R.string.ui_connections_818c76 -> textResources.getString(title, downloadSettings.threadCount)
        else -> textResources.getString(title)
    }
    // Each pane keeps its own scroll position and field state: leaving a category and coming back
    // returns to where the reader was, instead of to the top of the list.
    val paneState = rememberSaveableStateHolder()
    val updateVideo = { value: VideoPreferences -> onPreferencesChange(preferences.copy(video = value)) }

    fun openCategory(category: SettingsCategory, highlight: String? = null) {
        highlightTitle = highlight
        when (category) {
            SettingsCategory.DEFAULT_BROWSER -> onSetDefaultBrowser()
            SettingsCategory.EXTENSIONS -> onManageCustomFilters()
            SettingsCategory.PASSWORDS -> onManagePasswords()
            SettingsCategory.SCRIPTS -> onManageUserScripts()
            else -> sectionName = category.name
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    // Opening the keyboard scrolls the active pane. Switching layouts would unmount its editor.
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val density = LocalDensity.current
    val twoPane = with(density) {
        useTwoPaneSettings(
            (constraints.maxWidth - insets.getLeft(this, LayoutDirection.Ltr) - insets.getRight(this, LayoutDirection.Ltr)).toDp(),
            (constraints.maxHeight - insets.getTop(this) - insets.getBottom(this)).toDp(),
            fontScale,
        )
    }
    val back = {
        if (!childOpen && picker == null && !showUpdate && !showTelemetryDetails) {
            if (selected != null && !twoPane) {
                highlightTitle = null
                sectionName = null
            } else {
                onDismiss()
            }
        }
    }
    BrowserFullscreenSheet(onDismissRequest = back,
        dismissEnabled = !childOpen && picker == null && !showUpdate && !showTelemetryDetails) {
    val dismiss = com.purebrowser.ui.shell.browserSheetDismiss()
    CompositionLocalProvider(LocalSettingHighlight provides highlightTitle) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
        .testTag(if (selected == null) "settings_root" else "settings_detail")) {
        Box(Modifier.fillMaxSize().sheetInsetsPadding()) {
            // Material 3's expanded window class; below it the list owns the width and a
            // category is a pushed page.
            val categories: @Composable () -> Unit = {
                CompositionLocalProvider(LocalSettingHighlight provides null) {
                    paneState.SaveableStateProvider("settings-root") {
                        SettingsPage(textResources.getString(R.string.menu_settings), dismiss) {
                            LibrarySearchField(
                                query = searchQuery,
                                label = textResources.getString(R.string.settings_search),
                                onQueryChange = { searchQuery = it.take(128) },
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                            if (searchQuery.isNotBlank()) {
                                val locale = textResources.configuration.locales[0]
                                val results = remember(searchQuery, locale, downloadSettings, preferences.bottomAddressBar, preferences.video.enhancedControls, preferences.secureDns.scope) { SETTINGS_SEARCH.filter { (title, category) ->
                                    (title != R.string.app_language || localeManager != null) &&
                                        (title != R.string.fixed_top_bar || !preferences.bottomAddressBar) &&
                                        (preferences.video.enhancedControls || title !in setOf(
                                            R.string.ui_brightness_and_volume_gestures, R.string.ui_swipe_to_seek,
                                            R.string.ui_hold_for_temporary_speed_boost, R.string.ui_hold_speed)) &&
                                        (searchLabel(title).contains(searchQuery, true) ||
                                         (title == R.string.menu_clear_data && textResources.getString(R.string.clear_on_exit).contains(searchQuery, true)) ||
                                         textResources.getString(category.titleRes).contains(searchQuery, true))
                                }.map { entry ->
                                    if (entry.first == R.string.secure_dns_domains && preferences.secureDns.scope == com.purebrowser.network.SecureDnsScope.ALL)
                                        R.string.secure_dns_scope to entry.second else entry
                                }.distinct() }
                                if (results.isEmpty()) Text(
                                    textResources.getString(R.string.library_no_results),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 40.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                results.forEach { (title, category) ->
                                    val label = searchLabel(title)
                                    SettingsItem(label, textResources.getString(category.titleRes), {
                                        openCategory(category, label)
                                        if (title == R.string.menu_clear_data) onClearData()
                                        if (title == R.string.secure_dns_domains) openPicker("secureDnsDomains")
                                        if (title == R.string.secure_dns_scope) openPicker("secureDnsScope")
                                        if (title in SUGGESTION_SETTINGS) openPicker("suggestions")
                                        if (title == R.string.context_search_image) openPicker("search")
                                    }, category.icon)
                                }
                            }
                            if (searchQuery.isBlank()) SETTINGS_GROUPS.forEach { (group, categories) ->
                                SettingsGroupCard(title = group?.let { textResources.getString(it.titleRes) }) {
                                    categories.forEachIndexed { index, category ->
                                        if (index > 0) SettingsDivider()
                                        SettingsItem(
                                            title = textResources.getString(category.titleRes),
                                            subtitle = if (category == SettingsCategory.DEFAULT_BROWSER)
                                                textResources.getString(if (isDefaultBrowser) R.string.ui_set_as_default else R.string.ui_not_set_as_default)
                                            else "",
                                            onClick = { openCategory(category) },
                                            iconRes = category.icon,
                                            valueAtEnd = !twoPane && category == SettingsCategory.DEFAULT_BROWSER,
                                            selected = if (twoPane) category == (selected ?: SettingsCategory.APPEARANCE) else null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            key(twoPane) {
                Row(Modifier.fillMaxSize()) {
                    if (twoPane) {
                        Box(Modifier.width(SettingsCategoryWidth).selectableGroup()) { categories() }
                        VerticalDivider(thickness = 0.5.dp)
                    }
                    BrowserPageTransition(
                        targetState = if (twoPane) selected ?: SettingsCategory.APPEARANCE else selected,
                        modifier = Modifier.weight(1f),
                        travel = !twoPane,
                    ) { category ->
                        if (category == null) categories()
                        else paneState.SaveableStateProvider(category.name) {
                            SettingsPage(textResources.getString(category.titleRes), if (twoPane) null else dismiss) {
                                when (category) {
                                    SettingsCategory.BROWSING -> {
                                        SettingsGroupCard(title = textResources.getString(R.string.settings_group_search)) {
                                            SettingsItem(textResources.getString(R.string.ui_search_engine), currentSearchEngine.displayName(textResources), { openPicker("search") })
                                            SettingsDivider()
                                            val suggestionSources = buildList {
                                                if (preferences.bookmarkSuggestionsEnabled) add(textResources.getString(R.string.omnibar_suggestions_bookmarks))
                                                if (preferences.historySuggestionsEnabled) add(textResources.getString(R.string.omnibar_suggestions_history))
                                                when {
                                                    preferences.searchSuggestionsEnabled ->
                                                        add(textResources.getString(R.string.omnibar_suggestions_online))
                                                    preferences.privateSearchSuggestionsEnabled ->
                                                        add(textResources.getString(R.string.ui_private_search_suggestions))
                                                }
                                            }
                                            val suggestionSummary = if (suggestionSources.isEmpty()) {
                                                textResources.getString(R.string.omnibar_suggestions_off)
                                            } else suggestionSources.joinToString(" · ")
                                            SettingsItem(
                                                title = textResources.getString(R.string.omnibar_suggestions_title),
                                                subtitle = suggestionSummary,
                                                onClick = { openPicker("suggestions") },
                                            )
                                        }
                                        SettingsGroupCard(title = textResources.getString(R.string.settings_language_translation)) {
                                            if (localeManager != null) {
                                                SettingsItem(textResources.getString(R.string.app_language),
                                                    textResources.getString(APP_LANGUAGES.firstOrNull { it.first == languageTag }?.second
                                                        ?: R.string.ui_system_default),
                                                    { openPicker("language") }, valueAtEnd = true)
                                                SettingsDivider()
                                            }
                                            SettingsItem(textResources.getString(R.string.translate_settings_title), "", onOpenTranslation)
                                        }
                                    }
                                    SettingsCategory.APPEARANCE -> {
                                        SettingsGroupCard(title = textResources.getString(R.string.ui_startup)) {
                                            SettingsItem(textResources.getString(R.string.cd_home), if (currentHomepageMode == HomepageMode.NAVIGATION) textResources.getString(R.string.ui_shortcuts_homepage) else currentHomepage,
                                                { openPicker("home") })
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_restore_pages_on_startup),
                                                checked = restoreLastSession,
                                                onChange = onRestoreLastSessionChange,
                                            )
                                        }
                                        SettingsGroupCard(title = textResources.getString(R.string.ui_appearance)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.browser_fullscreen),
                                                checked = preferences.browserFullscreenEnabled,
                                                onChange = { onPreferencesChange(preferences.copy(browserFullscreenEnabled = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.toolbar_position),
                                                textResources.getString(if (preferences.bottomAddressBar) R.string.toolbar_bottom else R.string.toolbar_top),
                                                { openPicker("toolbar") }, valueAtEnd = true)
                                            if (!preferences.bottomAddressBar) {
                                                SettingsDivider()
                                                SettingsToggle(
                                                    title = textResources.getString(R.string.fixed_top_bar),
                                                    checked = preferences.fixedTopBar,
                                                    onChange = { onPreferencesChange(preferences.copy(fixedTopBar = it)) },
                                                )
                                            }
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.swipe_tab_switch),
                                                checked = preferences.swipeTabs,
                                                onChange = { onPreferencesChange(preferences.copy(swipeTabs = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.pull_to_refresh),
                                                checked = preferences.pullToRefresh,
                                                onChange = { onPreferencesChange(preferences.copy(pullToRefresh = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.ui_app_theme), textResources.getString(preferences.theme.labelRes), { openPicker("theme") }, valueAtEnd = true)

                                        }
                                    }
                                    SettingsCategory.PRIVACY -> {
                                        SettingsGroupCard(title = textResources.getString(R.string.secure_dns_title)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.secure_dns_enable),
                                                summary = secureDnsSummaryRes(secureDnsState)?.let(textResources::getString).orEmpty(),
                                                checked = preferences.secureDns.enabled,
                                                onChange = { onPreferencesChange(preferences.copy(secureDns = preferences.secureDns.copy(enabled = it))) },
                                                // The controller applies the latest desired state in order.
                                                // Applying a change does not make the preference unavailable.
                                                enabled = secureDnsState.supported || preferences.secureDns.enabled,
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.secure_dns_provider),
                                                secureDnsLabel(preferences.secureDns.provider),
                                                { openPicker("secureDns") }, valueAtEnd = true)
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.secure_dns_scope),
                                                secureDnsScopeLabel(preferences.secureDns.scope),
                                                { openPicker("secureDnsScope") }, valueAtEnd = true)
                                        }
                                        SettingsGroupCard() {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_incognito_browsing),
                                                checked = isIncognito,
                                                onChange = onIncognitoChange,
                                            )
                                        }
                                        SettingsGroupCard(title = textResources.getString(R.string.settings_sites_and_data)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.block_third_party_cookies),
                                                checked = preferences.blockThirdPartyCookies,
                                                onChange = { onPreferencesChange(preferences.copy(blockThirdPartyCookies = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.site_settings), "", onManageSites)
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.menu_clear_data), "", onClearData)
                                        }
                                        SettingsGroupCard(title = textResources.getString(R.string.telemetry_section_title)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.telemetry_toggle_title),
                                                checked = preferences.crashAndStatsEnabled,
                                                onChange = { onPreferencesChange(preferences.copy(crashAndStatsEnabled = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(
                                                title = textResources.getString(R.string.telemetry_details_title),
                                                subtitle = "",
                                                onClick = { showTelemetryDetails = true },
                                            )
                                        }
                                    }
                                    // These categories open their system screen or sheet directly.
                                    SettingsCategory.DEFAULT_BROWSER, SettingsCategory.EXTENSIONS,
                                    SettingsCategory.PASSWORDS, SettingsCategory.SCRIPTS -> Unit
                                    SettingsCategory.BACKUP -> SettingsGroupCard {
                                        SettingsItem(textResources.getString(R.string.settings_export), "", onExportSettings, showChevron = false)
                                        SettingsDivider()
                                        SettingsItem(textResources.getString(R.string.settings_import), "", onImportSettings, showChevron = false)
                                        SettingsDivider()
                                        SettingsItem(textResources.getString(R.string.cloud_sync_title),
                                            textResources.getString(R.string.cloud_sync_subtitle), onOpenCloudSync)
                                    }
                                    SettingsCategory.VIDEO -> {
                                        val video = preferences.video
                                        SettingsGroupCard(title = textResources.getString(R.string.ui_video_playback)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.background_playback),
                                                checked = video.backgroundPlayback,
                                                onChange = { updateVideo(video.copy(backgroundPlayback = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.ui_default_playback_speed), PlaybackSpeed.label(video.preferredSpeed), { openPicker("speed") }, valueAtEnd = true)
                                        }
                                        SettingsGroupCard(title = textResources.getString(R.string.ui_fullscreen_experience)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_enhanced_video_controls),
                                                checked = video.enhancedControls,
                                                onChange = { updateVideo(video.copy(enhancedControls = it)) },
                                            )
                                        }
                                        if (video.enhancedControls) SettingsGroupCard(title = textResources.getString(R.string.ui_fullscreen_gestures)) {
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_brightness_and_volume_gestures),
                                                checked = video.verticalGestures,
                                                onChange = { updateVideo(video.copy(verticalGestures = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_swipe_to_seek),
                                                checked = video.horizontalSeek,
                                                onChange = { updateVideo(video.copy(horizontalSeek = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.ui_hold_for_temporary_speed_boost),
                                                checked = video.holdToBoost,
                                                onChange = { updateVideo(video.copy(holdToBoost = it)) },
                                            )
                                            SettingsDivider()
                                            SettingsItem(textResources.getString(R.string.ui_hold_speed), PlaybackSpeed.label(video.boostRate), { openPicker("boost") }, valueAtEnd = true)
                                        }
                                    }
                                    SettingsCategory.ABOUT -> {
                                        val context = LocalContext.current
                                        val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
                                        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                                            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                                            Text(stringResource(R.string.settings_version_line, version), style = MaterialTheme.typography.bodyMedium)
                                        }
                                        Row(Modifier.padding(horizontal = 20.dp)) {
                                            BrowserIconButton(onClick = { onOpenProject(UpdateRepository.github.releases) }) {
                                                Icon(painterResource(R.drawable.ic_github), stringResource(R.string.project_releases_link, "GitHub"))
                                            }
                                            BrowserIconButton(onClick = { onOpenProject(UpdateRepository.cnb.releases) }) {
                                                Icon(painterResource(R.drawable.ic_cnb), stringResource(R.string.project_releases_link, "CNB"))
                                            }
                                        }
                                        SettingsGroupCard {
                                            SettingsItem(textResources.getString(R.string.update_check),
                                                "", { showUpdate = true })
                                            SettingsDivider()
                                            SettingsToggle(
                                                title = textResources.getString(R.string.update_auto_check),
                                                checked = preferences.autoCheckUpdates,
                                                onChange = { onPreferencesChange(preferences.copy(autoCheckUpdates = it)) },
                                            )
                                        }
                                    }
                                    SettingsCategory.DOWNLOADS -> {
                                        DownloadSettingsSection(
                                            settings = downloadSettings,
                                            notificationsEnabled = downloadNotificationsEnabled,
                                            onNetworkChange = onDownloadNetworkChange,
                                            onNotificationsClick = onDownloadNotifications,
                                            onUseSystemDirectory = onUseSystemDownloadDirectory,
                                            onChooseDirectory = onChooseDownloadDirectory,
                                            onThreadCountChange = onDownloadThreadCountChange,
                                            onConcurrencyChange = onDownloadConcurrencyChange,
                                            onOpenSpeedPicker = { openPicker("downloadSpeed") },
                                            externalActions = externalDownloaderActions,
                                            onOpenExternalPicker = { openPicker("externalDownloader") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (picker == "downloadSpeed") {
        DownloadSpeedDialog(downloadSettings.speedLimitKib, onDownloadSpeedLimitChange) { picker = null }
    } else if (picker == "externalDownloader") {
        ExternalDownloaderDialog(downloadSettings, externalDownloaderActions) { picker = null }
    } else if (picker != null) {
        val owner = pickerGeneration
        val dismissPicker = { if (pickerGeneration == owner) picker = null }
        key(owner) {
            BrowserBottomSheet(onDismissRequest = dismissPicker) {
                val closePicker = browserSheetDismiss()
                Box(Modifier.fillMaxWidth().heightIn(max = 580.dp)) {
                    when (picker) {
                        "secureDns" -> SecureDnsPicker(preferences.secureDns,
                            { onPreferencesChange(preferences.copy(secureDns = it)) }, closePicker)
                        "secureDnsScope", "secureDnsDomains" -> SecureDnsScopePicker(preferences.secureDns,
                            { onPreferencesChange(preferences.copy(secureDns = it)) }, closePicker, editDomains = picker == "secureDnsDomains")
                        "search" -> SearchEngineSettings(currentSearchEngine, availableSearchEngines,
                            onSearchEngineChange, onAddCustomSearchEngine, onRemoveCustomSearchEngine,
                            currentImageSearchEngine, availableImageSearchEngines, onImageSearchEngineChange,
                            onAddCustomImageSearchEngine, onRemoveCustomImageSearchEngine, closePicker)
                        "home" -> HomepageSettings(currentHomepageMode, currentHomepage,
                            onHomepageModeChange, onHomepageChange, closePicker)
                        "suggestions" -> Column(Modifier.fillMaxWidth()) {
                            com.purebrowser.ui.shell.BrowserSheetHeader(
                                textResources.getString(R.string.omnibar_suggestions_title),
                                onBack = closePicker,
                            )
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                                SettingsGroupCard {
                                    SettingsToggle(
                                        title = textResources.getString(R.string.omnibar_suggestions_bookmarks),
                                        checked = preferences.bookmarkSuggestionsEnabled,
                                        onChange = { onPreferencesChange(preferences.copy(bookmarkSuggestionsEnabled = it)) },
                                    )
                                    SettingsDivider()
                                    SettingsToggle(
                                        title = textResources.getString(R.string.omnibar_suggestions_history),
                                        checked = preferences.historySuggestionsEnabled,
                                        onChange = { onPreferencesChange(preferences.copy(historySuggestionsEnabled = it)) },
                                    )
                                    SettingsDivider()
                                    SettingsToggle(
                                        title = textResources.getString(R.string.ui_online_search_suggestions),
                                        checked = preferences.searchSuggestionsEnabled,
                                        onChange = { onPreferencesChange(preferences.copy(searchSuggestionsEnabled = it)) },
                                    )
                                    SettingsDivider()
                                    SettingsToggle(
                                        title = textResources.getString(R.string.ui_private_search_suggestions),
                                        checked = preferences.privateSearchSuggestionsEnabled,
                                        onChange = { onPreferencesChange(preferences.copy(privateSearchSuggestionsEnabled = it)) },
                                    )
                                }
                            }
                        }
                        else -> {
                            val title = when (picker) {
                                "language" -> R.string.app_language
                                "toolbar" -> R.string.toolbar_position
                                "theme" -> R.string.ui_app_theme
                                "boost" -> R.string.ui_hold_speed
                                else -> R.string.ui_default_playback_speed
                            }
                            Column(Modifier.fillMaxWidth()) {
                                com.purebrowser.ui.shell.BrowserSheetHeader(textResources.getString(title), onBack = closePicker)
                                Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                                    SettingsGroupCard {
                                        Column(Modifier.selectableGroup()) {
                                            when (picker) {
                                                "language" -> APP_LANGUAGES.forEachIndexed { index, (tag, label) ->
                                                    if (index > 0) SettingsDivider()
                                                    SettingsRadioItem(textResources.getString(label), selected = languageTag == tag) {
                                                        closePicker()
                                                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                                                            localeManager?.applicationLocales = android.os.LocaleList.forLanguageTags(tag)
                                                        }
                                                    }
                                                }
                                                "toolbar" -> listOf(false to R.string.toolbar_top, true to R.string.toolbar_bottom).forEachIndexed { index, (bottom, label) ->
                                                    if (index > 0) SettingsDivider()
                                                    SettingsRadioItem(textResources.getString(label), selected = preferences.bottomAddressBar == bottom) {
                                                        onPreferencesChange(preferences.copy(bottomAddressBar = bottom)); closePicker()
                                                    }
                                                }
                                                "theme" -> ThemeMode.entries.forEachIndexed { index, mode ->
                                                    if (index > 0) SettingsDivider()
                                                    SettingsRadioItem(textResources.getString(mode.labelRes), selected = preferences.theme == mode) {
                                                        onPreferencesChange(preferences.copy(theme = mode))
                                                        closePicker()
                                                    }
                                                }
                                                else -> {
                                                    val boost = picker == "boost"
                                                    val choices = if (boost) PlaybackSpeed.BOOST_OPTIONS else PlaybackSpeed.OPTIONS
                                                    choices.forEachIndexed { index, speed ->
                                                        if (index > 0) SettingsDivider()
                                                        SettingsRadioItem(PlaybackSpeed.label(speed), selected = speed ==
                                                            (if (boost) preferences.video.boostRate else preferences.video.preferredSpeed)) {
                                                            updateVideo(if (boost) preferences.video.copy(boostRate = speed)
                                                                else preferences.video.copy(preferredSpeed = speed))
                                                            closePicker()
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

    }
    }
}

/**
 * The settings root, one entry per question a user can actually have.
 *
 * The categories are cut by intent, not by what shares an implementation: privacy holds what
 * changes how the browser behaves towards the user and the sites they visit, while extensions
 * holds the things the user installs and configures (filters, scripts, per-site rules) plus the
 * browsing-data controls. "Privacy and filtering" used to be one entry holding both, so it was
 * split; site settings had a second door in the menu, and browsing data had none in the menu
 * taxonomy this sheet shares.
 */
private enum class SettingsCategoryGroup(val titleRes: Int) {
    GENERAL(R.string.settings_general),
    PRIVACY(R.string.settings_privacy_security),
    CONTENT(R.string.settings_web_content),
    MEDIA(R.string.settings_media_downloads),
}

private enum class SettingsCategory(val titleRes: Int, val icon: Int, val group: SettingsCategoryGroup?) {
    APPEARANCE(R.string.settings_appearance_operation, R.drawable.ic_ui_palette, SettingsCategoryGroup.GENERAL),
    BROWSING(R.string.settings_search_language, R.drawable.ic_ui_search, SettingsCategoryGroup.GENERAL),
    DEFAULT_BROWSER(R.string.ui_default_browser, R.drawable.ic_ui_globe, SettingsCategoryGroup.GENERAL),
    PRIVACY(R.string.settings_privacy_data, R.drawable.ic_ui_shield, SettingsCategoryGroup.PRIVACY),
    PASSWORDS(R.string.password_manager, R.drawable.ic_ui_lock, SettingsCategoryGroup.PRIVACY),
    BACKUP(R.string.settings_backup_restore, R.drawable.ic_ui_share, SettingsCategoryGroup.PRIVACY),
    EXTENSIONS(R.string.ui_ad_filtering, R.drawable.ic_ui_shield, SettingsCategoryGroup.CONTENT),
    VIDEO(R.string.settings_media, R.drawable.ic_ui_media, SettingsCategoryGroup.MEDIA),
    DOWNLOADS(R.string.ui_download_settings, R.drawable.ic_ui_download, SettingsCategoryGroup.MEDIA),
    SCRIPTS(R.string.script_title, R.drawable.ic_ui_script, SettingsCategoryGroup.CONTENT),
    ABOUT(R.string.settings_about_updates, R.drawable.ic_ui_info, null),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadSettingsSection(
    settings: DownloadSettings,
    notificationsEnabled: Boolean,
    onNetworkChange: (Boolean) -> Unit,
    onNotificationsClick: () -> Unit,
    onUseSystemDirectory: () -> Unit,
    onChooseDirectory: () -> Unit,
    onThreadCountChange: (Int) -> Unit,
    onConcurrencyChange: (Int) -> Unit,
    onOpenSpeedPicker: () -> Unit,
    externalActions: ExternalDownloaderActions,
    onOpenExternalPicker: () -> Unit,
) {
    val textResources = localizedResources()
    val threadState = remember(settings.threadCount) {
        SliderState(
            value = settings.threadCount.toFloat(),
            steps = 14,
            trackRange = 1f..16f,
        )
    }
    val concurrencyState = remember(settings.maxConcurrentDownloads) {
        SliderState(
            value = settings.maxConcurrentDownloads.toFloat(),
            steps = 3,
            trackRange = 1f..5f,
        )
    }
    // Keep integer steps and accessibility actions while drawing a continuous track.
    val sliderColors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent)

    ExternalDownloaderSettingsSection(settings, externalActions, onOpenExternalPicker)

    SettingsGroupCard {
        SettingsToggle(
            title = textResources.getString(R.string.download_unmetered),
            checked = settings.unmeteredOnly,
            onChange = onNetworkChange,
        )
        SettingsDivider()
        SettingsItem(
            title = textResources.getString(R.string.download_notifications),
            subtitle = textResources.getString(
                if (notificationsEnabled) R.string.download_notifications_state_on
                else R.string.download_notifications_state_off,
            ),
            onClick = onNotificationsClick,
            valueAtEnd = true,
        )
    }

    SettingsGroupCard(
        title = textResources.getString(R.string.ui_save_location),
        modifier = Modifier.highlightSetting(textResources.getString(R.string.ui_save_location)).selectableGroup(),
    ) {
        SettingsRadioItem(
            title = textResources.getString(R.string.ui_system_downloads_folder),
            selected = settings.destinationMode == DownloadDestinationMode.SYSTEM_DOWNLOADS,
            onClick = onUseSystemDirectory,
        )
        SettingsDivider()
        SettingsRadioItem(
            title = settings.customDirectoryLabel?.takeIf { settings.customTreeUri != null }?.let {
                textResources.getString(R.string.download_custom_directory_name,
                    com.purebrowser.download.localizeDownloadDirectory(textResources, it))
            } ?: textResources.getString(R.string.ui_custom_folder),
            selected = settings.destinationMode == DownloadDestinationMode.CUSTOM_DIRECTORY,
            onClick = onChooseDirectory,
        )
    }

    SettingsGroupCard(
        modifier = Modifier.highlightSetting(textResources.getString(R.string.download_transfer_policy)),
        title = textResources.getString(R.string.download_transfer_policy),
    ) {
        val concurrencyLabel = stringResource(R.string.download_concurrent, concurrencyState.value.roundToInt())
        Column(Modifier.fillMaxWidth().highlightSetting(concurrencyLabel).padding(horizontal = 16.dp, vertical = 10.dp)) {
            com.purebrowser.ui.components.BrowserRowTitle(
                concurrencyLabel, LocalSettingHighlight.current == concurrencyLabel,
                MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurface,
            )
            Slider(
                state = concurrencyState,
                onValueChange = { concurrencyState.value = it },
                onValueChangeFinished = { onConcurrencyChange(concurrencyState.value.roundToInt()) },
                colors = sliderColors,
                modifier = Modifier.fillMaxWidth().browserFocusRing(CircleShape).semantics { contentDescription = concurrencyLabel },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1", style = MaterialTheme.typography.bodySmall)
                Text("5", style = MaterialTheme.typography.bodySmall)
            }
        }
        SettingsDivider()
        SettingsItem(
            title = textResources.getString(R.string.download_speed_limit),
            subtitle = speedLimitLabel(textResources, settings.speedLimitKib),
            onClick = onOpenSpeedPicker,
            valueAtEnd = true,
        )
        SettingsDivider()
        val segmentLabel = textResources.getString(R.string.ui_connections_818c76, threadState.value.roundToInt())
        Column(Modifier.fillMaxWidth().highlightSetting(segmentLabel).padding(horizontal = 16.dp, vertical = 10.dp)) {
            com.purebrowser.ui.components.BrowserRowTitle(
                segmentLabel, LocalSettingHighlight.current == segmentLabel,
                MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurface,
            )
            Slider(
                state = threadState,
                onValueChange = { threadState.value = it },
                onValueChangeFinished = {
                    onThreadCountChange(threadState.value.roundToInt())
                },
                colors = sliderColors,
                modifier = Modifier.fillMaxWidth().browserFocusRing(CircleShape).semantics {
                    contentDescription = segmentLabel
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1", style = MaterialTheme.typography.bodySmall)
                Text("16", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomepageSettings(
    currentMode: HomepageMode,
    current: String,
    onModeChange: (HomepageMode) -> Unit,
    onChange: (String) -> Boolean,
    onBack: () -> Unit,
) {
    val textResources = localizedResources()
    var showDialog by rememberSaveable { mutableStateOf(false) }

    SettingsPage(title = textResources.getString(R.string.cd_home), onBack = onBack) {
        SettingsGroupCard(title = textResources.getString(R.string.ui_homepage_style), modifier = Modifier.selectableGroup()) {
            SettingsRadioItem(
                title = textResources.getString(R.string.ui_shortcuts_homepage),
                selected = currentMode == HomepageMode.NAVIGATION,
                onClick = { onModeChange(HomepageMode.NAVIGATION) },
            )
            SettingsDivider()
            SettingsRadioItem(
                title = textResources.getString(R.string.ui_custom_url),
                selected = currentMode == HomepageMode.FIXED_URL,
                onClick = { onModeChange(HomepageMode.FIXED_URL) },
            )
            if (currentMode == HomepageMode.FIXED_URL) {
                SettingsDivider()
                SettingsItem(
                    title = textResources.getString(R.string.ui_edit_homepage_url),
                    subtitle = current,
                    onClick = { showDialog = true },
                )
            }
        }
    }

    if (showDialog) {
        TextInputDialog(
            title = textResources.getString(R.string.ui_set_homepage),
            label = textResources.getString(R.string.ui_homepage_url),
            initialValue = current,
            onConfirm = { newUrl ->
                if (onChange(newUrl)) {
                    showDialog = false
                }
            },
            onDismiss = { showDialog = false },
        )
    }
}

@Composable
private fun DownloadSpeedDialog(current: Int, onSave: (Int) -> Unit, onDismiss: () -> Unit) {
    val initiallyMb = current > 0 && current % 1024 == 0
    var mb by rememberSaveable { mutableStateOf(initiallyMb) }
    var input by rememberSaveable { mutableStateOf(if (initiallyMb) (current / 1024).toString() else current.toString()) }
    val factor = if (mb) 1024 else 1
    val max = com.purebrowser.download.MAX_SPEED_LIMIT_KIB / factor
    val amount = input.toIntOrNull()?.takeIf { it in 0..max }
    BrowserAlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.download_speed_limit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BrowserTextField(input, stringResource(R.string.download_speed_range, max), { input = it },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    errorMessage = if (input.isNotEmpty() && amount == null) stringResource(R.string.download_speed_range, max) else null)
                Column(Modifier.selectableGroup()) {
                    SettingsRadioItem("KB/s", selected = !mb) { mb = false }
                    SettingsRadioItem("MB/s", selected = mb) { mb = true }
                }
            }
        },
        confirmButton = { BrowserTextButton(enabled = amount != null, onClick = {
            amount?.let { onSave(it * factor); onDismiss() }
        }) { Text(stringResource(R.string.action_confirm)) } },
        dismissButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}

private fun speedLimitLabel(resources: android.content.res.Resources, limit: Int): String = when {
    limit == 0 -> resources.getString(R.string.download_speed_unlimited)
    limit % 1024 == 0 -> resources.getString(R.string.download_speed_value_mib, limit / 1024)
    else -> resources.getString(R.string.download_speed_value, limit)
}

private val SETTINGS_GROUPS = SettingsCategory.entries.groupBy { it.group }

private val APP_LANGUAGES = listOf(
    "" to R.string.ui_system_default, "zh-Hans" to R.string.app_language_simplified,
    "zh-Hant" to R.string.app_language_traditional, "en" to R.string.app_language_english,
)

private val SUGGESTION_SETTINGS = listOf(
    R.string.omnibar_suggestions_bookmarks, R.string.omnibar_suggestions_history,
    R.string.ui_online_search_suggestions, R.string.ui_private_search_suggestions,
)

private val SETTINGS_SEARCH = listOf(
    R.string.secure_dns_title to SettingsCategory.PRIVACY,
    R.string.secure_dns_enable to SettingsCategory.PRIVACY,
    R.string.secure_dns_provider to SettingsCategory.PRIVACY,
    R.string.secure_dns_scope to SettingsCategory.PRIVACY,
    R.string.secure_dns_domains to SettingsCategory.PRIVACY,
    R.string.ui_incognito_browsing to SettingsCategory.PRIVACY,
    R.string.background_playback to SettingsCategory.VIDEO,
    R.string.cd_home to SettingsCategory.APPEARANCE,
    R.string.ui_restore_pages_on_startup to SettingsCategory.APPEARANCE,
    R.string.ui_search_engine to SettingsCategory.BROWSING,
    R.string.context_search_image to SettingsCategory.BROWSING,
    R.string.omnibar_suggestions_title to SettingsCategory.BROWSING,
    *SUGGESTION_SETTINGS.map { it to SettingsCategory.BROWSING }.toTypedArray(),
    R.string.ui_default_browser to SettingsCategory.DEFAULT_BROWSER,
    R.string.ui_app_theme to SettingsCategory.APPEARANCE,
    R.string.app_language to SettingsCategory.BROWSING,
    R.string.block_third_party_cookies to SettingsCategory.PRIVACY,
    R.string.password_manager to SettingsCategory.PASSWORDS,
    R.string.browser_fullscreen to SettingsCategory.APPEARANCE,
    R.string.toolbar_position to SettingsCategory.APPEARANCE,
    R.string.fixed_top_bar to SettingsCategory.APPEARANCE,
    R.string.swipe_tab_switch to SettingsCategory.APPEARANCE,
    R.string.pull_to_refresh to SettingsCategory.APPEARANCE,
    R.string.site_settings to SettingsCategory.PRIVACY,
    R.string.ui_ad_filtering to SettingsCategory.EXTENSIONS,
    R.string.filter_subscriptions to SettingsCategory.EXTENSIONS,
    R.string.filter_user_rules to SettingsCategory.EXTENSIONS,
    R.string.script_title to SettingsCategory.SCRIPTS,
    R.string.translate_settings_title to SettingsCategory.BROWSING,
    R.string.menu_clear_data to SettingsCategory.PRIVACY,
    R.string.telemetry_toggle_title to SettingsCategory.PRIVACY,
    R.string.telemetry_details_title to SettingsCategory.PRIVACY,
    R.string.settings_export to SettingsCategory.BACKUP,
    R.string.settings_import to SettingsCategory.BACKUP,
    R.string.cloud_sync_title to SettingsCategory.BACKUP,
    R.string.external_downloader_title to SettingsCategory.DOWNLOADS,
    R.string.download_unmetered to SettingsCategory.DOWNLOADS,
    R.string.download_notifications to SettingsCategory.DOWNLOADS,
    R.string.ui_save_location to SettingsCategory.DOWNLOADS,
    R.string.download_transfer_policy to SettingsCategory.DOWNLOADS,
    R.string.settings_about_updates to SettingsCategory.ABOUT,
    R.string.download_concurrent to SettingsCategory.DOWNLOADS,
    R.string.download_speed_limit to SettingsCategory.DOWNLOADS,
    R.string.ui_connections_818c76 to SettingsCategory.DOWNLOADS,
    R.string.ui_brightness_and_volume_gestures to SettingsCategory.VIDEO,
    R.string.ui_swipe_to_seek to SettingsCategory.VIDEO,
    R.string.ui_enhanced_video_controls to SettingsCategory.VIDEO,
    R.string.ui_hold_for_temporary_speed_boost to SettingsCategory.VIDEO,
    R.string.ui_hold_speed to SettingsCategory.VIDEO,
    R.string.ui_default_playback_speed to SettingsCategory.VIDEO,
    R.string.update_check to SettingsCategory.ABOUT,
    R.string.update_auto_check to SettingsCategory.ABOUT,
)
