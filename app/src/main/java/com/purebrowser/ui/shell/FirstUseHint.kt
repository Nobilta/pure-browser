package com.purebrowser.ui.shell

import com.purebrowser.ui.components.BrowserSecondaryButton
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserGroupCard

/** Explicitly saved help preferences are shared by normal and private browsing. */
internal class FirstUsePreferences(context: Context) {
    private val preferences = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    fun seen(key: String) = preferences.getBoolean(key, false)
    fun markSeen(key: String) { preferences.edit { putBoolean(key, true) } }
    fun shouldWelcome(intent: Intent): Boolean =
        (intent.action == null || intent.action == Intent.ACTION_MAIN) && !seen("welcome_seen")
}

/** An inline, dismissible hint in the feature's existing surface; never opens a second window. */
@Composable
internal fun FirstUseHint(key: String, text: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val preferences = remember(context) { FirstUsePreferences(context) }
    var visible by rememberSaveable(key) { mutableStateOf(!preferences.seen(key)) }
    if (!visible) return
    LaunchedEffect(key) { preferences.markSeen(key) }
    BrowserGroupCard(modifier = modifier) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            BrowserSecondaryButton(onClick = { visible = false }, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.first_use_got_it))
            }
        }
    }
}
