package com.greenart7c3.citrine.ui.settings

import android.content.res.Resources
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.server.NsiteInfo
import com.greenart7c3.citrine.service.NsiteManager
import com.greenart7c3.citrine.ui.StoragePickerHelper
import com.greenart7c3.citrine.ui.components.NsiteRow
import com.greenart7c3.citrine.ui.components.WebAppInput
import com.greenart7c3.citrine.ui.components.WebAppRow
import com.greenart7c3.citrine.ui.copyToClipboard

private fun formatNsiteFeedback(resources: Resources, feedback: NsiteActionFeedback): String = when (feedback) {
    NsiteActionFeedback.AllUpToDate -> resources.getString(R.string.nsite_all_up_to_date)
    NsiteActionFeedback.CheckFailed -> resources.getString(R.string.nsite_update_check_failed)
    is NsiteActionFeedback.UpdatesFound -> resources.getString(R.string.nsite_updates_found, feedback.count)
    is NsiteActionFeedback.Updated -> resources.getString(R.string.nsite_installed, feedback.displayName)
    is NsiteActionFeedback.UpdateFailed -> {
        val base = resources.getString(R.string.nsite_install_failed, feedback.displayName)
        if (feedback.reason.isNotBlank()) "$base: ${feedback.reason}" else base
    }
}

@Composable
fun WebClientsSettingsScreen(
    storageHelper: StoragePickerHelper,
    onApplyChanges: () -> Unit,
    onBrowseNsites: () -> Unit,
    onNsiteRelays: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: WebClientsSettingsViewModel = viewModel(factory = WebClientsSettingsViewModel.factory(LocalContext.current.applicationContext)),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val nsites by NsiteManager.installedNsites.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.reloadNsites()
        viewModel.feedback.collect { event ->
            Toast.makeText(context, formatNsiteFeedback(resources, event), Toast.LENGTH_SHORT).show()
        }
    }

    Surface(modifier) {
        storageHelper.onFolderSelected = { _, folder ->
            viewModel.addWebClient(folder.uri.toString())
        }

        Column(modifier = Modifier.fillMaxSize()) {
            LazyColumn(modifier = Modifier.weight(1f)) {
                webClientItems(
                    webPath = viewModel.webPath,
                    onWebPathChange = { viewModel.webPath = it },
                    onAdd = { nameNotBlankResource ->
                        if (viewModel.webPath.text.isBlank()) {
                            Toast.makeText(context, nameNotBlankResource, Toast.LENGTH_SHORT).show()
                        } else {
                            storageHelper.openFolderPicker()
                        }
                    },
                    paths = viewModel.webClients.keys.toList(),
                    onOpen = { item -> openLocalNsiteUrl(context, item.removePrefix("/")) },
                    onDelete = viewModel::removeWebClient,
                )
                nsiteHeaderItem(
                    hasInstalledNsites = nsites.isNotEmpty(),
                    isCheckingUpdates = viewModel.isCheckingUpdates,
                    onBrowseNsites = onBrowseNsites,
                    onCheckForUpdates = viewModel::checkForUpdates,
                    onNsiteRelays = onNsiteRelays,
                )
                nsiteItems(
                    nsites = nsites,
                    updatesAvailable = viewModel.updatesAvailable,
                    updatingAddresses = viewModel.updatingAddresses,
                    onOpen = { nsite -> openLocalNsiteUrl(context, nsite.folderName) },
                    onToggleAutoUpdate = viewModel::setAutoUpdate,
                    onUpdate = viewModel::applyUpdate,
                    onDelete = viewModel::deleteNsite,
                    onCopyUrl = { url -> copyToClipboard(scope, clipboard, url) },
                )
            }

            SettingsApplyBar(enabled = !viewModel.isLoading, onApply = { viewModel.applyChanges(onApplyChanges) })
        }
    }
}

private fun LazyListScope.webClientItems(
    webPath: TextFieldValue,
    onWebPathChange: (TextFieldValue) -> Unit,
    onAdd: (nameNotBlankMessage: String) -> Unit,
    paths: List<String>,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    item(key = "web_app_input", contentType = "input") {
        val nameNotBlankResource = stringResource(R.string.name_cannot_be_blank)
        WebAppInput(
            value = webPath,
            onValueChange = onWebPathChange,
            onAdd = { onAdd(nameNotBlankResource) },
        )
    }
    items(
        items = paths,
        key = { it },
        contentType = { "web_client" },
    ) { item ->
        WebAppRow(
            onOpenWebApp = { onOpen(item) },
            onDelete = { onDelete(item) },
            item = item,
        )
    }
}

private fun LazyListScope.nsiteHeaderItem(
    hasInstalledNsites: Boolean,
    isCheckingUpdates: Boolean,
    onBrowseNsites: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onNsiteRelays: () -> Unit,
) {
    item(key = "nsite_header", contentType = "header") {
        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
        Text(
            stringResource(R.string.nsites),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(onClick = onBrowseNsites) {
                Text(stringResource(R.string.browse_nsites))
            }
            FilledTonalButton(onClick = onNsiteRelays) {
                Text(stringResource(R.string.nsite_relays))
            }
        }
        if (hasInstalledNsites) {
            TextButton(
                onClick = onCheckForUpdates,
                enabled = !isCheckingUpdates,
            ) {
                if (isCheckingUpdates) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.nsite_checking_updates))
                } else {
                    Text(stringResource(R.string.check_for_updates))
                }
            }
        }
    }
}

private fun LazyListScope.nsiteItems(
    nsites: List<NsiteInfo>,
    updatesAvailable: Set<String>,
    updatingAddresses: Set<String>,
    onOpen: (NsiteInfo) -> Unit,
    onToggleAutoUpdate: (address: String, enabled: Boolean) -> Unit,
    onUpdate: (address: String) -> Unit,
    onDelete: (address: String) -> Unit,
    onCopyUrl: (String) -> Unit,
) {
    items(
        items = nsites,
        key = { it.address },
        contentType = { "nsite" },
    ) { nsite ->
        NsiteRow(
            nsite = nsite,
            updateAvailable = updatesAvailable.contains(nsite.address),
            isUpdating = updatingAddresses.contains(nsite.address),
            onOpen = { onOpen(nsite) },
            onToggleAutoUpdate = { enabled -> onToggleAutoUpdate(nsite.address, enabled) },
            onUpdate = { onUpdate(nsite.address) },
            onDelete = { onDelete(nsite.address) },
            onCopyUrl = onCopyUrl,
        )
    }
}
