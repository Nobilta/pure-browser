package com.purebrowser.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.purebrowser.ui.theme.BrowserColors

/** Grouped settings and sheet rows, with a quiet outline to separate white-on-white groups. */
@Composable
fun BrowserGroupCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    titleHighlighted: Boolean = false,
    containerColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            BrowserRowTitle(
                title = title,
                highlighted = titleHighlighted,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Aligned with the text edge of an icon-less BrowserListItem row.
                modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
            )
        }
        Surface(
            shape = MaterialTheme.shapes.large,
            border = BorderStroke(1.dp, BrowserColors.cardBorder),
            color = containerColor ?: MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
fun BrowserGroupDivider(inset: Dp = 16.dp, modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(horizontal = inset),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
