package com.purebrowser.media

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserSecondaryButton

/** The video remains visible behind the guide; touches cannot change playback underneath it. */
@Composable
internal fun PlayerGestureGuide(vertical: Boolean, seek: Boolean, boost: Boolean, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.first_use_video_title)
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.scrim.copy(alpha = .76f))
            .testTag("player_gesture_guide").semantics { paneTitle = title }
            .pointerInput(Unit) { detectTapGestures(onTap = {}) },
    ) {
        val wide = maxWidth >= 560.dp * fontScale
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center)
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    if (wide) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            if (vertical) GestureDirection(stringResource(R.string.first_use_video_brightness),
                                vertical = true, modifier = Modifier.weight(1f))
                            if (seek) GestureDirection(stringResource(R.string.first_use_video_seek),
                                vertical = false, modifier = Modifier.weight(1f))
                            if (vertical) GestureDirection(stringResource(R.string.first_use_video_volume),
                                vertical = true, modifier = Modifier.weight(1f))
                        }
                    } else {
                        if (vertical) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            GestureDirection(stringResource(R.string.first_use_video_brightness),
                                vertical = true, modifier = Modifier.weight(1f))
                            GestureDirection(stringResource(R.string.first_use_video_volume),
                                vertical = true, modifier = Modifier.weight(1f))
                        }
                        if (seek) GestureDirection(stringResource(R.string.first_use_video_seek), vertical = false)
                    }
                    if (boost) Text(stringResource(R.string.first_use_video_boost),
                        Modifier.widthIn(max = 420.dp), style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center)
                }
            }
            BrowserSecondaryButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.first_use_got_it))
            }
        }
    }
}

@Composable
private fun GestureDirection(label: String, vertical: Boolean, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Canvas(if (vertical) Modifier.size(24.dp, 64.dp) else Modifier.size(96.dp, 24.dp)) {
            val inset = 4.dp.toPx()
            val tip = 6.dp.toPx()
            val stroke = 2.dp.toPx()
            val start = if (vertical) Offset(size.width / 2, inset) else Offset(inset, size.height / 2)
            val end = if (vertical) Offset(size.width / 2, size.height - inset) else Offset(size.width - inset, size.height / 2)
            drawLine(color, start, end, stroke, StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx())))
            for (side in listOf(-1, 1)) {
                val startWing = if (vertical) start + Offset(side * tip, tip) else start + Offset(tip, side * tip)
                val endWing = if (vertical) end + Offset(side * tip, -tip) else end + Offset(-tip, side * tip)
                drawLine(color, start, startWing, stroke, StrokeCap.Round)
                drawLine(color, end, endWing, stroke, StrokeCap.Round)
            }
        }
        Text(label, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
    }
}
