package com.purebrowser.ui.player

import androidx.compose.foundation.layout.FlowRow
import com.purebrowser.ui.components.browserRowSelectable
import com.purebrowser.ui.components.BrowserListItem
import com.purebrowser.ui.components.BrowserSecondaryButton
import androidx.compose.ui.draw.alpha
import com.purebrowser.ui.components.BrowserErrorMessage
import androidx.compose.foundation.layout.Box

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.purebrowser.R
import com.purebrowser.dlna.DlnaDevice
import com.purebrowser.media.MediaSniffer
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.localizedResources

/**
 * Two-step cast flow: pick the stream, then pick the renderer.
 *
 * Split in two because both lists can be long and both can be ambiguous — a page often
 * exposes several qualities of the same video, and a living room often has several renderers.
 * Collapsing them into one grid would multiply the two.
 *
 * Fullscreen playback passes [showMedia] false: the video it is already playing is the
 * stream, so only the renderer is left to choose.
 */
@Composable
fun CastSheet(
    candidates: List<MediaSniffer.Candidate>,
    devices: List<DlnaDevice>,
    isSearching: Boolean,
    onSearch: () -> Unit,
    onCast: (MediaSniffer.Candidate, DlnaDevice) -> Unit,
    onPlay: (MediaSniffer.Candidate) -> Unit,
    onDownload: (MediaSniffer.Candidate) -> Unit,
    onDismiss: () -> Unit,
    preferredCandidate: MediaSniffer.Candidate? = null,
    playingCandidateUrls: Set<String> = emptySet(),
    isCasting: Boolean = false,
    pendingDevice: DlnaDevice? = null,
    connectedDevice: DlnaDevice? = null,
    playback: com.purebrowser.dlna.AvTransport.PlaybackStatus? = null,
    statusUnavailable: Boolean = false,
    isControlling: Boolean = false,
    /** Advances on every device report; see RemotePlaybackControls. */
    playbackRevision: Long = 0,
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onStop: () -> Unit = {},
    onVolume: (Int) -> Unit = {},
    onSeek: (Long) -> Unit = {},
    onSkip: (Long) -> Unit = {},
    onRefreshStatus: () -> Unit = {},
    onDisconnect: () -> Unit = {},
    lastError: String? = null,
    embedded: Boolean = false,
    showMedia: Boolean = true,
) {
    val textResources = localizedResources()
    // A player often requests the same manifest more than once with a cache-busting or
    // rotating-auth query.  Those URLs must remain selectable (dropping the query can make
    // a cast fail), but identical labels make the picker look like it contains duplicates.
    // Annotate only the presentation copy and keep the original Candidate for casting.
    val displayLabels = remember(candidates) { duplicateAwareLabels(candidates, textResources) }
    var selected by remember { mutableStateOf(preferredCandidate ?: candidates.firstOrNull()) }
    var userSelected by remember { mutableStateOf(false) }

    // Candidates may arrive after the sheet opens, and the active player can change while it
    // remains open. Keep the default selection aligned with the latest detected stream while
    // preserving an explicit user choice when it is still present.
    LaunchedEffect(preferredCandidate?.url, candidates) {
        val selectedStillExists = selected?.url?.let { url -> candidates.any { it.url == url } } == true
        if (!selectedStillExists) userSelected = false
        if (!userSelected || !selectedStillExists) {
            selected = preferredCandidate ?: candidates.firstOrNull()
        }
    }

    CastContainer(embedded, onDismiss) {
        // Keep both sections in one lazy list. Two sibling LazyColumns inside a sheet
        // compete for the same bounded height: the first can consume the entire viewport,
        // making renderer devices unreachable. A single list gives every item one scroll
        // position and behaves consistently on short phones and landscape screens.
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
        ) {
            item {
                if (connectedDevice != null) RemotePlaybackControls(connectedDevice, playback, statusUnavailable,
                    isCasting || isControlling, onPause, onResume, onStop, onVolume, onSeek, onSkip, onRefreshStatus,
                    onDisconnect, playbackRevision)
                if (isCasting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(textResources.getString(R.string.cast_sending, pendingDevice?.displayName(textResources).orEmpty()),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                } else if (connectedDevice != null && playback == null && !statusUnavailable) {
                    Text(textResources.getString(R.string.cast_request_accepted, connectedDevice.displayName(textResources)),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                lastError?.let { BrowserErrorMessage(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.cast_pick_device),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (isSearching) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp))
                    } else {
                        BrowserSecondaryButton(onClick = onSearch) {
                            Text(stringResource(R.string.cast_search_again))
                        }
                    }
                }
            }

            if (devices.isEmpty() && !isSearching) {
                item {
                    Text(
                        text = stringResource(R.string.cast_no_devices),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            items(devices, key = { it.controlUrl }) { device ->
                DeviceRow(
                    device = device,
                    // A stream with no selection cannot be cast; the row stays visible
                    // but inert rather than vanishing.
                    enabled = selected != null && !isCasting && !isControlling,
                    onClick = { selected?.let { onCast(it, device) } },
                )
            }

            if (showMedia) {
                item {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    SectionHeader(stringResource(R.string.cast_pick_media))
                }

                items(candidates, key = { it.url }) { candidate ->
                    MediaRow(
                        candidate = candidate,
                        displayLabel = displayLabels[candidate.url] ?: candidate.displayLabel(textResources),
                        isSelected = candidate.url == selected?.url,
                        enabled = !isCasting && !isControlling,
                        isPlaying = candidate.url in playingCandidateUrls,
                        onClick = {
                            if (!isCasting) {
                                selected = candidate
                                userSelected = true
                            }
                        },
                        onPlay = { onPlay(candidate) },
                        onDownload = { onDownload(candidate) },
                    )
                }
            }
        }
    }
}

/** Fullscreen playback supplies its own anchored surface and never opens a dialog. */
@Composable
private fun CastContainer(embedded: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    if (embedded) content() else BrowserBottomSheet(onDismissRequest = onDismiss) {
        BrowserSheetHeader(stringResource(R.string.menu_cast), onBack = browserSheetDismiss())
        Box(Modifier.weight(1f, fill = false)) { content() }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun MediaRow(
    candidate: MediaSniffer.Candidate,
    displayLabel: String,
    isSelected: Boolean,
    enabled: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().browserRowSelectable(isSelected, enabled, Role.RadioButton, onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.RadioButton(selected = isSelected, onClick = null, enabled = enabled,
                modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f).alpha(if (enabled) 1f else 0.38f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(displayLabel, style = MaterialTheme.typography.bodyMedium)
                if (isPlaying) Text(stringResource(R.string.cast_playing), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(candidate.url.toUri().host.orEmpty(), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(start = 52.dp, end = 16.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BrowserSecondaryButton(onClick = onPlay, enabled = enabled, modifier = Modifier.testTag("cast_play")) {
                Text(stringResource(R.string.cast_play))
            }
            BrowserSecondaryButton(onClick = onDownload, enabled = enabled, modifier = Modifier.testTag("cast_download")) {
                Text(stringResource(R.string.download_confirm_action))
            }
        }
    }
}

/**
 * Adds a stable, human-readable variant suffix when two URLs would otherwise render with
 * the same basename.  The map is keyed by the full URL so signed/query-bearing candidates
 * remain distinct and can still be opened, downloaded or cast independently.
 */
private fun duplicateAwareLabels(
    candidates: List<MediaSniffer.Candidate>,
    textResources: Resources,
): Map<String, String> {
    val counts = candidates.groupingBy { it.label }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return candidates.associate { candidate ->
        val count = counts[candidate.label] ?: 1
        val index = (seen[candidate.label] ?: 0) + 1
        seen[candidate.label] = index
        candidate.url to if (count > 1) {
            textResources.getString(R.string.ui_variant, candidate.displayLabel(textResources), index)
        } else {
            candidate.displayLabel(textResources)
        }
    }
}

@Composable
private fun DeviceRow(
    device: DlnaDevice,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    BrowserListItem(title = device.displayName(localizedResources()), onClick = onClick,
        enabled = enabled, iconRes = R.drawable.ic_ui_monitor)

}
