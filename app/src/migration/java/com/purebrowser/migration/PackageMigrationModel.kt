package com.purebrowser.migration

import android.app.Application
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.purebrowser.App
import com.purebrowser.R
import com.purebrowser.backup.ApplyResult
import com.purebrowser.password.PasswordAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The activity can rotate or leave for the installer without restarting a data import. */
class PackageMigrationModel(application: Application) : AndroidViewModel(application) {
    enum class Stage {
        CHECKING, PREPARING, PREPARE_FAILED, EXTRACTING, INSTALL, INSTALL_FAILED, MANUAL, TRANSFER,
        REPLACE, IMPORTING, RETRYABLE, INCOMPLETE, UNCONFIRMED, DONE, OPEN,
    }
    private val app = application as App
    private val prefs = PackageMigration.preferences(app)
    var stage by mutableStateOf(Stage.CHECKING); private set
    var error by mutableStateOf(""); private set
    var apk: File? = null; private set
    var autoInstall by mutableStateOf(false)
    var autoUninstall by mutableStateOf(false)
    val skipped get() = prefs.getBoolean("skipped", false)
    val delivered get() = prefs.getBoolean("delivered", false)
    val hasUnconfirmedReceiver: Boolean
        get() = !delivered && !skipped && PackageMigration.receiver(app) != null
    var unmigratedGroups by mutableStateOf<List<String>>(emptyList()); private set
    private var metadata: Bundle? = null
    private var receiving = false
    private var busy = false
    val passwords = PasswordAccess(app, viewModelScope, app.passwords) { fail(it) }

    init {
        when (app.packageName) {
            PackageMigration.OLD -> prepare()
            PackageMigration.NEW -> when {
                prefs.getBoolean("finished_ui", false) -> stage = Stage.OPEN
                prefs.contains("imported") -> stage = Stage.DONE
                else -> checkReceiver()
            }
            else -> stage = Stage.OPEN
        }
    }

    private fun fail(message: String) {
        error = message
        busy = false
        stage = when (stage) {
            Stage.PREPARING -> {
                prefs.edit().putBoolean("prepare_failed", true).apply()
                Stage.PREPARE_FAILED
            }
            Stage.EXTRACTING -> Stage.INSTALL_FAILED
            Stage.CHECKING, Stage.IMPORTING -> Stage.RETRYABLE
            else -> stage
        }
    }

