package com.purebrowser.media

import com.purebrowser.ui.components.BrowserIconButton
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import com.purebrowser.ui.components.browserRowSelectable
import com.purebrowser.ui.components.browserRowToggleable
import com.purebrowser.ui.components.BrowserSwitch
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.core.PlaybackSpeed
import com.purebrowser.core.VideoFit
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.theme.BrowserColors

internal enum class PlayerMenu { SPEED, CAST, VIDEO }

internal data class PlayerControlsState(
    val visible: Boolean,
    val locked: Boolean,
    val title: String,
    val playing: Boolean,
    val hasVideo: Boolean,
    val canSeek: Boolean,
    val progress: Float,
    val position: String,
    val rate: Float,
    val canCast: Boolean,
    val menu: PlayerMenu?,
    val mirror: Boolean,
    val fit: VideoFit,
    val hud: String?,
    val buffering: Boolean,
    val networkSpeed: String?,
    val statusTime: String,
    val statusBattery: Int?,
    val statusCharging: Boolean,
)

/** Clock and battery read below [LOW_BATTERY_PERCENT]; charging is never an alert. */
private const val LOW_BATTERY_PERCENT = 20
private const val PLAYER_TOP_SCRIM_ALPHA = .7f

/** Everything, including the anchored menus, is drawn in the video's existing window. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerControls(
    state: PlayerControlsState,
    onPlayPause: () -> Unit,
    onSeek: (Float) -> Unit,
    onSeekFinished: () -> Unit,
    onLock: () -> Unit,
    onExit: () -> Unit,
    onRotate: () -> Unit,
    onPictureInPicture: (() -> Unit)?,
    onMenu: (PlayerMenu?) -> Unit,
    onSpeedPreview: (Float) -> Unit,
    onSpeed: (Float) -> Unit,
    onMirror: () -> Unit,
    onFit: (VideoFit) -> Unit,
    gesturePreferences: com.purebrowser.data.VideoPreferences,
    gestureGuideVisible: Boolean,
    onDismissGestureGuide: () -> Unit,
    backgroundPlayback: Boolean,
    onBackgroundPlaybackChange: (Boolean) -> Unit,
    onKeyboardFocusChange: (Boolean) -> Unit = {},
    castContent: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    var barHeight by remember { mutableIntStateOf(0) }
    var controlsFocused by remember { mutableStateOf(false) }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(controlsFocused, keyboard) { onKeyboardFocusChange(controlsFocused && keyboard) }
    BoxWithConstraints(Modifier.fillMaxSize().onFocusChanged { controlsFocused = it.hasFocus }.focusGroup().semantics { testTagsAsResourceId = true }) {
        if (gestureGuideVisible && (gesturePreferences.verticalGestures ||
                (gesturePreferences.horizontalSeek && state.canSeek) || gesturePreferences.holdToBoost)) {
            PlayerGestureGuide(
                vertical = gesturePreferences.verticalGestures,
                seek = gesturePreferences.horizontalSeek && state.canSeek,
                boost = gesturePreferences.holdToBoost,
                onDismiss = onDismissGestureGuide,
            )
            return@BoxWithConstraints
        }
        val viewportHeight = maxHeight
        val compactBar = maxWidth < 400.dp * density.fontScale
        val topBarVisible = state.visible && !state.locked
        AnimatedVisibility(
            visible = topBarVisible,
            enter = fadeIn(animationSpec = BrowserMotion.chromeFade()) +
                slideInVertically(animationSpec = BrowserMotion.chromeSpatial()) { -it },
            exit = fadeOut(animationSpec = BrowserMotion.chromeFade()) +
                slideOutVertically(animationSpec = BrowserMotion.chromeSpatial()) { -it },
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            val iconCount = 3 + (if (onPictureInPicture != null) 1 else 0)
            val textWidth = maxWidth - 16.dp - 48.dp * iconCount
            val showStatus = maxWidth - 64.dp >= 280.dp * density.fontScale
            val compact = textWidth < (if (showStatus) 280.dp else 180.dp) * density.fontScale
            val actions: @Composable RowScope.() -> Unit = {
                onPictureInPicture?.let {
                    PlayerIcon(R.drawable.ic_ui_pip, stringResource(R.string.picture_in_picture), it)
                }
                PlayerIcon(R.drawable.ic_ui_rotate, stringResource(R.string.ui_rotate_screen), onRotate)
                PlayerIcon(
                    R.drawable.ic_ui_more, stringResource(R.string.player_video_menu),
                    onClick = { onMenu(if (state.menu == PlayerMenu.VIDEO) null else PlayerMenu.VIDEO) },
                    active = state.menu == PlayerMenu.VIDEO,
                )
            }
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = PLAYER_TOP_SCRIM_ALPHA), Color.Transparent)))
                    .padding(start = 8.dp, top = 8.dp, end = 8.dp, bottom = 24.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (showStatus) PlayerStatusStrip(
                        state.statusTime, state.statusBattery, state.statusCharging,
                        Modifier.padding(start = 4.dp, end = 8.dp),
                    )
                    PlayerIcon(R.drawable.ic_ui_back, stringResource(R.string.ui_exit_fullscreen), onExit)
                    Text(state.title, Modifier.weight(1f).padding(horizontal = 8.dp).testTag("player_title"),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    if (!compact) actions()
                }
                if (compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically, content = actions)
            }
        }

        // Feedback and buffering share the centre: dark cinema capsules avoid glaring white flashes.
        Column(
            Modifier.align(Alignment.Center).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AnimatedVisibility(
                visible = state.buffering,
                enter = fadeIn(animationSpec = BrowserMotion.chromeFade()),
                exit = fadeOut(animationSpec = BrowserMotion.chromeFade()),
            ) {
                val label = stringResource(R.string.ui_player_buffering)
                Row(
                    Modifier.testTag("player_buffering")
                        .background(colors.surfaceContainerLow, MaterialTheme.shapes.large)
                        .border(1.dp, BrowserColors.cardBorder, MaterialTheme.shapes.large)
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                        .semantics(mergeDescendants = true) {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = label
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp,
                        color = colors.primary)
                    Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                    // The rate changes twice a second; announcing it would flood TalkBack.
                    state.networkSpeed?.let { speed ->
                        Text(stringResource(R.string.ui_player_network_speed, speed),
                            Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant)
                    }
                }
            }
            // A gesture message leaves the same way the buffering pill does, keeping its text while
            // it fades instead of blanking the surface first.
            var lastHud by remember { mutableStateOf(state.hud) }
            if (state.hud != null) lastHud = state.hud
            AnimatedVisibility(
                visible = state.hud != null,
                enter = fadeIn(animationSpec = BrowserMotion.chromeFade()),
                exit = fadeOut(animationSpec = BrowserMotion.chromeFade()),
            ) {
                lastHud?.let { message ->
                    // Feedback must stay touch-transparent so consecutive gestures reach the video.
                    Box(
                        Modifier
                            .background(colors.surfaceContainerLow, MaterialTheme.shapes.large)
                            .border(1.dp, BrowserColors.cardBorder, MaterialTheme.shapes.large)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(message, Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                            style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                    }
                }
            }
        }

        // The first outside tap only dismisses the menu; it cannot pause or seek the video.
        if (state.menu != null) {
            Box(Modifier.matchParentSize().clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClick = { onMenu(null) },
            ).clearAndSetSemantics { })
        }

        // The bar leaves towards the edge it sits on, the way the player's chrome does.
        AnimatedVisibility(
            visible = topBarVisible,
            enter = fadeIn(animationSpec = BrowserMotion.chromeFade()) +
                slideInVertically(animationSpec = BrowserMotion.chromeSpatial()) { it },
            exit = fadeOut(animationSpec = BrowserMotion.chromeFade()) +
                slideOutVertically(animationSpec = BrowserMotion.chromeSpatial()) { it },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // The panel keeps its last page composed while it leaves.
                var lastMenu by remember { mutableStateOf(state.menu) }
                if (state.menu != null) lastMenu = state.menu
                AnimatedVisibility(
                    visible = state.menu != null,
                    modifier = Modifier.weight(1f, fill = false),
                    enter = fadeIn(animationSpec = BrowserMotion.localArrive()) +
                        scaleIn(animationSpec = BrowserMotion.localArrive(),
                            transformOrigin = TransformOrigin(1f, 1f), initialScale = BrowserMotion.LOCAL_SCALE),
                    exit = fadeOut(animationSpec = BrowserMotion.localDepart()) +
                        scaleOut(animationSpec = BrowserMotion.localDepart(),
                            transformOrigin = TransformOrigin(1f, 1f), targetScale = BrowserMotion.LOCAL_SCALE),
                ) {
                lastMenu?.let { menu ->
                    val bar = with(density) { barHeight.toDp() }
                    val available = (viewportHeight - bar - 44.dp).coerceAtLeast(48.dp)
                    val popupWidth = if (menu == PlayerMenu.SPEED) 288.dp else 336.dp
                    val popupHeight = minOf(360.dp, available)
                    val heading = stringResource(when (menu) {
                        PlayerMenu.SPEED -> R.string.playback_speed_title
                        PlayerMenu.CAST -> R.string.cd_cast
                        PlayerMenu.VIDEO -> R.string.player_video_menu
                    })
                    Surface(
                        Modifier.widthIn(max = popupWidth).fillMaxWidth()
                            .heightIn(max = popupHeight)
                            .testTag(when (menu) {
                                PlayerMenu.SPEED -> "player_speed_menu"
                                PlayerMenu.CAST -> "player_cast_menu"
                                PlayerMenu.VIDEO -> "player_video_menu"
                            })
                            .semantics { paneTitle = heading },
                        shape = MaterialTheme.shapes.large,
                        color = colors.surfaceContainerLow,
                        contentColor = colors.onSurface,
                        border = BorderStroke(1.dp, BrowserColors.cardBorder),
                        shadowElevation = 3.dp,
                    ) {
                        Column {
                            // The cast picker labels itself and an outside tap dismisses it, so it
                            // keeps no title row, divider or close button.
                            if (menu != PlayerMenu.CAST) {
                                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp, top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(heading, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                    PlayerIcon(R.drawable.ic_ui_close, stringResource(R.string.ui_close), { onMenu(null) })
                                }
                                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                            }
                            when (menu) {
                                PlayerMenu.SPEED -> SpeedPanel(state.rate, onSpeedPreview, onSpeed)
                                PlayerMenu.CAST -> Box(Modifier.padding(top = 8.dp)) { castContent() }
                                PlayerMenu.VIDEO -> VideoPanel(state.mirror, state.fit, onMirror, onFit,
                                    backgroundPlayback, onBackgroundPlaybackChange)
                            }
                        }
                    }
                }
                }
                // Blank parts of the bar stay touch-transparent for native video gestures.
                Box(
                    Modifier.fillMaxWidth().onSizeChanged { barHeight = it.height }
                        .testTag("player_control_bar")
                        .clip(MaterialTheme.shapes.extraLarge)
                        .background(colors.surfaceContainer)
                        .border(1.dp, BrowserColors.cardBorder, MaterialTheme.shapes.extraLarge),
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val seekLabel = stringResource(R.string.ui_video_progress)
                        Slider(value = state.progress, onValueChange = onSeek,
                            onValueChangeFinished = onSeekFinished, enabled = state.canSeek,
                            modifier = Modifier.fillMaxWidth().height(48.dp).browserFocusRing(CircleShape, state.canSeek)
                                .semantics { contentDescription = seekLabel })
                        if (compactBar) Text(state.position, Modifier.fillMaxWidth().testTag("player_position"),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val playLabel = stringResource(if (state.playing) R.string.ui_pause_video else R.string.ui_play_video)
                            BrowserIconButton(onClick = onPlayPause, enabled = state.hasVideo, modifier = Modifier.size(48.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = colors.primary, contentColor = colors.onPrimary,
                                    disabledContainerColor = colors.primary, disabledContentColor = colors.onPrimary.copy(alpha = 0.38f))) {
                                // Playing and paused are one button in two states, so the glyph
                                // replaces itself instead of flipping over a single frame.
                                AnimatedContent(
                                    targetState = state.playing,
                                    transitionSpec = {
                                        fadeIn(BrowserMotion.chromeFade()) togetherWith
                                            fadeOut(BrowserMotion.chromeFade())
                                    },
                                    label = "playerPlayPause",
                                ) { playing ->
                                    Icon(painterResource(if (playing) R.drawable.ic_ui_pause else R.drawable.ic_ui_play), playLabel,
                                        Modifier.size(24.dp))
                                }
                            }
                            if (compactBar) Spacer(Modifier.weight(1f))
                            else Text(state.position, Modifier.weight(1f).testTag("player_position"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = colors.onSurfaceVariant)
                            val speedLabel = PlaybackSpeed.label(state.rate)
                            val speedDescription = stringResource(R.string.ui_playback_speed, speedLabel)
                            FilledTonalButton(
                                onClick = { onMenu(if (state.menu == PlayerMenu.SPEED) null else PlayerMenu.SPEED) },
                                modifier = Modifier.heightIn(min = 48.dp).browserFocusRing(CircleShape).testTag("player_speed_action")
                                    .semantics { contentDescription = speedDescription },
                                shape = CircleShape,
                                border = null,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = colors.surfaceContainerHigh,
                                    contentColor = colors.onSurface,
                                ),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_ui_speed),
                                    null,
                                    Modifier.size(18.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(speedLabel, style = MaterialTheme.typography.labelLarge)
                            }
                            if (state.canCast) {
                                val castOpen = state.menu == PlayerMenu.CAST
                                OutlinedIconButton(
                                    onClick = { onMenu(if (castOpen) null else PlayerMenu.CAST) },
                                    modifier = Modifier.size(48.dp).browserFocusRing(CircleShape).testTag("player_cast_action"),
                                    shape = CircleShape,
                                    border = null,
                                    colors = IconButtonDefaults.outlinedIconButtonColors(
                                        containerColor = colors.surfaceContainerHigh,
                                        contentColor = colors.onSurface,
                                    ),
                                ) { Icon(painterResource(R.drawable.ic_ui_cast), stringResource(R.string.cd_cast), Modifier.size(22.dp)) }
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = state.visible && state.menu == null,
            enter = fadeIn(animationSpec = BrowserMotion.chromeFade()),
            exit = fadeOut(animationSpec = BrowserMotion.chromeFade()),
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 12.dp),
        ) {
            val lockLabel = stringResource(R.string.ui_lock_screen)
            OutlinedIconButton(
                onClick = onLock,
                modifier = Modifier.size(48.dp).browserFocusRing(CircleShape).semantics {
                    role = androidx.compose.ui.semantics.Role.Switch
                    contentDescription = lockLabel
                    toggleableState = androidx.compose.ui.state.ToggleableState(state.locked)
                },
                shape = CircleShape,
                border = null,
                colors = IconButtonDefaults.outlinedIconButtonColors(
                    containerColor = animateColorAsState(
                        targetValue = if (state.locked) colors.primaryContainer else colors.surfaceContainerHigh,
                        animationSpec = BrowserMotion.chromeFade(),
                        label = "playerLockContainer",
                    ).value,
                    contentColor = colors.onSurface,
                ),
            ) {
                Icon(painterResource(if (state.locked) R.drawable.ic_ui_lock else R.drawable.ic_ui_unlock),
                    contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/**
 * The rate is continuous, so the panel offers one smooth slider on the shared 0.1 grid. The
 * grid is enforced while dragging and committing, but it is not drawn as tick marks.
 *
 * The draft is kept here rather than read back from playback: a JS round trip and a 1 s probe
 * pulse both lag the finger, and the release must commit what the user last saw.
 */
