package com.purebrowser.backup

import android.net.Uri
import androidx.core.net.toUri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * What a completed export reports: the SAF document, every group absent from the file (A - W),
 * and the subset of selected groups that failed to back up (F ⊆ S). Unselected groups are in
 * [missingGroups] but not in [failedGroups].
 */
internal data class ExportNotice(
    val output: Uri,
    val missingGroups: List<String>,
    val failedGroups: List<String> = missingGroups,
) {
    val writtenGroups: List<String> get() = presentGroups(missingGroups)
    val hasFailures: Boolean get() = failedGroups.isNotEmpty()
}

/** Only the notice belongs in saved state; the backup itself can be several MiB. */
internal class SettingsExportFeedback(activity: ComponentActivity) {
    var result by mutableStateOf(
        activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.let(::notice),
    )
        private set

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            Bundle().apply {
                val notice = result ?: return@apply
                putString(OUTPUT, notice.output.toString())
                putStringArray(MISSING, notice.missingGroups.toTypedArray())
                putStringArray(FAILED, notice.failedGroups.toTypedArray())
            }
        }
    }

    fun show(notice: ExportNotice) { result = notice }

    fun dismiss() { result = null }

    private fun notice(state: Bundle): ExportNotice? {
        val output = state.getString(OUTPUT) ?: return null
        val missing = state.getStringArray(MISSING)?.toList().orEmpty()
        val failed = if (state.containsKey(FAILED)) state.getStringArray(FAILED)?.toList().orEmpty() else missing
        return ExportNotice(output.toUri(), missing, failed)
    }

    private companion object {
        const val STATE_KEY = "settings_export_result"
        const val OUTPUT = "output"
        const val MISSING = "missing"
        const val FAILED = "failed"
    }
}
