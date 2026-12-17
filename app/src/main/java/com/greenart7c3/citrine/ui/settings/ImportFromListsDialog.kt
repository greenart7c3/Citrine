package com.greenart7c3.citrine.ui.settings

import android.app.Activity
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Card
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import coil3.compose.SubcomposeAsyncImage
import coil3.request.ImageRequest
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.service.ListImporter
import com.greenart7c3.citrine.ui.components.IconRow
import com.vitorpamplona.quartz.nip55AndroidSigner.client.NostrSignerExternal
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Picker shown after a successful Amber login. Fetches the logged-in user's Nostr lists (follow,
 * mute, and NIP-51 curations), lets the user select an entire list at once or expand it to pick
 * individual pubkeys, and returns the selection via [onConfirm].
 */
@Composable
fun ImportFromListsDialog(
    signerPubkey: String,
    signerPackage: String,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val signer = rememberImportListsSigner(signerPubkey, signerPackage)

    val fetched = remember { FetchedLists() }
    var expandedId by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(signer) {
        fetched.load(signer)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false,
        ),
    ) {
        ConfigureFullScreenDialogWindow()
        ImportListsScaffold(
            fetched = fetched,
            expandedId = expandedId,
            onToggleExpand = { list, expanded -> expandedId = if (expanded) null else list.id },
            selected = selected,
            onToggleAll = { list -> selected = toggleEntireList(selected, list.pubkeys) },
            onTogglePubkey = { pubkey ->
                selected = if (pubkey in selected) selected - pubkey else selected + pubkey
            },
            onDismiss = onDismiss,
            onConfirm = { onConfirm(selected) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportListsScaffold(
    fetched: FetchedLists,
    expandedId: String?,
    onToggleExpand: (ListImporter.UserListEntry, Boolean) -> Unit,
    selected: Set<String>,
    onToggleAll: (ListImporter.UserListEntry) -> Unit,
    onTogglePubkey: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(text = stringResource(R.string.import_from_lists_title)) },
            )
        },
        bottomBar = {
            BottomAppBar {
                IconRow(
                    center = true,
                    title = stringResource(R.string.go_back),
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    onClick = onDismiss,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when {
                fetched.loading -> ImportListsLoading()
                fetched.error -> ImportListsMessage(message = stringResource(R.string.import_lists_error), onDismiss = onDismiss)
                fetched.lists.isEmpty() -> ImportListsMessage(message = stringResource(R.string.no_lists_found), onDismiss = onDismiss)
                else -> {
                    ImportListsPicker(
                        lists = fetched.lists,
                        profiles = fetched.profiles,
                        expandedId = expandedId,
                        onToggleExpand = onToggleExpand,
                        selected = selected,
                        onToggleAll = onToggleAll,
                        onTogglePubkey = onTogglePubkey,
                    )
                    ImportListsActions(
                        selectedCount = selected.size,
                        onConfirm = onConfirm,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfigureFullScreenDialogWindow() {
    val view = LocalView.current
    val darkTheme = isSystemInDarkTheme()
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.setDimAmount(0f)
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }
}

internal fun toggleEntireList(selected: Set<String>, listPubkeys: List<String>): Set<String> {
    val allSelected = listPubkeys.isNotEmpty() && listPubkeys.all { it in selected }
    return if (allSelected) {
        selected - listPubkeys.toSet()
    } else {
        selected + listPubkeys
    }
}

private class FetchedLists {
    var loading by mutableStateOf(true)
    var error by mutableStateOf(false)
    var lists by mutableStateOf<List<ListImporter.UserListEntry>>(emptyList())
    var profiles by mutableStateOf<Map<String, ListImporter.ProfileInfo>>(emptyMap())

    suspend fun load(signer: NostrSignerExternal) {
        loading = true
        error = false
        try {
            val result = ListImporter.fetch(signer)
            lists = result.lists
            profiles = result.profiles
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("ImportLists", "fetch failed", e)
            error = true
        } finally {
            loading = false
        }
    }
}

@Composable
private fun rememberImportListsSigner(signerPubkey: String, signerPackage: String): NostrSignerExternal {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val signer = remember(signerPubkey, signerPackage) {
        NostrSignerExternal(signerPubkey, signerPackage, contentResolver = context.contentResolver)
    }
    val signRequestRejectedMsg = stringResource(R.string.sign_request_rejected)
    val noSignerMsg = stringResource(R.string.make_sure_the_signer_application_has_authorized_this_transaction)

    val decryptLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            Toast.makeText(context, signRequestRejectedMsg, Toast.LENGTH_SHORT).show()
        } else {
            result.data?.let { coroutineScope.launch(Dispatchers.IO) { signer.newResponse(it) } }
        }
    }

    LaunchedEffect(signer) {
        signer.registerForegroundLauncher { intent ->
            try {
                decryptLauncher.launch(intent)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("ImportLists", "Error opening Signer app", e)
                coroutineScope.launch {
                    Toast.makeText(
                        context,
                        noSignerMsg,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }
    return signer
}

@Composable
private fun ImportListsLoading() {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.size(12.dp))
        Text(stringResource(R.string.importing_lists))
    }
}

@Composable
private fun ImportListsMessage(message: String, onDismiss: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(12.dp))
        TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.close))
        }
    }
}

@Composable
private fun ColumnScope.ImportListsPicker(
    lists: List<ListImporter.UserListEntry>,
    profiles: Map<String, ListImporter.ProfileInfo>,
    expandedId: String?,
    onToggleExpand: (ListImporter.UserListEntry, Boolean) -> Unit,
    selected: Set<String>,
    onToggleAll: (ListImporter.UserListEntry) -> Unit,
    onTogglePubkey: (String) -> Unit,
) {
    Text(
        text = stringResource(R.string.select_lists_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    LazyColumn(modifier = Modifier.weight(1f)) {
        lists.forEach { list ->
            val expanded = expandedId == list.id
            item(key = list.id) {
                UserListHeaderCard(
                    list = list,
                    expanded = expanded,
                    selectedCount = list.pubkeys.count { it in selected },
                    onToggleExpand = { onToggleExpand(list, expanded) },
                    onToggleAll = { onToggleAll(list) },
                )
            }
            if (expanded) {
                items(
                    items = list.pubkeys,
                    key = { pubkey -> "${list.id}:$pubkey" },
                ) { pubkey ->
                    MemberRow(
                        pubkey = pubkey,
                        profile = profiles[pubkey],
                        checked = pubkey in selected,
                        onToggle = { onTogglePubkey(pubkey) },
                    )
                }
            }
        }
    }
}

@Composable
private fun UserListHeaderCard(
    list: ListImporter.UserListEntry,
    expanded: Boolean,
    selectedCount: Int,
    onToggleExpand: () -> Unit,
    onToggleAll: () -> Unit,
) {
    val totalCount = list.pubkeys.size
    val toggleState = when {
        selectedCount == 0 -> ToggleableState.Off
        selectedCount == totalCount -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val selectAllDesc = stringResource(R.string.select_all_in_list, list.title)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpand)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TriStateCheckbox(
                state = toggleState,
                onClick = onToggleAll,
                modifier = Modifier.semantics { contentDescription = selectAllDesc },
            )
            Text(
                text = list.title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (selectedCount > 0) "$selectedCount/$totalCount" else totalCount.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
            )
        }
    }
}

@Composable
private fun ImportListsActions(
    selectedCount: Int,
    onConfirm: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ElevatedButton(
            enabled = selectedCount > 0,
            onClick = onConfirm,
        ) {
            Text(stringResource(R.string.add_selected, selectedCount))
        }
    }
}

@Composable
private fun MemberRow(
    pubkey: String,
    profile: ListImporter.ProfileInfo?,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 24.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UserAvatar(profile?.picture)
        Spacer(Modifier.size(12.dp))
        Text(
            text = profile?.name?.takeIf { it.isNotBlank() } ?: pubkey.toShortenHex(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
    }
}

@Composable
private fun UserAvatar(picture: String?) {
    Box(
        modifier = Modifier.size(40.dp).clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (picture.isNullOrBlank()) {
            AvatarPlaceholder()
        } else {
            SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(picture).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(40.dp),
                loading = { AvatarPlaceholder() },
                error = { AvatarPlaceholder() },
            )
        }
    }
}

@Composable
private fun AvatarPlaceholder() {
    Icon(
        imageVector = Icons.Default.Person,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(24.dp),
    )
}
