package com.purebrowser.ui.settings

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.ScrollView
import android.widget.EditText
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserErrorMessage
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.components.browserFocusRing
import com.purebrowser.ui.devtools.SourceHighlighter
import com.purebrowser.ui.devtools.rememberSourcePalette
import com.purebrowser.ui.shell.BrowserFullscreenSheet
import com.purebrowser.ui.shell.BrowserIconAction
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.FindBar
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.shell.sheetInsetsPadding
import com.purebrowser.ui.shell.localizedResources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ScriptPosition {
    var start = 0
    var end = 0
    var scroll = 0
}

/** Native incremental text layout keeps large documents editable without a full styled copy per key. */
@Composable
internal fun UserScriptSourceSheet(
    source: String,
    onSourceChange: (String) -> Unit,
    busy: Boolean,
    error: String?,
    position: ScriptPosition,
    editing: Boolean,
    onEditingChange: (Boolean) -> Unit,
    onReview: () -> Unit,
    onDismiss: () -> Unit,
) {
    val res = localizedResources()
    val colors = MaterialTheme.colorScheme
    val palette = rememberSourcePalette().map { it.toArgb() }
    val density = LocalDensity.current
    val fontSize = with(density) { MaterialTheme.typography.bodyMedium.fontSize.toPx() }
    val padding = with(density) { 12.dp.roundToPx() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val softKeyboard = LocalSoftwareKeyboardController.current
    val interactions = remember { MutableInteractionSource() }
    var focus by remember { mutableStateOf<FocusInteraction.Focus?>(null) }
    var editor by remember { mutableStateOf<ScriptEditText?>(null) }
    var visible by remember { mutableStateOf(0 to 0) }
    var finding by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<SourceMatches?>(null) }
    var currentMatch by remember { mutableIntStateOf(0) }
    val sourceChanged by rememberUpdatedState(onSourceChange)
    // Offsets only describe the exact text they were computed against, so a pending search or an
    // edit in flight never draws a count or a highlight from the previous document.
    val matches = found?.takeIf { it.query == findQuery && it.source === source }
    LaunchedEffect(finding, findQuery, source) {
        if (!finding || findQuery.isEmpty()) {
            found = null
            currentMatch = 0
            return@LaunchedEffect
        }
        // The field's own text stays immediate; the document walk waits for a pause.
        delay(200)
        val offsets = withContext(Dispatchers.Default) { sourceMatches(source, findQuery) }
        found = SourceMatches(source, findQuery, offsets)
        currentMatch = if (offsets.isEmpty()) 0 else 1
    }
    LaunchedEffect(matches, currentMatch, editor) {
        val current = matches ?: return@LaunchedEffect
        if (currentMatch !in 1..current.offsets.size) return@LaunchedEffect
        editor?.revealOffset(current.offsets[currentMatch - 1])
    }
    LaunchedEffect(source, visible, palette, editor) {
        val view = editor ?: return@LaunchedEffect
        val start = visible.first.coerceIn(0, source.length)
        val end = visible.second.coerceIn(start, source.length)
        val spans = withContext(Dispatchers.Default) {
            val context = coroutineContext
            SourceHighlighter.javascriptSpans(source, start, end) { context.ensureActive() }
        }
        // Styling never replaces Editable, selection, composing text or the undo history.
        val text = view.text ?: return@LaunchedEffect
        if (view.source != source) return@LaunchedEffect
        text.getSpans(0, text.length, SyntaxColor::class.java).forEach(text::removeSpan)
        spans.forEach { span ->
            text.setSpan(SyntaxColor(palette[span.token.ordinal]), span.start, span.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    LaunchedEffect(source, visible, editor, matches, currentMatch, colors) {
        val view = editor ?: return@LaunchedEffect
        val text = view.text ?: return@LaunchedEffect
        if (view.source != source) return@LaunchedEffect
        val start = visible.first.coerceIn(0, source.length)
        val end = visible.second.coerceIn(start, source.length)
        text.getSpans(0, text.length, MatchHighlight::class.java).forEach(text::removeSpan)
        val current = matches ?: return@LaunchedEffect
        val active = if (currentMatch in 1..current.offsets.size) current.offsets[currentMatch - 1] else -1
        val highlight = colors.primary.copy(alpha = 0.28f).toArgb()
        val activeHighlight = colors.primary.copy(alpha = 0.6f).toArgb()
        fun mark(offset: Int) {
            val stop = (offset + current.query.length).coerceAtMost(text.length)
            if (offset >= stop) return
            text.setSpan(MatchHighlight(if (offset == active) activeHighlight else highlight, offset == active),
                offset, stop, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // Matches are only spanned inside the viewport, like the syntax colours: a query that hits
        // every line would otherwise put hundreds of thousands of spans on one document.
        var index = current.offsets.firstAtLeast(start)
        while (index < current.offsets.size && current.offsets[index] < end) mark(current.offsets[index++])
        if (active >= 0 && (active < start || active >= end)) mark(active)
    }
    BrowserFullscreenSheet(onDismissRequest = onDismiss, dismissEnabled = !busy) {
        androidx.activity.compose.BackHandler(enabled = finding) {
            softKeyboard?.hide()
            finding = false
            findQuery = ""
        }
        Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
            BrowserSheetHeader(res.getString(R.string.script_source), onBack = browserSheetDismiss()) {
                BrowserIconAction(R.drawable.ic_ui_search, res.getString(R.string.ui_find_in_page), enabled = !busy) {
                    finding = true
                }
                BrowserTextButton(
                    onClick = { if (editing) onReview() else onEditingChange(true) },
                    enabled = !busy && (!editing || source.isNotBlank()),
                ) {
                    Text(res.getString(if (editing) R.string.script_preview else R.string.script_edit))
                }
            }
            // Added and removed in one step: an animated bar would re-lay the editor out on every
            // frame, and each relayout re-reports the visible range and re-runs the highlighter.
            if (finding) FindBar(
                query = findQuery,
                onQueryChange = { findQuery = it },
                matchCount = matches?.offsets?.size ?: 0,
                currentMatch = currentMatch,
                onNext = {
                    val offsets = matches?.offsets ?: return@FindBar
                    if (offsets.isNotEmpty()) currentMatch = if (currentMatch >= offsets.size) 1 else currentMatch + 1
                },
                onPrevious = {
                    val offsets = matches?.offsets ?: return@FindBar
                    if (offsets.isNotEmpty()) currentMatch = if (currentMatch <= 1) offsets.size else currentMatch - 1
                },
                onClose = { softKeyboard?.hide(); finding = false; findQuery = "" },
            )
            Surface(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    .browserFocusRing(MaterialTheme.shapes.medium, !busy, interactionSource = interactions),
                shape = MaterialTheme.shapes.medium,
                color = if (focus != null && !keyboard) colors.surfaceContainerLow else colors.surfaceContainerHigh,
                border = if (focus != null && !keyboard) BorderStroke(1.5.dp, colors.primary) else null,
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        ScriptEditText(context).apply {
                            background = null
                            gravity = Gravity.TOP or Gravity.START
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                            editingKeyListener = keyListener
                            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                            typeface = Typeface.MONOSPACE
                            isSaveEnabled = false // The sheet owns the draft; never put megabytes into saved state.
                            setHorizontallyScrolling(false)
                            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                            contentDescription = res.getString(R.string.script_source)
                            onVisibleRange = { start, end -> visible = start to end }
                            onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
                                if (focused) FocusInteraction.Focus().also { focus = it; interactions.tryEmit(it) }
                                else focus?.let { interactions.tryEmit(FocusInteraction.Unfocus(it)); focus = null }
                            }
                            addTextChangedListener(object : TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                override fun afterTextChanged(text: Editable?) {
                                    val updated = text?.toString().orEmpty()
                                    if (this@apply.syncing || this@apply.source == updated) return
                                    this@apply.source = updated
                                    sourceChanged(updated)
                                    post { reportVisibleRange() }
                                }
                            })
                            editor = this
                        }.let { input ->
                            ScrollView(context).apply {
                                isFillViewport = true
                                addView(input)
                                setOnScrollChangeListener { _, _, _, _, _ -> input.reportVisibleRange() }
                            }
                        }
                    },
                    update = { viewport ->
                        val view = viewport.getChildAt(0) as ScriptEditText
                        view.setPadding(padding, padding, padding, padding)
                        if (view.source != source) {
                            view.syncing = true
                            try {
                                view.source = source
                                view.setText(source)
                            } finally {
                                view.syncing = false
                            }
                            view.post { view.reportVisibleRange() }
                        }
                        view.isEnabled = !busy
                        view.setEditing(editing, position)
                        view.validationError = error
                        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, fontSize)
                        view.setTextColor(colors.onSurface.toArgb())
                        view.highlightColor = colors.primary.copy(alpha = .3f).toArgb()
                        listOf(view.textSelectHandle, view.textSelectHandleLeft, view.textSelectHandleRight).forEach {
                            it?.mutate()?.setTint(colors.primary.toArgb())
                        }
                        val cursorWidth = with(density) { 2.dp.roundToPx() }
                        if (view.cursorTint != colors.primary.toArgb() || view.cursorWidth != cursorWidth) {
                            view.cursorTint = colors.primary.toArgb()
                            view.cursorWidth = cursorWidth
                            view.textCursorDrawable = GradientDrawable().apply {
                                setColor(view.cursorTint)
                                setSize(cursorWidth, 1)
                            }
                        }
                    },
                    onRelease = { viewport ->
                        val input = viewport.getChildAt(0) as ScriptEditText
                        position.start = input.selectionStart
                        position.end = input.selectionEnd
                        position.scroll = viewport.scrollY
                        editor = null
                    },
                )
            }
            error?.let { BrowserErrorMessage(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
        }
    }
}

private class SyntaxColor(color: Int) : ForegroundColorSpan(color)

private class MatchHighlight(color: Int, val current: Boolean) : BackgroundColorSpan(color)

/** One find session: the exact text the offsets were computed against. */
private class SourceMatches(val source: String, val query: String, val offsets: IntArray)

/** Case-insensitive, non-overlapping occurrences of [query]; the same match rule WebView find uses. */
private fun sourceMatches(text: String, query: String): IntArray {
    if (query.isEmpty() || text.isEmpty()) return IntArray(0)
    var offsets = IntArray(32)
    var count = 0
    var index = text.indexOf(query, 0, ignoreCase = true)
    while (index >= 0) {
        if (count == offsets.size) offsets = offsets.copyOf(offsets.size * 2)
        offsets[count++] = index
        index = text.indexOf(query, index + query.length, ignoreCase = true)
    }
    return if (count == offsets.size) offsets else offsets.copyOf(count)
}

private fun IntArray.firstAtLeast(value: Int): Int {
    var low = 0
    var high = size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (this[middle] < value) low = middle + 1 else high = middle
    }
    return low
}

