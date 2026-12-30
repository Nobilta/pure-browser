package com.purebrowser.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.download.DownloadSettings
import com.purebrowser.download.ExternalAppCandidate
import com.purebrowser.download.ExternalDownloaderMode
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.shell.BrowserAlertDialog
import com.purebrowser.ui.shell.localizedResources
import kotlinx.coroutines.CancellationException

/** State and callbacks for the external downloader block in download settings. */
data class ExternalDownloaderActions(
    val loadCandidates: suspend () -> List<ExternalAppCandidate> = { emptyList() },
    val onModeChange: (ExternalDownloaderMode) -> Unit = {},
    val onTargetSelect: (ExternalAppCandidate) -> Unit = {},
    val onPassCookiesChange: (Boolean) -> Unit = {},
)

@Composable
internal fun ExternalDownloaderSettingsSection(
    settings: DownloadSettings,
    actions: ExternalDownloaderActions,
    onOpenPicker: () -> Unit,
) {
    val textResources = localizedResources()

    val title = textResources.getString(R.string.external_downloader_title)
    SettingsGroupCard(title = title, modifier = Modifier.highlightSetting(title).selectableGroup()) {
        SettingsRadioItem(
            title = textResources.getString(R.string.external_mode_internal),
            selected = settings.externalMode == ExternalDownloaderMode.INTERNAL,
            onClick = { actions.onModeChange(ExternalDownloaderMode.INTERNAL) },
        )
        SettingsDivider()
        SettingsRadioItem(
            title = textResources.getString(R.string.external_mode_chooser),
            selected = settings.externalMode == ExternalDownloaderMode.CHOOSER,
            onClick = { actions.onModeChange(ExternalDownloaderMode.CHOOSER) },
        )
        SettingsDivider()
        SettingsRadioItem(
            title = textResources.getString(R.string.external_mode_specific),
            selected = settings.externalMode == ExternalDownloaderMode.SPECIFIC_APP,
            onClick = {
                actions.onModeChange(ExternalDownloaderMode.SPECIFIC_APP)
                if (settings.externalPackageName.isBlank()) onOpenPicker()
            },
        )
        if (settings.externalMode == ExternalDownloaderMode.SPECIFIC_APP) {
            SettingsDivider()
            val targetLabel = settings.externalAppLabel.ifBlank {
                settings.externalPackageName.ifBlank { textResources.getString(R.string.external_target_not_selected) }
            }
            SettingsItem(
                title = textResources.getString(R.string.external_target_app_title),
                subtitle = targetLabel,
                onClick = onOpenPicker,
                valueAtEnd = true,
                valueMaxLines = 1,
            )
        }
        if (settings.externalMode == ExternalDownloaderMode.SPECIFIC_APP && settings.externalPackageName.isNotBlank()) {
            SettingsDivider()
            SettingsToggle(
                title = textResources.getString(R.string.external_pass_cookies_title),
                summary = textResources.getString(R.string.external_pass_cookies_summary),
                checked = settings.externalPassCookies,
                onChange = actions.onPassCookiesChange,
            )
        }
    }

}

@Composable
internal fun ExternalDownloaderDialog(
    settings: DownloadSettings,
    actions: ExternalDownloaderActions,
    onDismiss: () -> Unit,
) {
    val textResources = localizedResources()
    // Each opening owns its query. Recreating the window reloads the installed apps as well.
    val query by produceState<Result<List<ExternalAppCandidate>>?>(null) {
        value = try {
            Result.success(actions.loadCandidates())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
    BrowserAlertDialog(
        onDismissRequest = onDismiss,
        scrollableContent = true,
        title = { Text(textResources.getString(R.string.external_target_app_title)) },
        text = {
            val candidates = query?.getOrNull()
            when {
                query == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                candidates.isNullOrEmpty() -> Text(
                    textResources.getString(if (candidates == null) R.string.library_load_failed
                        else R.string.external_downloader_none_found),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Column(Modifier.fillMaxWidth().selectableGroup()) {
                    candidates.forEach { candidate ->
                        SettingsRadioItem(
                            title = candidate.displayLabel,
                            subtitle = candidate.packageName,
                            selected = settings.externalPackageName == candidate.packageName,
                            onClick = { actions.onTargetSelect(candidate); onDismiss() },
                        )
                    }
                }
            }
        },
        confirmButton = {
            BrowserTextButton(onClick = onDismiss) { Text(textResources.getString(R.string.action_cancel)) }
        },
    )
}
