package com.purebrowser.password

import android.content.Context
import androidx.compose.runtime.*
import com.purebrowser.R
import com.purebrowser.ui.password.SecretDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Activity-owned UI gate. The store and committed imports belong to the application. */
class PasswordAccess(private val context: Context, private val scope: CoroutineScope,
    val store: PasswordStore, private val message: (String) -> Unit) {
    var loadFailed by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private data class Pending(val generation: Int, val action: suspend () -> Unit, val onCancel: () -> Unit)
    private var pending by mutableStateOf<Pending?>(null)

    suspend fun initialize() {
        try { store.initialize(); loadFailed = false }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { loadFailed = true; throw error }
    }

    fun run(onCancel: () -> Unit = {}, allowUnreadable: Boolean = false, action: suspend () -> Unit) {
        val requestedGeneration = generation
        perform {
            try {
                initialize()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                // A manual partial backup needs the other groups to be offered when the vault
                // itself is damaged. Ordinary password actions still abort as before.
                if (allowUnreadable && loadFailed) {
                    if (generation != requestedGeneration) onCancel() else action()
                    return@perform
                }
                onCancel(); throw error
            }
            if (generation != requestedGeneration) onCancel()
            else if (store.state.value.data == null) {
                discardPending()
                pending = Pending(requestedGeneration, action, onCancel)
            } else action()
        }
    }

    suspend fun awaitUnlocked(): Boolean {
        val requestedGeneration = generation
        initialize()
        if (generation != requestedGeneration) return false
        if (store.state.value.data != null) return true
        val result = CompletableDeferred<Boolean>()
        discardPending()
        val mine = Pending(
            generation = requestedGeneration,
            action = { result.complete(true) },
            onCancel = { result.complete(false) },
        )
        pending = mine
        return try {
            result.await() && generation == requestedGeneration && store.state.value.data != null
        } finally {
            if (pending === mine) pending = null
            if (!result.isCompleted) result.cancel()
        }
    }

    fun perform(action: suspend () -> Unit) {
        scope.launch {
            try { action() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { message(context.getString(R.string.password_operation_failed)) }
        }
    }

    private fun discardPending() {
        val item = pending
        pending = null
        item?.onCancel?.invoke()
    }

    fun clear() { discardPending(); generation++ }

    @Composable fun Dialogs() {
        pending?.let { item ->
            SecretDialog(title = context.getString(R.string.password_unlock), confirm = false,
                onDismiss = ::discardPending, onSubmit = { password ->
                    store.unlock(password)
                    if (generation == item.generation && pending === item) {
                        pending = null
                        perform(item.action)
                    }
                })
        }
    }
}
