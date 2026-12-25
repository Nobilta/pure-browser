package com.purebrowser.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

/** Search emphasis follows each line of the title, never the row's divider. */
@Composable
internal fun BrowserRowTitle(
    title: String,
    highlighted: Boolean,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val accent = MaterialTheme.colorScheme.primary
    Text(title, modifier.drawBehind {
        if (highlighted) layout?.let { text ->
            repeat(text.lineCount) { line ->
                val y = text.getLineBottom(line) - 1.dp.toPx()
                drawLine(accent, Offset(text.getLineLeft(line), y), Offset(text.getLineRight(line), y), 2.dp.toPx())
            }
        }
    }, style = style, color = color, onTextLayout = { layout = it })
}