    private fun operation(authenticate: Boolean = false, onSuccess: () -> Unit = {}, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        val execute: suspend () -> Unit = execute@{
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                Log.w("PackageMigration", "Local migration failed", exception)
                fail(app.getString(R.string.package_migration_failed))
                return@execute
            } finally { busy = false }
            onSuccess()
        }
        if (authenticate) passwords.run(onCancel = { fail(app.getString(R.string.package_migration_cancelled)) }, action = execute)
        else viewModelScope.launch { execute() }
    }

    fun retry() {
        if (busy) return
        when (stage) {
            Stage.PREPARE_FAILED -> prepare(retry = true)
            Stage.INSTALL_FAILED -> prepare()
            Stage.INSTALL -> if (apk?.isFile != true) install()
            Stage.RETRYABLE -> if (metadata == null) checkReceiver() else receive()
            else -> Unit
        }
    }

    fun reextractApk() {
        if (stage == Stage.INSTALL && !busy && apk?.isFile != true) {
            install(autoTrigger = true)
        }
    }

    fun markHandoffStarted() {
        if (app.packageName == PackageMigration.OLD && !delivered) {
            PackageMigration.markHandoffStarted(app)
        }
    }

    fun handoffDispatched() {
        if (app.packageName == PackageMigration.OLD && stage == Stage.TRANSFER && !delivered) {
            stage = Stage.MANUAL
        }
    }

    fun refreshDelivered() {
        if (app.packageName == PackageMigration.OLD && stage == Stage.MANUAL && delivered) {
            installationReturned()
        }
    }

    private fun prepare(retry: Boolean = false) {
        val delivered = prefs.getBoolean("delivered", false)
        val hasReceiver = PackageMigration.receiver(app) != null
        when {
            // A finished handoff opens the new app (receiver DONE or upgraded regular release);
            // an unconfirmed handoff that was skipped, lacks a receiver, or already started stays
            // in MANUAL so the user can inspect the new app or manually export a backup.
            PackageMigration.newAppReady(app) && !delivered &&
                (skipped || !hasReceiver || PackageMigration.handoffStarted(app)) -> stage = Stage.MANUAL
            skipped || delivered || PackageMigration.pending(app) != null -> install()
            !retry && prefs.getBoolean("prepare_failed", false) -> {
                error = app.getString(R.string.package_migration_failed)
                stage = Stage.PREPARE_FAILED
            }
            else -> {
                stage = Stage.PREPARING
                operation(authenticate = true, onSuccess = { install() }) {
                    withContext(Dispatchers.IO) { PackageMigration.prepare(app) }
                }
            }
        }
    }

    fun skipMigration() {
        if (stage == Stage.PREPARE_FAILED && !busy) install(skip = true)
    }

    private fun install(skip: Boolean = false, autoTrigger: Boolean = false) {
        stage = Stage.EXTRACTING
        operation {
            apk = withContext(Dispatchers.IO) {
                if (skip) PackageMigration.skip(app)
                if (PackageMigration.newAppReady(app)) null else PackageMigration.embeddedApk(app)
            }
            installationReturned()
            autoInstall = (skip || autoTrigger) && stage == Stage.INSTALL
        }
    }

    fun installationReturned() {
        val delivered = prefs.getBoolean("delivered", false)
        val hasReceiver = PackageMigration.receiver(app) != null
        stage = when {
            !PackageMigration.newAppReady(app) -> Stage.INSTALL
            skipped -> Stage.OPEN
            hasReceiver && (delivered || !PackageMigration.handoffStarted(app)) -> Stage.TRANSFER
            delivered -> Stage.OPEN
            else -> Stage.MANUAL
        }
    }

    private fun checkReceiver() {
        stage = Stage.CHECKING
        operation(onSuccess = { if (stage == Stage.CHECKING) receive() }) {
            if (!receiving) receiving = withContext(Dispatchers.IO) { PackageMigration.beginReceiving(app) }
            if (!receiving) {
                stage = Stage.OPEN
            } else {
                val item = withContext(Dispatchers.IO) {
                    check(PackageMigration.bridgeReady(app))
                    requireNotNull(app.contentResolver.call(PackageMigration.URI, "pending", null, null))
                }
                if (PackageMigration.hasBrowserData(app)) stage = Stage.REPLACE
                metadata = item
            }
        }
    }

    fun replace() {
        if (stage == Stage.REPLACE && !busy) receive()
    }

    private fun receive() {
        stage = Stage.IMPORTING
        unmigratedGroups = emptyList()
        operation(authenticate = true) {
            val item = requireNotNull(metadata)
            val digest = requireNotNull(item.getString("digest"))
            var writing = false
            var result: ApplyResult? = null
            var acknowledged = false
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    val backup = PackageMigration.readBackup(app, item)
                    val prepared = app.passwords.prepareImport(requireNotNull(backup.passwords))
                    // A thrown apply can have written data even if no group reported success.
                    writing = true
                    val outcome = app.settingsTransfer.apply(backup.copy(passwords = null), prepared)
                    result = outcome
                    acknowledged = PackageMigration.finishReceiving(app, outcome, digest) {
                        if (PackageMigration.bridgeReady(app)) app.contentResolver.call(PackageMigration.URI, "complete", it, null)
                        else null
                    }
                }
            } finally {
                val outcome = result
                unmigratedGroups = outcome?.unmigrated.orEmpty()
                stage = receptionStage(writing, outcome, acknowledged)
                autoUninstall = acknowledged
            }
        }
    }

    internal companion object {
        fun receptionStage(writing: Boolean, outcome: ApplyResult?, acknowledged: Boolean): Stage = when {
            !writing || outcome?.rejectedBeforeWrite == true -> Stage.RETRYABLE
            outcome == null || outcome.unmigrated.isNotEmpty() -> Stage.INCOMPLETE
            acknowledged -> Stage.DONE
            else -> Stage.UNCONFIRMED
        }
    }

    fun beginBrowsing() {
        if (busy) return
        prefs.edit().putBoolean("finished_ui", true).apply()
        stage = Stage.OPEN
    }
}