@Composable
private fun SpeedPanel(
    rate: Float,
    onSpeedPreview: (Float) -> Unit,
    onSpeed: (Float) -> Unit,
) {
    var draft by remember { mutableStateOf<Float?>(null) }
    val shown = (draft ?: rate).coerceIn(PlaybackSpeed.MIN, PlaybackSpeed.MAX)
    val heading = stringResource(R.string.playback_speed_title)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ui_current_playback_speed), Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(PlaybackSpeed.label(shown),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface)
        }
        Slider(
            value = shown,
            onValueChange = { value ->
                val quantized = PlaybackSpeed.quantize(value)
                draft = quantized
                onSpeedPreview(quantized)
            },
            onValueChangeFinished = {
                draft?.let(onSpeed)
                draft = null
            },
            valueRange = PlaybackSpeed.MIN..PlaybackSpeed.MAX,
            steps = 0,
            modifier = Modifier.fillMaxWidth().height(48.dp).browserFocusRing(CircleShape).testTag("player_speed_slider")
                .semantics { contentDescription = heading; stateDescription = PlaybackSpeed.label(shown) },
        )
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(PlaybackSpeed.label(PlaybackSpeed.MIN), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(PlaybackSpeed.label(PlaybackSpeed.MAX), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The ratios the picture menu offers, in the order it draws them. */
private data class FitOption(val label: Int, val fit: VideoFit)

private val FIT_OPTIONS = listOf(
    FitOption(R.string.player_fit_natural, VideoFit.NATURAL),
    FitOption(R.string.player_fit_ratio_3_4, VideoFit.RATIO_3_4),
    FitOption(R.string.player_fit_ratio_16_9, VideoFit.RATIO_16_9),
    FitOption(R.string.player_fit_fill, VideoFit.FILL),
)

/**
 * Playback and picture options for the enhanced player.
 *
 * Picture choices belong to the current media; background playback is a saved preference.
 * The panel reports changes and stays open.
 */
@Composable
private fun VideoPanel(
    mirror: Boolean,
    fit: VideoFit,
    onMirror: () -> Unit,
    onFit: (VideoFit) -> Unit,
    backgroundPlayback: Boolean,
    onBackgroundPlaybackChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        PlayerToggleRow(stringResource(R.string.player_background_audio), backgroundPlayback,
            "player_background_audio_row", onBackgroundPlaybackChange)
        PlayerToggleRow(stringResource(R.string.player_mirror), mirror, "player_mirror_row") { onMirror() }
        Column(Modifier.selectableGroup()) {
            FIT_OPTIONS.forEach { option ->
                val selected = fit == option.fit
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .browserRowSelectable(selected = selected, role = Role.RadioButton) { onFit(option.fit) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.RadioButton(selected = selected, onClick = null,
                        modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(option.label), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface)
                }
            }
        }
    }
}

@Composable
private fun PlayerToggleRow(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
            .browserRowToggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        BrowserSwitch(checked = checked, onCheckedChange = null)
    }
}

