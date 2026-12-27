package com.purebrowser.ui.devtools

import com.purebrowser.devtools.DevToolsBudgets
import com.purebrowser.ui.components.BrowserErrorMessage

import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.browserFocusRing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.devtools.PageResult
import com.purebrowser.ui.components.BrowserTextField
import com.purebrowser.ui.shell.BrowserAlertDialog
import kotlinx.coroutines.launch

/**
 * Page-scoped editing session for values above [DevToolsBudgets.LARGE_VALUE_EDIT_CHARS].
 *
 * Unchanged text stays referenced as pieces of the original string; an edit replaces only the
 * range currently shown and assembling the full value happens once on apply. Page boundaries
 * avoid splitting a UTF-16 surrogate pair at a page boundary and are computed against
 * the live logical text, so a page can be read or replaced without copying its neighbours.
 */
internal class LargeTextEditSession(initial: String, val pageSize: Int) {
    private data class Piece(val source: String, val start: Int, val end: Int) {
        val length: Int get() = end - start
    }

    private var pieces: MutableList<Piece> = ArrayList()
    var length: Int = initial.length
        private set

    init {
        if (initial.isNotEmpty()) pieces.add(Piece(initial, 0, initial.length))
    }

    fun boundary(page: Int): Int {
        val raw = page * pageSize
        if (raw <= 0) return 0
        if (raw >= length) return length
        return if (charAt(raw).isLowSurrogate() && charAt(raw - 1).isHighSurrogate()) raw + 1 else raw
    }

    fun pageCount(): Int {
        var pages = 1
        while (boundary(pages) < length) pages++
        return pages
    }

    fun charAt(index: Int): Char {
        require(index in 0 until length) { "index $index out of bounds for $length" }
        var position = 0
        for (piece in pieces) {
            if (index < position + piece.length) return piece.source[piece.start + (index - position)]
            position += piece.length
        }
        throw IndexOutOfBoundsException("index $index beyond pieces")
    }

    fun slice(start: Int, end: Int): String {
        require(start in 0..end && end <= length) { "range $start..$end out of bounds for $length" }
        if (start == end) return ""
        val builder = StringBuilder(end - start)
        var position = 0
        for (piece in pieces) {
            val pieceStart = position
            val pieceEnd = position + piece.length
            position = pieceEnd
            if (pieceEnd <= start) continue
            if (pieceStart >= end) break
            val from = maxOf(start, pieceStart) - pieceStart
            val to = minOf(end, pieceEnd) - pieceStart
            builder.append(piece.source, piece.start + from, piece.start + to)
        }
        return builder.toString()
    }

    fun pageSlice(page: Int): String = slice(boundary(page), boundary(page + 1))

    fun replace(start: Int, end: Int, text: String) {
        require(start in 0..end && end <= length) { "range $start..$end out of bounds for $length" }
        val next = ArrayList<Piece>(pieces.size + 2)
        var position = 0
        for (piece in pieces) {
            val pieceStart = position
            val pieceEnd = position + piece.length
            position = pieceEnd
            if (pieceEnd <= start) {
                next.add(piece)
            } else if (pieceStart < start) {
                next.add(Piece(piece.source, piece.start, piece.start + (start - pieceStart)))
            }
        }
        if (text.isNotEmpty()) next.add(Piece(text, 0, text.length))
        position = 0
        for (piece in pieces) {
            val pieceStart = position
            val pieceEnd = position + piece.length
            position = pieceEnd
            if (pieceEnd <= end) continue
            if (pieceStart >= end) {
                next.add(piece)
            } else {
                next.add(Piece(piece.source, piece.start + (end - pieceStart), piece.end))
            }
        }
        pieces = next
        length = length - (end - start) + text.length
    }

    override fun toString(): String {
        if (length == 0) return ""
        val builder = StringBuilder(length)
        for (piece in pieces) builder.append(piece.source, piece.start, piece.end)
        return builder.toString()
    }
}

