package com.purebrowser.validation

import android.app.Instrumentation
import android.content.ContextWrapper
import android.os.Bundle
import com.purebrowser.password.*
import com.purebrowser.backup.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Real Android Keystore and encrypted portability; isolated from the browser's own vault. */
internal class PasswordInstrumentation(private val runner: Instrumentation) {
    fun run() {
        val output = Bundle()
        var code = -1
        val keyAlias = "pure-browser-password-contracts"
        val directory = File(runner.targetContext.cacheDir, "password-contracts").apply { deleteRecursively(); mkdirs() }
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getNoBackupFilesDir() = directory
        }
        try {
            runBlocking {
                val store = PasswordStore(context, keyAlias)
                store.initialize()
                val entry = SavedPassword(origin = "https://accounts.example.test", username = "portable-user", password = "portable-secret")
                store.update { it.copy(entries = listOf(entry)) }
                check(!File(directory, "passwords.json").readText().contains(entry.password))
                val cold = PasswordStore(context, keyAlias)
                cold.initialize(); check(cold.snapshot().entries == listOf(entry))
                val vault = File(directory, "passwords.json")
                val recovery = File(directory, "passwords.json.bak")
                check(vault.renameTo(recovery))
                val recovered = PasswordStore(context, keyAlias)
                recovered.initialize(); check(recovered.snapshot().entries == listOf(entry))
                check(vault.isFile && !recovery.exists())
                cold.protect("master".toCharArray()); cold.lock()
                check(cold.state.value.data == null)
                cold.unlock("master".toCharArray()); cold.protect(null)
                val withoutMaster = PasswordStore(context, keyAlias)
                withoutMaster.initialize(); check(withoutMaster.snapshot().entries == listOf(entry))
                val backup = SettingsBackup(SettingsBackup.FORMAT_ID, 1, "test", "", BackupSettings(), passwords = withoutMaster.snapshot())
                val encoded = EncryptedBackup.encode(backup, "backup".toCharArray())
                check(!encoded.contains(entry.password) && !encoded.contains(entry.username))
                // Vault portability itself uses plain DTOs only inside an authenticated envelope.
                val envelope = JSONObject(encoded)
                val key = PasswordCrypto.derive("backup".toCharArray(), PasswordCrypto.decode(envelope.getString("salt")))
                val decoded = JSONObject(PasswordCrypto.open(envelope, key, "${EncryptedBackup.FORMAT}-1").toString(Charsets.UTF_8))
                val portable = PasswordDataCodec.decode(decoded.getJSONObject("passwords"))
                val prepared = withoutMaster.prepareImport(portable.copy(entries = portable.entries + entry.copy(id = "second", username = "second")))
                withoutMaster.applyImport(prepared)
                check(withoutMaster.snapshot().entries.size == 2)
                check(!withoutMaster.state.value.protected)
                val empty = withoutMaster.prepareImport(PasswordData())
                withoutMaster.applyImport(empty); check(withoutMaster.snapshot().entries.isEmpty())
            }
            output.putString("result", "PASS: Keystore persistence and atomic recovery, optional master enable/remove, encrypted portability, replacement and explicit empty vault")

        } catch (error: Throwable) {
            output.putString("failure", error.stackTraceToString()); code = 0
        } finally {
            directory.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
        }
        runner.finish(code, output)
    }
}
