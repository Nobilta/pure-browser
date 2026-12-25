package com.purebrowser.ui.shell

import android.view.ViewGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.purebrowser.R
import com.purebrowser.reader.ReaderMode
import com.purebrowser.reader.ReaderSession
import com.purebrowser.reader.ReaderStyle

/** A separate fullscreen window keeps the browser's viewport and live DOM untouched. */
@Composable
internal fun ReaderScreen(session: ReaderSession, style: ReaderStyle, dark: Boolean,
    onStyleChange: (ReaderStyle) -> Unit, onSpeech: () -> Unit, onShare: () -> Unit,
    onSave: () -> Unit, onPrint: () -> Unit, onDismiss: () -> Unit,
    speech: com.purebrowser.reader.ReaderSpeechController.State,
    speechControls: @Composable () -> Unit) {
    LaunchedEffect(session, session.ready, style, dark) {
        if (session.ready) ReaderMode.applyStyle(session.view, style, dark)
    }
    val paragraph = speech.paragraph.takeIf {
        speech.documentId == session.tabId && !speech.completed && speech.preview.isNotEmpty() &&
            session.document.paragraphs.getOrNull(it)?.contains(speech.preview) == true
    } ?: -1
    LaunchedEffect(session, session.ready, paragraph) {
        if (session.ready) session.view.evaluateJavascript("window.__pureReaderHighlight($paragraph)", null)
    }
    BrowserFullscreenSheet(onDismiss) {
        Column(Modifier.fillMaxSize().sheetInsetsPadding()) {
            BrowserSheetHeader(stringResource(R.string.reader_mode), onBack = browserSheetDismiss()) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    BrowserIconAction(R.drawable.ic_ui_menu, stringResource(R.string.cd_menu)) { expanded = true }
                    BrowserDropdownMenu(expanded, { expanded = false }) {
                        com.purebrowser.ui.components.BrowserDropdownMenuItem({ androidx.compose.material3.Text(stringResource(R.string.context_share_link)) }, onClick = { expanded = false; onShare() })
                        com.purebrowser.ui.components.BrowserDropdownMenuItem({ androidx.compose.material3.Text(stringResource(R.string.menu_save_page)) }, enabled = session.ready, onClick = { expanded = false; onSave() })
                        com.purebrowser.ui.components.BrowserDropdownMenuItem({ androidx.compose.material3.Text(stringResource(R.string.menu_print)) }, enabled = session.ready, onClick = { expanded = false; onPrint() })
                    }
                }
            }
            if (!session.ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val controlsHeight = maxHeight / 2
                Column(Modifier.fillMaxSize()) {
                    key(session) {
                        AndroidView(factory = {
                            (session.view.parent as? ViewGroup)?.removeView(session.view)
                            session.view
                        }, modifier = Modifier.weight(1f).fillMaxWidth().testTag("reader_article"), onRelease = {
                            (it.parent as? ViewGroup)?.removeView(it)
                        })
                    }
                    // Keep at least half the space below the header for the article.
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = controlsHeight).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        speechControls()
                        ReaderStyleBar(style, onStyleChange, Modifier.padding(8.dp),
                            onSpeech = onSpeech, speechEnabled = session.ready, showSpeech = speech.documentId == null)
                    }
                }
            }
        }
    }
}
