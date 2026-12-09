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
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.service.LocalPreferences
import com.greenart7c3.citrine.service.NsiteManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

class WebClientsSettingsViewModel(private val appContext: Context) : ViewModel() {
    var isLoading by mutableStateOf(false)
        private set
    var isCheckingUpdates by mutableStateOf(false)
        private set
    var webPath by mutableStateOf(TextFieldValue(""))
    var webClients by mutableStateOf<Map<String, String>>(Settings.webClients.toMap())
        private set
    var updatesAvailable by mutableStateOf<Set<String>>(emptySet())
        private set
    var updatingAddresses by mutableStateOf<Set<String>>(emptySet())
        private set

    private val _feedback = MutableSharedFlow<NsiteActionFeedback>(extraBufferCapacity = 4)
    val feedback: SharedFlow<NsiteActionFeedback> = _feedback.asSharedFlow()

    /** Serves the picked folder at the typed path and clears the path field. */
    fun addWebClient(folderUri: String) {
        val path = if (webPath.text.startsWith("/")) webPath.text else "/${webPath.text}"
        webClients = webClients + (path to folderUri)
        webPath = TextFieldValue("")
    }

    fun removeWebClient(path: String) {
        webClients = webClients - path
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

    /** Writes the edited web clients to [Settings] and persists them. */
    fun applyChanges(onApplyChanges: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            isLoading = true
            Settings.webClients = webClients.toMutableMap()
            LocalPreferences.saveSettingsToEncryptedStorage(Settings, appContext)
            onApplyChanges()
            delay(1500)
            isLoading = false
        }
    }

    companion object {
        fun factory(appContext: Context): ViewModelProvider.Factory = viewModelFactory {
            initializer { WebClientsSettingsViewModel(appContext) }
        }
    }
}
