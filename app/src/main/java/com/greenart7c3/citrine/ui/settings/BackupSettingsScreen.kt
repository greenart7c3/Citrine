package com.greenart7c3.citrine.ui.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewmodel.compose.viewModel
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.ui.StoragePickerHelper
import com.greenart7c3.citrine.ui.components.SettingsRow
import com.greenart7c3.citrine.ui.components.SwitchSettingRow
import com.greenart7c3.citrine.ui.components.TitleExplainer
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun BackupSettingsScreen(
    storageHelper: StoragePickerHelper,
    onApplyChanges: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BackupSettingsViewModel = viewModel(factory = BackupSettingsViewModel.factory(LocalContext.current.applicationContext)),
) {
    val context = LocalContext.current
    val folderLabel = rememberFolderDisplayName(viewModel.autoBackupFolder)

    DisposableEffect(storageHelper, viewModel) {
        val onFolderSelected: (Int, DocumentFile) -> Unit = { _, folder ->
            viewModel.enableAutoBackup(folder.uri.toString())
        }
        storageHelper.onFolderSelected = onFolderSelected
        onDispose {
            if (storageHelper.onFolderSelected === onFolderSelected) {
                storageHelper.onFolderSelected = null
            }
        }
    }

    Surface(modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            LazyColumn(modifier = Modifier.weight(1f)) {
                autoBackupToggleItem(
                    autoBackup = viewModel.autoBackup,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            viewModel.disableAutoBackup()
                        } else if (!viewModel.enableWithExistingFolder()) {
                            storageHelper.openFolderPicker()
                        }
                    },
                )
                if (viewModel.autoBackup) {
                    backupFolderItem(folderLabel = folderLabel, onChangeFolder = storageHelper::openFolderPicker)
                    backupFrequencyItem(selectedInterval = viewModel.autoBackupInterval, onSelect = viewModel::selectInterval)
                    oldBackupsRetentionItems(
                        deleteOldBackups = viewModel.deleteOldBackups,
                        onDeleteOldBackupsChange = { viewModel.deleteOldBackups = it },
                        backupsToKeep = viewModel.backupsToKeep,
                        onBackupsToKeepChange = { viewModel.backupsToKeep = it },
                    )
                }
            }

            SettingsApplyBar(
                enabled = !viewModel.isLoading,
                onApply = {
                    viewModel.applyChanges(onApplyChanges)?.let { error ->
                        Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}

@Composable
private fun rememberFolderDisplayName(folderUri: String): String {
    val context = LocalContext.current
    val folderLabel by produceState(
        initialValue = fallbackFolderDisplayName(folderUri),
        key1 = folderUri,
        key2 = context,
    ) {
        value = fallbackFolderDisplayName(folderUri)
        if (folderUri.isNotBlank()) {
            val resolved = withContext(Dispatchers.IO) {
                resolveDocumentFolderName(context, folderUri)
            }
            if (!resolved.isNullOrBlank()) {
                value = resolved
            }
        }
    }
    return folderLabel
}

private fun LazyListScope.autoBackupToggleItem(
    autoBackup: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    item {
        SwitchSettingRow(
            title = stringResource(R.string.auto_backup),
            description = stringResource(R.string.auto_backup_description),
            checked = autoBackup,
            onCheckedChange = onCheckedChange,
        )
    }
}

private fun LazyListScope.backupFolderItem(
    folderLabel: String,
    onChangeFolder: () -> Unit,
) {
    item {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(text = stringResource(R.string.backup_folder))
                if (folderLabel.isNotBlank()) {
                    Text(
                        text = folderLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = onChangeFolder) {
                Text(text = stringResource(R.string.change_folder))
            }
        }
    }
}

private fun LazyListScope.backupFrequencyItem(
    selectedInterval: BackupInterval,
    onSelect: (Int) -> Unit,
) {
    item {
        val intervalItems = BackupInterval.entries
            .map { TitleExplainer(stringResource(it.labelRes)) }
            .toImmutableList()
        val selectedIndex = BackupInterval.entries.indexOf(selectedInterval).coerceAtLeast(0)
        SettingsRow(
            name = R.string.backup_frequency,
            description = R.string.backup_frequency_description,
            selectedItems = intervalItems,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}

private fun LazyListScope.oldBackupsRetentionItems(
    deleteOldBackups: Boolean,
    onDeleteOldBackupsChange: (Boolean) -> Unit,
    backupsToKeep: TextFieldValue,
    onBackupsToKeepChange: (TextFieldValue) -> Unit,
) {
    item {
        SwitchSettingRow(
            title = stringResource(R.string.delete_old_backups),
            description = stringResource(R.string.delete_old_backups_description),
            checked = deleteOldBackups,
            onCheckedChange = onDeleteOldBackupsChange,
        )
    }
    if (deleteOldBackups) {
        item {
            OutlinedTextField(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                value = backupsToKeep,
                onValueChange = onBackupsToKeepChange,
                label = { Text(stringResource(R.string.backups_to_keep)) },
                supportingText = { Text(stringResource(R.string.backups_to_keep_description)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
    }
}

private fun fallbackFolderDisplayName(folderUri: String): String {
    if (folderUri.isBlank()) return ""
    val parsedUri = runCatching { folderUri.toUri() }.getOrNull() ?: return folderUri
    val lastSegment = parsedUri.lastPathSegment
    return lastSegment?.substringAfterLast(':')?.ifBlank { lastSegment } ?: folderUri
}

private fun resolveDocumentFolderName(context: Context, folderUri: String): String? {
    val parsedUri = runCatching { folderUri.toUri() }.getOrNull() ?: return null
    return runCatching { DocumentFile.fromTreeUri(context, parsedUri)?.name }.getOrNull()
}