/**
 * Clock and battery for the top of the immersive player.
 *
 * The colour is the theme's error role rather than a fixed red: the player always renders in the
 * dark scheme, so this picks up the dynamic palette on Android 12+ and the baseline error colour
 * elsewhere. A low battery is the only alert: it colours the battery and its percentage, and the
 * clock keeps the surface colour. Charging is not an alert, so a plugged-in battery is normal.
 */
@Composable
private fun PlayerStatusStrip(time: String, battery: Int?, charging: Boolean, modifier: Modifier = Modifier) {
    if (time.isEmpty() && battery == null) return
    val alert = battery != null && battery < LOW_BATTERY_PERCENT && !charging
    // Only the battery carries the alert colour; the clock stays on the surface colour.
    val clockColor = MaterialTheme.colorScheme.onSurface
    // A low battery turns this red; the change is worth noticing, not worth a jolt.
    val batteryColor by animateColorAsState(
        targetValue = if (alert) MaterialTheme.colorScheme.error else clockColor,
        animationSpec = BrowserMotion.chromeFade(),
        label = "playerBattery",
    )
    Row(modifier.semantics(mergeDescendants = true) {}.testTag("player_status_strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (time.isNotEmpty()) {
            Text(time, maxLines = 1,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = clockColor)
        }
        if (battery != null) {
            Icon(painterResource(R.drawable.ic_ui_battery), null, Modifier.size(16.dp), tint = batteryColor)
            Text("$battery%", maxLines = 1,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = batteryColor)
        }
    }
}

@Composable
private fun PlayerIcon(icon: Int, description: String, onClick: () -> Unit, active: Boolean = false) {
    if (active) {
        // Open panels keep the same neutral control treatment as speed and casting.
        val colors = MaterialTheme.colorScheme
        OutlinedIconButton(
            onClick = onClick,
            modifier = Modifier.size(48.dp).browserFocusRing(CircleShape),
            shape = CircleShape,
            border = null,
            colors = IconButtonDefaults.outlinedIconButtonColors(
                containerColor = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ),
        ) { Icon(painterResource(icon), description, Modifier.size(24.dp)) }
        return
    }
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).browserFocusRing(CircleShape),
        colors = IconButtonDefaults.iconButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurface,
        )) {
        Icon(painterResource(icon), description, Modifier.size(24.dp))
    }
}
