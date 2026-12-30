package com.purebrowser.ui.shell

import com.purebrowser.ui.components.LocalBrowserTextActionColor
import com.purebrowser.ui.components.BrowserTextButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.purebrowser.R
import com.purebrowser.ui.theme.BrowserColors

/** Material dialog layout with one platform owner for both entrance and exit. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrowserAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    buttonsInColumn: Boolean = false,
    scrollableContent: Boolean = false,
    scrollStackedActionsWhenCompact: Boolean = false,
) {
    val scrollContent = buttonsInColumn || scrollableContent
    val scrimAlpha = MaterialTheme.colorScheme.scrim.alpha
    BasicAlertDialog(onDismissRequest = onDismissRequest, modifier = modifier, properties = properties) {
        val view = LocalView.current
        LaunchedEffect(view, scrimAlpha) {
            (view.parent as? DialogWindowProvider)?.window?.apply {
                setDimAmount(scrimAlpha)
                setWindowAnimations(R.style.BrowserDialogAnimation)
            }
        }
        val fallbackFeedback = remember { SnackbarHostState() }
        val inheritedFeedback = LocalSnackbarHostState.current
        val feedback = inheritedFeedback ?: fallbackFeedback
        val feedbackOwner = rememberSnackbarWindow(visible = inheritedFeedback != null, hostState = feedback)
        val windows = if (inheritedFeedback != null) LocalSnackbarWindows.current else null
        CompositionLocalProvider(
            LocalSnackbarHostState provides feedback,
            LocalSnackbarWindows provides windows,
            LocalSnackbarWindowOwner provides feedbackOwner,
        ) {
            // Dialog windows can retain their full measured height while the IME overlays
            // them. Constrain the surface to the remaining space before measuring actions.
            Surface(
                modifier = Modifier.imePadding(),
                shape = AlertDialogDefaults.shape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 0.dp,
            ) {
                // Paddings, type scale and content colours mirror AlertDialogContent so a migrated
                // dialog is pixel-identical to the library's at rest.
                DialogColumn(buttonsInColumn && scrollStackedActionsWhenCompact) { scrollActions, actionsModifier ->
                    val dialogContent: @Composable ColumnScope.() -> Unit = {
                        icon?.let {
                            CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.iconContentColor) {
                                Box(Modifier.padding(bottom = 16.dp).align(Alignment.CenterHorizontally)) { it() }
                            }
                        }
                        title?.let {
                            CompositionLocalProvider(
                                LocalContentColor provides AlertDialogDefaults.titleContentColor,
                                LocalTextStyle provides MaterialTheme.typography.titleLarge,
                            ) {
                                Box(
                                    Modifier.padding(bottom = 16.dp)
                                        .align(if (icon == null) Alignment.Start else Alignment.CenterHorizontally),
                                ) { it() }
                            }
                        }
                        text?.let {
                            CompositionLocalProvider(
                                LocalContentColor provides AlertDialogDefaults.textContentColor,
                                LocalTextStyle provides MaterialTheme.typography.bodyMedium,
                            ) {
                                val textModifier = if (scrollContent) Modifier else Modifier.weight(1f, fill = false)
                                Box(textModifier.padding(bottom = 24.dp).align(Alignment.Start)) { it() }
                            }
                        }
                    }
                    if (scrollContent) {
                        // Keep the text field in the same composition as the IME changes height.
                        Column(
                            modifier = if (scrollActions) Modifier
                                else Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            content = dialogContent,
                        )
                    } else {
                        dialogContent()
                    }
                    // Feedback participates in measurement so it cannot cover dialog actions.
                    SwipeDismissSnackbarHost(feedback, Modifier.align(Alignment.CenterHorizontally))
                    if (buttonsInColumn) {
                        Column(
                            modifier = actionsModifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompositionLocalProvider(LocalBrowserTextActionColor provides BrowserColors.linkText) { confirmButton() }
                            dismissButton?.let { action ->
                                CompositionLocalProvider(LocalBrowserTextActionColor provides MaterialTheme.colorScheme.onSurfaceVariant) { action() }
                            }
                        }
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            dismissButton?.let { action ->
                                CompositionLocalProvider(LocalBrowserTextActionColor provides MaterialTheme.colorScheme.onSurfaceVariant) { action() }
                            }
                            CompositionLocalProvider(LocalBrowserTextActionColor provides BrowserColors.linkText) { confirmButton() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DialogColumn(
    adaptToActions: Boolean,
    content: @Composable ColumnScope.(scrollActions: Boolean, actionsModifier: Modifier) -> Unit,
) {
    val padding = 24.dp
    if (!adaptToActions) {
        Column(Modifier.padding(padding)) { content(false, Modifier) }
        return
    }
    BoxWithConstraints {
        // Measure the actual stack, including wrapped labels. If it would crowd out the
        // title and a labelled input, move scrolling to the whole dialog above the IME.
        val actionsHeight = remember { mutableIntStateOf(0) }
        val minHeight = with(LocalDensity.current) { (padding * 2 + 120.dp).roundToPx() }
        val scrollActions = constraints.maxHeight - actionsHeight.intValue < minHeight
        val scroll = if (scrollActions) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(scroll.padding(padding)) {
            content(scrollActions, Modifier.onSizeChanged { actionsHeight.intValue = it.height })
        }
    }
}

@Composable
internal fun BrowserConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissText: String = stringResource(R.string.action_cancel),
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    BrowserAlertDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        scrollableContent = true,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            BrowserTextButton(onClick = onConfirm, enabled = enabled, colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                contentColor = if (destructive) MaterialTheme.colorScheme.error else BrowserColors.linkText,
                disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )) {
                Text(confirmText)
            }
        },
        dismissButton = {
            BrowserTextButton(onClick = onDismiss, enabled = enabled) {
                Text(dismissText)
            }
        },
    )
}