/** Explicit, page-scoped edits shared by DOM attributes/styles and Web Storage values. */
@Composable
internal fun DevToolsEditDialog(
    title: String,
    initialName: String? = null,
    initialValue: String,
    nameEditable: Boolean = true,
    hint: String? = null,
    invalidMessage: String? = null,
    onApply: suspend (String, String) -> PageResult<Unit>,
    onRemove: (suspend () -> PageResult<Unit>)? = null,
    onApplied: () -> Unit,
    onDismiss: () -> Unit,
    largeEditThreshold: Int = DevToolsBudgets.LARGE_VALUE_EDIT_CHARS,
    largePageSize: Int = DevToolsBudgets.LARGE_VALUE_PAGE_CHARS,
) {
    var name by remember(initialName, initialValue) { mutableStateOf(initialName.orEmpty()) }
    val pageSize = largePageSize
    var large by remember(initialName, initialValue) { mutableStateOf(
        if (initialValue.length > largeEditThreshold)
            LargeTextEditSession(initialValue, pageSize) else null
    ) }
    var page by remember(initialName, initialValue) { mutableIntStateOf(0) }
    var pageCount by remember(initialName, initialValue) { mutableIntStateOf(large?.pageCount() ?: 1) }
    var fieldStart by remember(initialName, initialValue) { mutableIntStateOf(0) }
    var field by remember(initialName, initialValue) { mutableStateOf(
        large?.pageSlice(0)?.let { TextFieldValue(it) } ?: TextFieldValue(initialValue)
    ) }
    var busy by remember { mutableStateOf(false) }
    var error by remember(initialName, initialValue) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.dev_edit_failed)

    fun pageForCursor(session: LargeTextEditSession, current: Int, count: Int, start: Int, end: Int): Int {
        if (current in 0 until count) {
            val currentStart = session.boundary(current)
            val currentEnd = session.boundary(current + 1)
            if (start >= currentStart && end <= currentEnd) return current
        }
        val cursor = maxOf(start, end)
        for (index in 0 until count) {
            val from = session.boundary(index)
            val to = session.boundary(index + 1)
            if (cursor in from..to) return index
        }
        return (count - 1).coerceAtLeast(0)
    }

    fun loadPage(session: LargeTextEditSession, target: Int, selectionGlobalStart: Int, selectionGlobalEnd: Int, composition: TextRange? = null) {
        val start = session.boundary(target)
        val end = session.boundary(target + 1)
        val slice = session.slice(start, end)
        val localStart = (selectionGlobalStart - start).coerceIn(0, slice.length)
        val localEnd = (selectionGlobalEnd - start).coerceIn(0, slice.length)
        val localComposition = composition?.let {
            val from = it.start - start
            val to = it.end - start
            if (from >= 0 && to <= slice.length && from <= to) TextRange(from, to) else null
        }
        page = target
        fieldStart = start
        field = TextFieldValue(slice, selection = TextRange(localStart, localEnd), composition = localComposition)
    }

    fun onFieldChange(updated: TextFieldValue) {
        val session = large
        if (session != null) {
            val previous = field
            val textChanged = updated.text != previous.text
            if (textChanged) {
                session.replace(fieldStart, fieldStart + previous.text.length, updated.text)
            }
            val composing = updated.composition != null
            if (composing) {
                // Preserve the composing range, but keep page controls in sync with edits.
                if (textChanged) pageCount = session.pageCount()
                field = updated
                return
            }
            // An IME may commit exactly what it composed, so the text looks unchanged while the
            // composition still ended; the cursor then has to follow the edit to its own page.
            if (!textChanged && previous.composition == null) {
                field = updated
                return
            }
            val count = session.pageCount()
            pageCount = count
            val globalStart = (fieldStart + updated.selection.start).coerceIn(0, session.length)
            val globalEnd = (fieldStart + updated.selection.end).coerceIn(0, session.length)
            if (session.length <= largeEditThreshold) {
                val full = session.toString()
                large = null
                page = 0
                pageCount = 1
                fieldStart = 0
                field = TextFieldValue(full, selection = TextRange(globalStart, globalEnd))
                return
            }
            val target = pageForCursor(session, page, count, globalStart, globalEnd)
            loadPage(session, target, globalStart, globalEnd)
            return
        }
        if (updated.text.length > largeEditThreshold) {
            val created = LargeTextEditSession(updated.text, pageSize)
            large = created
            page = 0
            pageCount = created.pageCount()
            fieldStart = 0
            if (updated.composition != null) {
                field = updated
                return
            }
            val start = updated.selection.start.coerceIn(0, created.length)
            val end = updated.selection.end.coerceIn(0, created.length)
            val target = pageForCursor(created, 0, pageCount, start, end)
            loadPage(created, target, start, end)
        } else {
            field = updated
        }
    }

    fun goToPage(target: Int) {
        val session = large ?: return
        val next = target.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        val start = session.boundary(next)
        val end = session.boundary(next + 1)
        val slice = session.slice(start, end)
        page = next
        fieldStart = start
        field = TextFieldValue(slice, selection = TextRange(0))
    }

    fun currentValue(): String = large?.toString() ?: field.text

    fun submit(onSuccess: () -> Unit = onApplied, action: suspend () -> PageResult<Unit>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                when (val result = action()) {
                    is PageResult.Ok -> onSuccess()
                    is PageResult.Failed -> error = result.message?.takeIf { it.isNotBlank() } ?: failed
                    PageResult.Invalid -> error = invalidMessage ?: failed
                    else -> error = failed
                }
            } finally { busy = false }
        }
    }
    BrowserAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        scrollableContent = true,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
                if (initialName != null) BrowserTextField(name, stringResource(R.string.dev_storage_name),
                    { name = it }, enabled = nameEditable && !busy)
                DevToolsValueField(
                    value = field,
                    label = stringResource(R.string.dev_storage_value),
                    onValueChange = { onFieldChange(it) },
                    enabled = !busy,
                    modifier = Modifier.heightIn(max = 240.dp),
                    maxLines = 8,
                )
                if (large != null) {
                    val total = pageCount
                    val shown = page.coerceIn(0, (total - 1).coerceAtLeast(0))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        BrowserTextButton(
                            onClick = { goToPage(shown - 1) },
                            enabled = !busy && shown > 0,
                        ) { Text(stringResource(R.string.ui_previous)) }
                        Text(
                            stringResource(R.string.dev_text_page, shown + 1, total),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                        )
                        BrowserTextButton(
                            onClick = { goToPage(shown + 1) },
                            enabled = !busy && shown + 1 < total,
                        ) { Text(stringResource(R.string.ui_next)) }
                    }
                }
                error?.let { BrowserErrorMessage(it) }
            }
        },
        confirmButton = {
            BrowserTextButton(onClick = { submit { onApply(name, currentValue()) } }, enabled = !busy) {
                Text(stringResource(R.string.dev_edit_apply))
            }
        },
        dismissButton = {
            if (onRemove != null) BrowserTextButton(onClick = { submit(onApplied, onRemove) }, enabled = !busy, destructive = true) {
                Text(stringResource(R.string.ui_remove))
            }
            BrowserTextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Same form-input surface as [BrowserTextField], carrying selection and composition explicitly. */
@Composable
private fun DevToolsValueField(
    value: TextFieldValue,
    label: String?,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
) {
    val interactions = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    Column(modifier.height(IntrinsicSize.Min)) {
        if (!label.isNullOrBlank()) Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier
                .alpha(if (enabled) 1f else 0.38f)
                .padding(start = 4.dp, bottom = 6.dp)
                .clearAndSetSemantics {},
        )
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (focused && !keyboard) colors.surfaceContainerLow else colors.surfaceContainerHigh,
            border = if (focused && !keyboard) BorderStroke(1.5.dp, colors.primary) else null,
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = 48.dp)
                .browserFocusRing(MaterialTheme.shapes.medium, enabled, interactionSource = interactions),
        ) {
            BasicTextField(
                interactionSource = interactions,
                value = value,
                onValueChange = onValueChange,
                singleLine = false,
                maxLines = maxLines,
                enabled = enabled,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
                    .alpha(if (enabled) 1f else 0.38f)
                    .semantics {
                        label?.takeIf { it.isNotBlank() }?.let { contentDescription = it }
                    }.heightIn(min = 48.dp),
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(12.dp), contentAlignment = Alignment.TopStart) {
                        input()
                    }
                },
            )
        }
    }
}
