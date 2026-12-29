package com.greenart7c3.citrine.ui.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.NsiteInfo
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.server.normalizeWebClientName
import com.greenart7c3.citrine.service.CustomWebSocketService
import com.greenart7c3.citrine.service.LocalPreferences
import com.greenart7c3.citrine.service.NsiteManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

sealed interface NsiteActionFeedback {
    data object AllUpToDate : NsiteActionFeedback
    data object CheckFailed : NsiteActionFeedback
    data class UpdatesFound(val count: Int) : NsiteActionFeedback
    data class Updated(val displayName: String) : NsiteActionFeedback
    data class UpdateFailed(val displayName: String, val reason: String) : NsiteActionFeedback
}

sealed interface WebClientNameValidation {
    data class Valid(val normalizedName: String) : WebClientNameValidation
    data object Blank : WebClientNameValidation
    data object Invalid : WebClientNameValidation
}

internal interface WebClientActions {
    fun currentWebClients(): Map<String, String>
    fun updateInMemory(webClients: Map<String, String>)
    fun persist()
    fun startServer(key: String, uri: String)
    fun stopServer(key: String)
    fun installedNsites(): List<NsiteInfo>
}

internal class WebClientMutationQueue {
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)

    fun enqueue(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        mutation: () -> Unit,
    ) {
        if (started.compareAndSet(false, true)) {
            scope.launch(dispatcher) {
                for (op in queue) {
                    try {
                        op()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(Citrine.TAG, "Failed to apply web client mutation", e)
                    }
                }
            }
        }
        queue.trySend(mutation)
    }
}

private class DefaultWebClientActions(private val appContext: Context) : WebClientActions {
    override fun currentWebClients(): Map<String, String> = Settings.webClients.toMap()

    override fun updateInMemory(webClients: Map<String, String>) {
        Settings.webClients = ConcurrentHashMap(webClients)
    }

    override fun persist() {
        LocalPreferences.saveSettingsToEncryptedStorage(Settings, appContext)
    }

    override fun startServer(key: String, uri: String) {
        CustomWebSocketService.server?.startWebClientServer(key, uri)
    }

    override fun stopServer(key: String) {
        CustomWebSocketService.server?.stopWebClientServer(key)
    }

    override fun installedNsites(): List<NsiteInfo> = NsiteManager.installedNsites.value
}

class WebClientsSettingsViewModel internal constructor(
    private val actions: WebClientActions,
    private val appScope: CoroutineScope,
    private val mutationQueue: WebClientMutationQueue = sharedMutationQueue,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    var isCheckingUpdates by mutableStateOf(false)
        private set
    var webPath by mutableStateOf(TextFieldValue(""))
    var webClients by mutableStateOf<Map<String, String>>(actions.currentWebClients())
        private set
    var updatesAvailable by mutableStateOf<Set<String>>(emptySet())
        private set
    var updatingAddresses by mutableStateOf<Set<String>>(emptySet())
        private set

    private val _feedback = MutableSharedFlow<NsiteActionFeedback>(extraBufferCapacity = 4)
    val feedback: SharedFlow<NsiteActionFeedback> = _feedback.asSharedFlow()

    fun validateWebClientName(rawName: String): WebClientNameValidation {
        if (rawName.isBlank()) return WebClientNameValidation.Blank
        val normalized = normalizeWebClientName(rawName) ?: return WebClientNameValidation.Invalid
        val collidesWithNsite = actions.installedNsites().any {
            it.folderName.equals(normalized, ignoreCase = true)
        }
        return if (collidesWithNsite) {
            WebClientNameValidation.Invalid
        } else {
            WebClientNameValidation.Valid(normalized)
        }
    }

    /** Persists the picked folder at the normalized name, starts serving it, and clears the input field. */
    fun addWebClient(rawName: String, folderUri: String): Boolean {
        val validation = validateWebClientName(rawName)
        if (validation !is WebClientNameValidation.Valid) return false
        val key = "/${validation.normalizedName}"
        val updated = webClients + (key to folderUri)
        webClients = updated
        webPath = TextFieldValue("")
        actions.updateInMemory(updated)
        mutationQueue.enqueue(appScope, ioDispatcher) {
            actions.persist()
        }
        mutationQueue.enqueue(appScope, ioDispatcher) {
            actions.startServer(key, folderUri)
        }
        return true
    }

    /** Stops serving the web client and removes it from persisted settings. */
    fun removeWebClient(path: String) {
        if (path !in webClients) return
        val updated = webClients - path
        webClients = updated
        actions.updateInMemory(updated)
        mutationQueue.enqueue(appScope, ioDispatcher) {
            actions.stopServer(path)
        }
        mutationQueue.enqueue(appScope, ioDispatcher) {
            actions.persist()
        }
    }

    /** Re-reads the installed nsites from [Settings], which other screens change. */
    fun reloadNsites() {
        NsiteManager.refreshInstalled()
    }

    fun checkForUpdates() {
        if (isCheckingUpdates) return
        viewModelScope.launch(Dispatchers.IO) {
            isCheckingUpdates = true
            try {
                val result = NsiteManager.checkForUpdates()
                val foundAddresses = result.updates.mapTo(HashSet()) { it.nsite.address }
                updatesAvailable = (updatesAvailable - result.checkedAddresses) + foundAddresses
                val event = when {
                    result.updates.isNotEmpty() -> NsiteActionFeedback.UpdatesFound(result.updates.size)
                    result.failedCount > 0 -> NsiteActionFeedback.CheckFailed
                    else -> NsiteActionFeedback.AllUpToDate
                }
                _feedback.tryEmit(event)
            } finally {
                isCheckingUpdates = false
            }
        }
    }

    fun setAutoUpdate(address: String, enabled: Boolean) {
        NsiteManager.setAutoUpdate(address, enabled)
    }

    fun applyUpdate(address: String) {
        if (address in updatingAddresses) return
        val displayName = NsiteManager.installedNsites.value.firstOrNull { it.address == address }?.displayName ?: address
        viewModelScope.launch(Dispatchers.IO) {
            updatingAddresses = updatingAddresses + address
            try {
                val result = NsiteManager.applyUpdateByAddress(address)
                if (result.isSuccess) {
                    updatesAvailable = updatesAvailable - address
                    _feedback.tryEmit(NsiteActionFeedback.Updated(displayName))
                } else {
                    _feedback.tryEmit(
                        NsiteActionFeedback.UpdateFailed(
                            displayName = displayName,
                            reason = result.exceptionOrNull()?.message.orEmpty(),
                        ),
                    )
                }
            } finally {
                updatingAddresses = updatingAddresses - address
            }
        }
    }

    fun deleteNsite(address: String) {
        NsiteManager.delete(address)
        updatesAvailable = updatesAvailable - address
    }

    companion object {
        private val sharedMutationQueue = WebClientMutationQueue()

        fun factory(appContext: Context, appScope: CoroutineScope): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                WebClientsSettingsViewModel(
                    actions = DefaultWebClientActions(appContext),
                    appScope = appScope,
                )
            }
        }
    }
}
