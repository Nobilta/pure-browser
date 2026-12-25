package com.purebrowser.ui.settings

import com.purebrowser.ui.components.BrowserTextButton
import androidx.core.net.toUri
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import com.purebrowser.R
import com.purebrowser.update.UpdateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.purebrowser.ui.shell.BrowserAlertDialog

internal class UpdatePanelModel(app: android.app.Application) : androidx.lifecycle.AndroidViewModel(app) {
    val repository = (app as com.purebrowser.App).updates
    private var job: Job? = null
    var busy by mutableStateOf(false)
    var release by mutableStateOf<UpdateRepository.Release?>(null)
    var apk by mutableStateOf<File?>(null)
    var bytes by mutableLongStateOf(0L)
    var message by mutableIntStateOf(R.string.update_intro)
    var verified by mutableStateOf<File?>(null)

    fun open(offered: UpdateRepository.Release?) {
        if (message != R.string.update_intro) return
        release = offered
        if (offered == null) check() else message = R.string.update_prompt_body
    }

    fun close() {
        job?.cancel()
        job = null
        busy = false
        release = null
        apk = null
        verified = null
        bytes = 0
        message = R.string.update_intro
    }

    private fun failure(error: Exception) {
        if ((error as? UpdateRepository.Failure)?.problem in setOf(UpdateRepository.Problem.VERIFICATION, UpdateRepository.Problem.FILE)) {
            apk = null
        }
        message = when ((error as? UpdateRepository.Failure)?.problem) {
            UpdateRepository.Problem.NO_RELEASE -> R.string.update_no_release
            UpdateRepository.Problem.RATE_LIMIT -> R.string.update_rate_limit
            UpdateRepository.Problem.INCOMPATIBLE -> R.string.update_incompatible
            UpdateRepository.Problem.INVALID, UpdateRepository.Problem.VERIFICATION -> R.string.update_invalid
            UpdateRepository.Problem.FILE -> R.string.update_file_error
            else -> R.string.update_network_error
        }
    }
    private fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e) }
            finally { if (job == coroutineContext[Job]) busy = false }
        }
        job?.start()
    }
    fun check() = run {
        message = R.string.update_checking
        release = repository.check()
        message = if (release == null) R.string.update_latest else R.string.update_confirm_download
    }

    private suspend fun verify(file: File, item: UpdateRepository.Release) {
        message = R.string.update_verifying
        repository.verify(file, item)
        verified = file
    }

    fun install(file: File, item: UpdateRepository.Release) = run { verify(file, item) }
    fun download(item: UpdateRepository.Release, installAfterDownload: Boolean) = run {
        bytes = 0
        message = R.string.update_downloading
        val file = repository.download(item) { downloaded -> withContext(Dispatchers.Main) { bytes = downloaded } }
        apk = file
        // The startup prompt already carries the user's confirmation, so a verified package
        // goes straight to the installer. The settings panel keeps its separate Install step.
        when {
            !installAfterDownload -> message = R.string.update_ready
            getApplication<android.app.Application>().packageManager.canRequestPackageInstalls() -> verify(file, item)
            else -> message = permissionMessage(true)
        }
    }
}

/**
 * Foreground updates. Leaving this dialog cancels the transfer.
 *
 * Two entries share the same steps: the settings panel finds a release itself, while the
 * startup prompt hands in one that the launch check already found and, once the package is
 * verified, opens the system installer without a second confirmation.
 */
@Composable
internal fun UpdatePanel(
    offered: UpdateRepository.Release? = null,
    installAfterDownload: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val feedback = com.purebrowser.ui.shell.LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val openFailed = stringResource(R.string.ui_no_app_can_open_this_file)
    val activity = androidx.activity.compose.LocalActivity.current as androidx.activity.ComponentActivity
    val model = remember(activity, installAfterDownload) {
        androidx.lifecycle.ViewModelProvider(activity)["update-$installAfterDownload", UpdatePanelModel::class.java]
    }
    DisposableEffect(model) {
        model.open(offered)
        onDispose { if (!activity.isChangingConfigurations) model.close() }
    }
    with(model) {
        LaunchedEffect(verified) {
            val file = verified ?: return@LaunchedEffect
            activity.lifecycle.withResumed {
                verified = null
                val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    message = R.string.update_install_handed_off
                } catch (_: Exception) { message = R.string.update_install_error }
            }
        }
        var allowed by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner, context, installAfterDownload) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    val nowAllowed = context.packageManager.canRequestPackageInstalls()
                    allowed = nowAllowed
                    // Refresh stale permission copy after external settings changes without
                    // duplicating the authorization launcher's automatic install hand-off.
                    if (nowAllowed && !busy && apk != null && message == permissionMessage(installAfterDownload)) {
                        message = R.string.update_ready
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        fun openLink(url: String) {
            // A failed launch is a local hand-off problem, not a network error; report it without
            // overwriting the download/update state shown in the dialog.
            if (!launchUpdateLink(context, url)) scope.launch { feedback?.showSnackbar(openFailed) }
        }
        val authorization = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            allowed = context.packageManager.canRequestPackageInstalls()
            val file = apk
            val item = release
            when {
                // Returning from the system permission screen continues the startup prompt
                // without another tap; a false result keeps the message and leaves the button.
                allowed && installAfterDownload && file != null && item != null -> install(file, item)
                allowed -> message = R.string.update_ready
                else -> message = permissionMessage(installAfterDownload)
            }
        }
        BrowserAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.update_title)) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.update_current, repository.currentVersion))
                    Text(stringResource(message))
                    if (busy) {
                        val total = release?.size
                        if (message == R.string.update_downloading && total != null)
                            LinearProgressIndicator(progress = { (bytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    release?.let { item ->
                        Text(item.size?.let { size -> stringResource(R.string.update_available, item.versionName,
                            java.text.DecimalFormat("0.00").format(size / (1024.0 * 1024.0))) } ?: item.versionName, style = MaterialTheme.typography.titleMedium)
                        if (item.notes.isNotBlank()) UpdateReleaseNotes(item.notes, item.source.releases + "/", ::openLink)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((name, source) in listOf("CNB" to UpdateRepository.cnb, "GitHub" to UpdateRepository.github)) {
                            BrowserTextButton(onClick = { openLink(source.releases) }) {
                                Text(stringResource(R.string.project_releases_link, name))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (!busy) {
                    val item = release
                    val file = apk
                    BrowserTextButton(onClick = {
                        when {
                            item == null -> check()
                            file == null -> download(item, installAfterDownload)
                            !context.packageManager.canRequestPackageInstalls() -> {
                                allowed = false
                                message = permissionMessage(installAfterDownload)
                                try { authorization.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    "package:${context.packageName}".toUri())) }
                                catch (_: Exception) { message = permissionMessage(installAfterDownload) }
                            }
                            else -> install(file, item)
                        }
                    }) { Text(stringResource(when {
                        item == null -> R.string.update_check
                        file == null -> if (installAfterDownload) R.string.update_now else R.string.update_download
                        !allowed -> R.string.update_allow_source
                        else -> R.string.update_install
                    })) }
                }
            },
            dismissButton = { BrowserTextButton(onClick = onDismiss) {
                Text(stringResource(if (busy) R.string.action_cancel else R.string.ui_close))
            } },
        )
    }
}

private fun permissionMessage(installAfterDownload: Boolean): Int =
    if (installAfterDownload) R.string.update_permission_needed_auto else R.string.update_permission_needed

/** Opens a release/link outside the app; false means the device could not hand it off. */
internal fun launchUpdateLink(context: android.content.Context, url: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    true
} catch (_: Exception) {
    false
}