private class ScriptEditText(context: Context) : EditText(context) {
    var source: String = ""
    var syncing: Boolean = false
    var validationError: String? = null
    var onVisibleRange: ((Int, Int) -> Unit)? = null
    var editingKeyListener: android.text.method.KeyListener? = null
    private var editing: Boolean? = null

    var cursorTint = 0
    var cursorWidth = 0

    fun setEditing(value: Boolean, saved: ScriptPosition) {
        if (editing == value) return
        val initial = editing == null
        editing = value
        val viewport = parent as ScrollView
        val position = if (initial) saved.scroll else viewport.scrollY
        val start = if (initial) saved.start else selectionStart
        val end = if (initial) saved.end else selectionEnd
        keyListener = if (value) editingKeyListener else null
        setTextIsSelectable(true)
        isCursorVisible = value
        showSoftInputOnFocus = value
        if (!value) {
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
        }
        if (start >= 0 && end >= 0) setSelection(start.coerceAtMost(length()), end.coerceAtMost(length()))
        post { viewport.scrollTo(0, position); reportVisibleRange() }
    }

    fun reportVisibleRange() {
        val lines = layout ?: return
        val viewport = parent as? ScrollView ?: return
        val top = viewport.scrollY - totalPaddingTop
        val first = (lines.getLineForVertical(top) - 2).coerceAtLeast(0)
        val last = (lines.getLineForVertical(top + viewport.height) + 2).coerceAtMost(lines.lineCount - 1)
        onVisibleRange?.invoke(lines.getLineStart(first), lines.getLineEnd(last))
    }

    /** Scrolls the viewport so [offset] is readable; a visible match keeps the reading position. */
    fun revealOffset(offset: Int) {
        val lines = layout ?: return
        val viewport = parent as? ScrollView ?: return
        val line = lines.getLineForOffset(offset.coerceIn(0, length()))
        val top = lines.getLineTop(line) + totalPaddingTop
        val bottom = lines.getLineBottom(line) + totalPaddingTop
        if (top >= viewport.scrollY && bottom <= viewport.scrollY + viewport.height) return
        viewport.scrollTo(0, (top - viewport.height / 3).coerceAtLeast(0))
        reportVisibleRange()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        reportVisibleRange()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isContentInvalid = validationError != null
        info.error = validationError
    }
}
