package com.purebrowser.migration

import androidx.compose.ui.graphics.luminance
import android.provider.OpenableColumns
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import com.purebrowser.backup.ExportNotice
import com.purebrowser.backup.SettingsDocuments
import com.purebrowser.backup.SettingsExportResultDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.ui.components.BrowserPrimaryButton
import com.purebrowser.ui.components.BrowserSecondaryButton
import com.purebrowser.ui.components.BrowserTextButton
import com.purebrowser.ui.settings.settingsGroupTitle
import com.purebrowser.ui.theme.PureBrowserTheme
import com.purebrowser.migration.PackageMigrationModel.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** System install/uninstall confirmations remain visible; all file handling stays local. */
class PackageMigrationActivity : ComponentActivity() {
    private lateinit var model: PackageMigrationModel
    private lateinit var documents: SettingsDocuments
    private var savedName by androidx.compose.runtime.mutableStateOf("")
    private var exportNotice by androidx.compose.runtime.mutableStateOf<ExportNotice?>(null)
    private val install = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.installationReturned()
    }
    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (packageManager.canRequestPackageInstalls()) installNew()
    }
    private val uninstall = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Cancellation leaves the old app in place; the user can continue normally.
        if (!PackageMigration.trustedPeer(this, PackageMigration.OLD)) model.beginBrowsing()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        model = ViewModelProvider(this)[PackageMigrationModel::class.java]
        savedName = savedInstanceState?.getString("exported_name").orEmpty()
        exportNotice = savedInstanceState?.getString("exported_notice")?.let { output ->
            val missing = savedInstanceState.getStringArrayList("exported_missing").orEmpty()
            val failed = if (savedInstanceState.containsKey("exported_failed")) {
                savedInstanceState.getStringArrayList("exported_failed").orEmpty()
            } else missing
            ExportNotice(Uri.parse(output), missing, failed)
        }
        documents = SettingsDocuments(this, lifecycleScope, {
            withContext(Dispatchers.IO) { PackageMigration.snapshotTabs(this@PackageMigrationActivity) }
        }, { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }, model.passwords, ::onExported)
        setContent {
            val preferences = androidx.compose.runtime.remember(model.stage) {
                com.purebrowser.data.BrowserPreferencesRepository(this).load()
            }
            PureBrowserTheme(themeMode = preferences.theme) {
                val lightBars = MaterialTheme.colorScheme.surface.luminance() > .5f
                androidx.compose.runtime.SideEffect {
                    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                val stage = model.stage
                val oldAppInstalled = androidx.compose.runtime.remember(stage) {
                    PackageMigration.trustedPeer(this@PackageMigrationActivity, PackageMigration.OLD)
                }
                BackHandler(stage == Stage.REPLACE) { model.beginBrowsing() }
                LaunchedEffect(stage) {
                    when (stage) {
                        Stage.OPEN -> openBrowser()
                        Stage.INSTALL -> if (model.autoInstall) {
                            model.autoInstall = false
                            installNew()
                        }
                        Stage.TRANSFER -> dispatchHandoff()
                        else -> Unit
                    }
                }
                LaunchedEffect(stage, model.autoUninstall) {
                    if (stage == Stage.DONE && model.autoUninstall) {
                        model.autoUninstall = false
                        removeOld()
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState())
                        .padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Text(stringResource(R.string.package_migration_title), style = MaterialTheme.typography.headlineSmall)
                        val message = when (stage) {
                            Stage.MANUAL -> if (model.hasUnconfirmedReceiver) R.string.package_migration_manual_check else R.string.package_migration_manual
                            Stage.INSTALL -> if (model.skipped) R.string.package_migration_skip_notice else R.string.package_migration_explanation
                            Stage.CHECKING -> R.string.package_migration_receiving
                            Stage.PREPARING -> R.string.package_migration_preparing
                            Stage.EXTRACTING -> R.string.package_migration_extracting
                            Stage.IMPORTING -> R.string.package_migration_importing
                            Stage.REPLACE -> R.string.package_migration_replace
                            Stage.DONE -> R.string.package_migration_done
                            Stage.UNCONFIRMED -> R.string.package_migration_unconfirmed
                            else -> null
                        }
                        if (message != null) Text(stringResource(message))
                        if (stage in listOf(Stage.CHECKING, Stage.PREPARING, Stage.EXTRACTING, Stage.IMPORTING))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        when (stage) {
                            Stage.MANUAL -> {
                                if (savedName.isNotEmpty()) Text(stringResource(R.string.package_migration_saved, savedName))
                                BrowserPrimaryButton(documents::exportFile) { Text(stringResource(R.string.package_migration_save)) }
                                if (PackageMigration.newAppReady(this@PackageMigrationActivity)) {
                                    BrowserSecondaryButton(::openNewApp) { Text(stringResource(R.string.package_migration_open)) }
                                }
                            }
                            Stage.INSTALL -> BrowserPrimaryButton(::installNew) {
                                Text(stringResource(if (model.skipped) R.string.package_migration_skip else R.string.package_migration_install))
                            }
                            Stage.TRANSFER -> BrowserPrimaryButton(::dispatchHandoff) { Text(stringResource(R.string.package_migration_continue)) }
                            Stage.REPLACE -> {
                                BrowserPrimaryButton(model::replace) { Text(stringResource(R.string.package_migration_replace_action)) }
                                BrowserSecondaryButton(model::beginBrowsing) { Text(stringResource(R.string.action_cancel)) }
                            }
                            Stage.DONE, Stage.UNCONFIRMED -> {
                                BrowserPrimaryButton(model::beginBrowsing) { Text(stringResource(R.string.package_migration_open)) }
                                if (oldAppInstalled) BrowserSecondaryButton(::removeOld) { Text(stringResource(R.string.package_migration_remove)) }
                            }
                            Stage.PREPARE_FAILED, Stage.INSTALL_FAILED -> {
                                Text(model.error, color = MaterialTheme.colorScheme.error)
                                if (stage == Stage.PREPARE_FAILED) Text(stringResource(R.string.package_migration_skip_notice))
                                if (savedName.isNotEmpty()) Text(stringResource(R.string.package_migration_saved, savedName))
                                BrowserPrimaryButton(model::retry) { Text(stringResource(R.string.package_migration_retry)) }
                                if (stage == Stage.PREPARE_FAILED) BrowserSecondaryButton(model::skipMigration) {
                                    Text(stringResource(R.string.package_migration_skip))
                                }
                                if (stage == Stage.PREPARE_FAILED || !model.delivered) {
                                    BrowserSecondaryButton(documents::exportFile) { Text(stringResource(R.string.package_migration_save)) }
                                }
                            }
                            Stage.RETRYABLE, Stage.INCOMPLETE -> {
                                Text(model.error.ifEmpty { stringResource(R.string.package_migration_failed) }, color = MaterialTheme.colorScheme.error)
                                val names = model.unmigratedGroups.map { stringResource(groupLabel(it)) }.distinct()
                                if (names.isNotEmpty()) {
                                    Text(stringResource(R.string.package_migration_failed_groups,
                                        names.joinToString(stringResource(R.string.package_migration_group_separator))))
                                } else Text(stringResource(if (stage == Stage.RETRYABLE) R.string.package_migration_none
                                    else R.string.package_migration_unknown))
                                Text(stringResource(R.string.package_migration_uninstall_warning))
                                if (stage == Stage.RETRYABLE) {
                                    BrowserPrimaryButton(model::retry) { Text(stringResource(R.string.package_migration_retry)) }
                                    BrowserSecondaryButton(model::beginBrowsing) { Text(stringResource(R.string.package_migration_keep_old)) }
                                } else BrowserPrimaryButton(model::beginBrowsing) { Text(stringResource(R.string.package_migration_keep_old)) }
                                if (oldAppInstalled) BrowserTextButton(::removeOld, destructive = true) {
                                    Text(stringResource(R.string.package_migration_remove))
                                }
                            }
                            Stage.OPEN -> BrowserPrimaryButton(::openBrowser) { Text(stringResource(R.string.package_migration_open)) }
                            else -> Unit
                        }
                        documents.Dialogs()
                        model.passwords.Dialogs()
                        exportNotice?.let { notice ->
                            SettingsExportResultDialog(notice, onViewFile = { viewExport(notice.output) },
                                onDismiss = { exportNotice = null })
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!documents.hasActiveExport) model.refreshDelivered()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exported_name", savedName)
        exportNotice?.let { notice ->
            outState.putString("exported_notice", notice.output.toString())
            outState.putStringArrayList("exported_missing", ArrayList(notice.missingGroups))
            outState.putStringArrayList("exported_failed", ArrayList(notice.failedGroups))
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            documents.clearSensitiveState()
            model.passwords.clear()
            (application as App).lockPasswords()
            exportNotice = null
        }
        super.onStop()
    }

    /**
     * SettingsDocuments hands over the finished document; when it passes the complete
     * [ExportNotice], partial results also list the groups left out and the groups saved.
     */
    private suspend fun onExported(notice: ExportNotice) {
        val request = documents.currentExport
        val name = displayName(notice.output)
        // The query can outlive the window; only a still current request may publish its name.
        if (!documents.isCurrentExport(request)) return
        savedName = name
        exportNotice = notice
    }

    /** A completed write keeps its file and name even if the window is going away. */
    private suspend fun displayName(uri: Uri): String = withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (_: RuntimeException) { null }
        }
    } ?: uri.lastPathSegment.orEmpty()

    private fun viewExport(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/json")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.settings_backup_failed, Toast.LENGTH_LONG).show()
        }
        catch (_: SecurityException) {
            Toast.makeText(this, R.string.settings_backup_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun actionFailed() {
        Toast.makeText(this, R.string.package_migration_action_failed, Toast.LENGTH_LONG).show()
    }

    private fun openBrowser() {
        try {
            check(PackageMigration.trustedPeer(this, PackageMigration.NEW))
            val browser = requireNotNull(packageManager.getLaunchIntentForPackage(PackageMigration.NEW))
            if (PackageMigration.preferences(this).getBoolean("restore_tabs", false)) {
                browser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(browser)
            finish()
        } catch (_: Exception) { actionFailed() }
    }

    private fun openNewApp() {
        try {
            check(PackageMigration.trustedPeer(this, PackageMigration.NEW))
            val browser = requireNotNull(packageManager.getLaunchIntentForPackage(PackageMigration.NEW))
            startActivity(browser)
        } catch (_: Exception) { actionFailed() }
    }

    private fun installNew() {
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            val file = model.apk?.takeIf { it.isFile }
            if (file == null) {
                model.reextractApk()
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", file)
            install.launch(Intent(Intent.ACTION_INSTALL_PACKAGE).setData(uri)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { actionFailed() }
    }

    private fun dispatchHandoff() {
        if (!model.delivered) {
            model.markHandoffStarted()
            if (openNew()) model.handoffDispatched()
        } else {
            openNew()
        }
    }

    private fun openNew(): Boolean {
        return try {
            val target = PackageMigration.receiver(this) ?: run {
                model.installationReturned()
                return false
            }
            startActivity(target
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            true
        } catch (_: Exception) {
            actionFailed()
            false
        }
    }

    private fun removeOld() {
        try {
            if (!PackageMigration.trustedPeer(this, PackageMigration.OLD)) return model.beginBrowsing()
            uninstall.launch(Intent(Intent.ACTION_DELETE, Uri.parse("package:${PackageMigration.OLD}"))
                .putExtra(Intent.EXTRA_RETURN_RESULT, true))
        } catch (_: Exception) { actionFailed() }
    }
}

/** Keep the more explicit uninstall warning labels, sharing group IDs with the import preview. */
internal fun groupLabel(id: String): Int = when (val title = settingsGroupTitle(id)) {
    R.string.settings_group_browser -> R.string.package_migration_group_browser
    R.string.settings_group_home -> R.string.package_migration_group_home
    R.string.settings_group_search -> R.string.package_migration_group_search
    R.string.settings_group_downloads -> R.string.package_migration_group_downloads
    R.string.settings_group_filtering -> R.string.package_migration_group_filtering
    R.string.settings_group_sites -> R.string.package_migration_group_sites
    R.string.password_manager -> R.string.package_migration_group_passwords
    R.string.migration_group_library, R.string.settings_group_bookmarks, R.string.settings_group_history ->
        R.string.package_migration_group_library
    R.string.migration_group_shortcuts -> R.string.package_migration_group_shortcuts
    R.string.migration_group_scripts -> R.string.package_migration_group_scripts
    R.string.migration_group_preferences -> R.string.package_migration_group_preferences
    R.string.migration_group_tabs -> R.string.package_migration_group_tabs
    R.string.migration_group_download_records -> R.string.package_migration_group_download_records
    R.string.migration_group_language -> R.string.package_migration_group_language
    else -> title ?: R.string.package_migration_group_other
}
