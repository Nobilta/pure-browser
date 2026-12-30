package com.purebrowser.ui.shell

import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.PageFailure
import com.purebrowser.core.PageFailureKind
import com.purebrowser.ui.components.BrowserGroupDivider
import com.purebrowser.ui.components.BrowserActionPill
import com.purebrowser.ui.theme.BrowserColors

/**
 * The page could not load: centred directly on the pure-white/deep-navy canvas without an outer
 * box wrapper. The failure's URL and details share a recessed diagnostic block, the primary action is
 * retry, and the two secondary actions share identical capsule geometry.
 */
@Composable
fun PageRecovery(failure: PageFailure, onRetry: () -> Unit, onHome: () -> Unit, onSite: (() -> Unit)?) {
    val recoveryTitle = stringResource(if (failure.kind == PageFailureKind.RENDERER) R.string.recovery_crash else R.string.recovery_network)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics { paneTitle = recoveryTitle }
            .testTag("page_recovery")
            .background(MaterialTheme.colorScheme.surface)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 400.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ui_warning),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = stringResource(if (failure.kind == PageFailureKind.RENDERER) R.string.recovery_crash else R.string.recovery_network),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                text = stringResource(R.string.recovery_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
            Surface(
                modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                shape = MaterialTheme.shapes.small,
                color = BrowserColors.recessedWell,
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val diagnosticStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    Text(failure.url, style = diagnosticStyle, color = MaterialTheme.colorScheme.onSurface)
                    if (failure.details.isNotBlank()) {
                        BrowserGroupDivider(inset = 0.dp)
                        Text(failure.details, style = diagnosticStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            BrowserPrimaryButton(
                onClick = onRetry,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().padding(top = 20.dp).heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.recovery_retry))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BrowserActionPill(
                    text = stringResource(R.string.recovery_home),
                    iconRes = R.drawable.ic_ui_home,
                    onClick = onHome,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                if (onSite != null) BrowserActionPill(
                    text = stringResource(R.string.site_settings),
                    iconRes = R.drawable.ic_ui_settings,
                    onClick = onSite,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

/**
 * Consent for a page's hand-off to another app.
 *
 * [appLabel] is the resolved application name; when it is null the prompt falls back to the
 * raw scheme, which is the only honest description of an unknown or ambiguous target.
 */
@Composable
fun ExternalAppDialog(
    origin: String?,
    appLabel: String?,
    scheme: String,
    privateSession: Boolean,
    onAnswer: (Boolean, Boolean) -> Unit,
) {
    var rememberChoice by remember(origin, scheme) { mutableStateOf(false) }
    BrowserAlertDialog(onDismissRequest = { onAnswer(false, false) },
        title = { Text(if (appLabel != null) stringResource(R.string.external_title_app, appLabel) else stringResource(R.string.external_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) {
            if (origin == null) {
                Text(scheme + ":")
                return@Column
            }
            Text(if (appLabel != null) stringResource(R.string.external_message_app, origin) else stringResource(R.string.external_message, origin, scheme))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).browserRowToggleable(rememberChoice, role = Role.Checkbox) { rememberChoice = it },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(rememberChoice, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (privateSession) R.string.site_remember_private else R.string.site_remember))
            }
        } },
        confirmButton = { BrowserTextButton(onClick = { onAnswer(true, rememberChoice) }) { Text(stringResource(R.string.site_allow)) } },
        dismissButton = { BrowserTextButton(onClick = { onAnswer(false, rememberChoice) }) {
            Text(stringResource(if (origin == null) R.string.action_cancel else R.string.site_block))
        } })
}

/**
 * Whether to stop asking about a website's automatic downloads.
 *
 * [onAnswer] receives true for "block". Dismissing the dialog answers "not now", so a scrim tap or
 * Back never writes a block.
 */
@Composable
fun DownloadBlockDialog(origin: String, privateSession: Boolean, onAnswer: (block: Boolean) -> Unit) {
    BrowserAlertDialog(onDismissRequest = { onAnswer(false) },
        title = { Text(stringResource(R.string.download_block_title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) {
            Text(origin)
            Text(stringResource(if (privateSession) R.string.download_dont_ask_again_private else R.string.download_dont_ask_again))
        } },
        confirmButton = { BrowserTextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.site_block)) } },
        dismissButton = { BrowserTextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.download_block_not_now)) } })
}

data class BackHistoryEntry(val offset: Int, val title: String, val url: String)
@Composable
fun BackHistoryDialog(entries: List<BackHistoryEntry>, onSelect: (Int) -> Unit, onExitSite: () -> Unit, onDismiss: () -> Unit) {
    BrowserAlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.back_history)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) {
            entries.forEach { entry ->
                BrowserTextButton(onClick = { onSelect(entry.offset) }, modifier = Modifier.fillMaxWidth()) {
                    Text(entry.title.ifBlank { entry.url }, maxLines = 2)
                }
            }
            if (entries.isEmpty()) Text(stringResource(R.string.back_history_empty))
        } },
        confirmButton = { BrowserTextButton(onClick = onExitSite) { Text(stringResource(R.string.exit_current_site)) } },
        dismissButton = { BrowserTextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}

/** A failed isolated page never exposes a shared-profile WebView. */
@Composable
internal fun PrivateProfileRecovery(onRetry: () -> Unit, onLeave: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()).padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.incognito_profile_unavailable), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.incognito_profile_unavailable_help))
            BrowserPrimaryButton(onClick = onRetry) { Text(stringResource(R.string.recovery_retry)) }
            com.purebrowser.ui.components.BrowserSecondaryButton(onClick = onLeave) {
                Text(stringResource(R.string.incognito_leave))
            }
        }
    }
}
