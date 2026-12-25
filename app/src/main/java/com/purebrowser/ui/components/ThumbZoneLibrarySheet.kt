package com.purebrowser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.LibrarySearchField
import com.purebrowser.ui.shell.SheetMaxWidth

internal val LibraryListReserve = 128.dp
private val PinnedActionMinHeight = 280.dp

/** Keep the lazy results bounded and the same search field mounted as the IME changes height. */
@Composable
internal fun LibrarySheetLayout(
    modifier: Modifier,
    controls: @Composable () -> Unit,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    BoxWithConstraints(modifier) {
        val controlsMaxHeight = maxHeight - minOf(LibraryListReserve, maxHeight / 2)
        Column(Modifier.fillMaxSize()) {
            // The 4dp pad inside the scroll viewport and the content box leaves the focus ring
            // (outer 2dp ring + 2dp gap) its clearance; the outer 12dp keeps controls at 16dp.
            Column(Modifier.fillMaxWidth().heightIn(max = controlsMaxHeight)
                .verticalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
                controls()
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 4.dp), content = content)
        }
    }
}

@Composable
fun ThumbZoneLibrarySheet(
    title: String,
    query: String,
    searchLabel: String,
    primaryActionText: String,
    onQueryChange: (String) -> Unit,
    onPrimaryAction: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    fullscreen: Boolean = false,
    sheetMaxWidth: Dp = SheetMaxWidth,
    primaryActionIconRes: Int = R.drawable.ic_ui_add,
    canExecutePrimaryAction: Boolean = true,
    isLoading: Boolean = false,
    errorText: String? = null,
    onRetry: (() -> Unit)? = null,
    isEmpty: Boolean = false,
    emptyText: String = "",
    filterBar: (@Composable () -> Unit)? = null,
    titleStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleLarge,
    headerActions: @Composable RowScope.() -> Unit = {},
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    val primaryAction: @Composable () -> Unit = {
        BrowserPrimaryButton(
            onClick = onPrimaryAction,
            enabled = canExecutePrimaryAction,
            shape = CircleShape,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp)
                .heightIn(min = 48.dp),
        ) {
            Icon(
                painter = painterResource(primaryActionIconRes),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(text = primaryActionText, style = MaterialTheme.typography.labelLarge)
        }
    }
    val body: @Composable () -> Unit = {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxWidth()
                .fillMaxHeight(if (fullscreen) 1f else 0.9f)
                .then(if (fullscreen) Modifier.sheetInsetsPadding() else Modifier)
                .padding(horizontal = 12.dp),
        ) {
            val pinAction = maxHeight >= PinnedActionMinHeight
            Column(Modifier.fillMaxSize()) {
                LibrarySheetLayout(Modifier.weight(1f).fillMaxWidth(), controls = {
                    BrowserSheetHeader(
                        title = title,
                        onBack = browserSheetDismiss(),
                        actions = headerActions,
                        titleStyle = titleStyle,
                    )
                    LibrarySearchField(
                        query = query,
                        label = searchLabel,
                        onQueryChange = onQueryChange,
                    )
                    filterBar?.invoke()
                    if (isLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                    }
                    if (!pinAction) primaryAction()
                }) {
                    when {
                        errorText != null -> Column(
                            modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = errorText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (onRetry != null) {
                                BrowserActionPill(
                                    text = stringResource(R.string.library_retry),
                                    iconRes = R.drawable.ic_ui_refresh,
                                    onClick = onRetry,
                                )
                            }
                        }

                        isEmpty && !isLoading -> Text(
                            text = emptyText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(24.dp),
                        )

                        else -> content()
                    }
                }
                if (pinAction) primaryAction()
            }
        }
    }
    if (fullscreen) BrowserFullscreenSheet(onDismissRequest = onDismiss, content = body)
    else BrowserBottomSheet(onDismissRequest = onDismiss, sheetMaxWidth = sheetMaxWidth) { body() }
}
