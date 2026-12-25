package com.purebrowser.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.shell.BrowserMotion
import com.purebrowser.ui.theme.BrowserColors

/** A null callback leaves the containing toggleable row as the only semantic target. */
@Composable
fun BrowserSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val thumbOffset by animateDpAsState(if (checked) 23.dp else 3.dp, BrowserMotion.chromeSpatial(), label = "switchThumb")
    val track by animateColorAsState(if (checked) colors.primary else BrowserColors.switchOffTrack, BrowserMotion.chromeFade(), label = "switchTrack")
    val thumb by animateColorAsState(if (checked) colors.onPrimary else BrowserColors.switchOffThumb, BrowserMotion.chromeFade(), label = "switchThumbColor")
    val border by animateColorAsState(if (checked) colors.primary else BrowserColors.switchOffBorder, BrowserMotion.chromeFade(), label = "switchBorder")
    Box(
        modifier.size(48.dp).browserFocusRing(CircleShape, enabled && onCheckedChange != null, verticalInset = 10.dp)
            .then(if (onCheckedChange == null) Modifier else if (!enabled) Modifier.semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                disabled()
            } else Modifier.toggleable(
                value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange,
            )),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(48.dp, 28.dp).background(track, CircleShape).border(1.dp, border, CircleShape)) {
            Box(Modifier.align(Alignment.CenterStart).offset { IntOffset(thumbOffset.roundToPx(), 0) }.size(22.dp)
                .shadow(1.dp, CircleShape)
                .background(if (enabled) thumb else thumb.copy(alpha = 0.38f).compositeOver(track), CircleShape))
        }
    }
}
