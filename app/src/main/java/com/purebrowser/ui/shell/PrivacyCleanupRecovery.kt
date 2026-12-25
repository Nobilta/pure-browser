package com.purebrowser.ui.shell

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.privacy.ClearDataRequest
import com.purebrowser.privacy.PrivacyMode

/**
 * Exit-cleanup failure surface. Every completed or failed retry starts a new [attempt], so the
 * scope chooser and the repair confirmation can never stay open while the latest failure has a
 * different text or action. Without that, a retry that fails again before the next frame would
 * leave the old sub-dialog covering the new reason (the [attempt] value changes even when the
 * observed barrier state stays FAILED).
 */
@Composable
internal fun PrivacyCleanupRecovery(
    recovery: PrivacyMode.Recovery?,
    attempt: Long,
    modernDeletion: Boolean,
    onRetry: () -> Unit,
    onRepairSites: () -> Unit,
    onReplaceScope: (ClearDataRequest) -> Unit,
    onExitBrowser: () -> Unit,
) {
    key(attempt) {
        var chooseScope by remember { mutableStateOf(false) }
        var confirmRepair by remember { mutableStateOf(false) }
        if (chooseScope) {
            var scope by remember { mutableStateOf(ClearDataRequest(emptySet())) }
            ClearBrowsingDataDialog(
                false, modernDeletion, false, scope, false,
                onSettingsChange = { selected, _ -> scope = selected },
                onClear = onReplaceScope,
                onDismiss = { chooseScope = false }, pendingExit = true,
            )
        } else if (confirmRepair) {
            BrowserConfirmDialog(
                title = stringResource(R.string.site_repair),
                message = stringResource(R.string.site_repair_confirm),
                confirmText = stringResource(R.string.site_repair), destructive = true,
                onConfirm = onRepairSites, onDismiss = { confirmRepair = false },
            )
        } else {
            BrowserAlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.privacy_cleanup_title)) },
                text = {
                    Text(
                        stringResource(
                            when (recovery) {
                                PrivacyMode.Recovery.SCOPE -> R.string.exit_scope_damaged
                                PrivacyMode.Recovery.SITES -> R.string.site_storage_unreadable
                                null -> R.string.privacy_cleanup_failed
                            },
                        ),
                    )
                },
                confirmButton = {
                    when (recovery) {
                        PrivacyMode.Recovery.SCOPE -> BrowserTextButton(onClick = { chooseScope = true }) {
                            Text(stringResource(R.string.choose_clear_scope))
                        }
                        PrivacyMode.Recovery.SITES -> BrowserTextButton(onClick = { confirmRepair = true }) {
                            Text(stringResource(R.string.site_repair))
                        }
                        null -> BrowserTextButton(onClick = onRetry) { Text(stringResource(R.string.ui_retry)) }
                    }
                },
                dismissButton = {
                    BrowserTextButton(onClick = onExitBrowser, destructive = true) {
                        Text(stringResource(R.string.ui_exit_browser))
                    }
                },
            )
        }
    }
}
