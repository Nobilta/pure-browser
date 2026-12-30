package com.purebrowser.ui.download

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import com.purebrowser.download.DownloadDestination
import com.purebrowser.download.DownloadRequestCoordinator
import com.purebrowser.download.DownloadSettings
import com.purebrowser.ui.shell.DownloadBlockDialog

/** State for the download confirmation overlays rendered above the browser shell. */
data class DownloadOverlayState(
    val settings: DownloadSettings,
    val blockPromptOrigin: String? = null,
    val isIncognito: Boolean = false,
)

/** Grouped callbacks so callers pass one action bundle rather than loose lambdas. */
data class DownloadOverlayActions(
    val onConfirmInternal: (retryResponse: Boolean, filename: String, destination: DownloadDestination?) -> Unit,
    val onExternalDownload: (filename: String, useSystemChooser: Boolean) -> Unit,
    val onCancelPending: () -> Unit,
    val onBlockAnswer: (origin: String, block: Boolean) -> Unit,
)

@Composable
fun DownloadOverlays(
    downloadRequests: DownloadRequestCoordinator,
    state: DownloadOverlayState,
    actions: DownloadOverlayActions,
) {
    downloadRequests.pending.collectAsState().value?.let { confirmation ->
        // An external fallback updates the confirmation but retains this dialog's edits and grant.
        key(confirmation.directory) {
            val cancel: () -> Unit = {
                if (downloadRequests.pending.value === confirmation) actions.onCancelPending()
            }
            if (confirmation.isDuplicate) {
                DownloadAgainDialog(
                    onConfirm = {
                        if (downloadRequests.pending.value === confirmation) {
                            actions.onConfirmInternal(
                                confirmation.request.response?.unavailable?.value != null,
                                confirmation.request.filename,
                                null,
                            )
                        }
                    },
                    onCancel = cancel,
                )
            } else {
                DownloadConfirmDialog(
                    request = confirmation.request,
                    isNewCopy = confirmation.isNewCopy,
                    directory = confirmation.directory,
                    settings = state.settings,
                    externalUnavailable = confirmation.externalUnavailable,
                    onConfirm = { retryResponse, filename, destination ->
                        if (downloadRequests.pending.value === confirmation) {
                            actions.onConfirmInternal(retryResponse, filename, destination)
                        }
                    },
                    onCancel = cancel,
                    onExternalDownload = { filename, useSystemChooser ->
                        if (downloadRequests.pending.value === confirmation) {
                            actions.onExternalDownload(filename, useSystemChooser)
                        }
                    },
                )
            }
        }
    }
    state.blockPromptOrigin?.let { origin ->
        DownloadBlockDialog(origin, state.isIncognito) { block ->
            actions.onBlockAnswer(origin, block)
        }
    }
}
