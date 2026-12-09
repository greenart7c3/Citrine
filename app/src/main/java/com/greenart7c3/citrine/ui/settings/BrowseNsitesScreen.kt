package com.greenart7c3.citrine.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.server.NsiteInfo
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.service.NsiteManager
import com.greenart7c3.citrine.ui.components.NsiteIcon
import com.greenart7c3.citrine.ui.copyToClipboard

private class NsiteFilterControls(
    val searchQuery: String,
    val filter: NsiteFilter,
    val sort: NsiteSort,
    val onSearchQueryChange: (String) -> Unit,
    val onFilterChange: (NsiteFilter) -> Unit,
    val onToggleSort: () -> Unit,
)

private class NsiteCardActions(
    val onInstall: (NsiteManager.DiscoveredNsite) -> Unit,
    val onCancelInstall: () -> Unit,
    val onOpen: (String) -> Unit,
    val onToggleAutoUpdate: (String, Boolean) -> Unit,
    val onDelete: (String) -> Unit,
    val onCopy: (String) -> Unit,
)

private class NsiteCardRenderContext(
    val nowMillis: Long,
    val context: Context,
    val iconSizePx: Int,
    val avatarSizePx: Int,
)

private class NsiteBrowserSummary(
    val totalCount: Int,
    val installedCount: Int,
    val isRefreshing: Boolean,
    val onClearFilters: () -> Unit,
    val onNsiteRelays: () -> Unit,
)

internal fun openLocalNsiteUrl(context: Context, folderName: String) {
    val browserIntent = Intent(
        Intent.ACTION_VIEW,
        "http://$folderName.localhost:${Settings.port}".toUri(),
    ).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }
    try {
        context.startActivity(browserIntent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, context.getString(R.string.nsite_no_browser), Toast.LENGTH_SHORT).show()
    }
}

private fun formatInstallEvent(resources: Resources, event: NsiteManager.InstallEvent): String = when (event) {
    is NsiteManager.InstallEvent.Succeeded -> resources.getString(R.string.nsite_installed, event.displayName)
    is NsiteManager.InstallEvent.Cancelled -> resources.getString(R.string.nsite_install_cancelled, event.displayName)
    is NsiteManager.InstallEvent.Failed -> {
        val base = resources.getString(R.string.nsite_install_failed, event.displayName)
        if (event.reason.isNotBlank()) "$base: ${event.reason}" else base
    }
}

@Composable
fun BrowseNsitesScreen(
    onNsiteRelays: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BrowseNsitesViewModel = viewModel(factory = BrowseNsitesViewModel.factory()),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val state by NsiteManager.discoveryState.collectAsState()
    val installedNsites by NsiteManager.installedNsites.collectAsState()
    val installProgressState = NsiteManager.installProgress.collectAsState()

    LaunchedEffect(Unit) {
        NsiteManager.startDiscovery()
        NsiteManager.installEvents.collect { event ->
            Toast.makeText(context, formatInstallEvent(resources, event), Toast.LENGTH_LONG).show()
        }
    }

    val installedByAddress = remember(installedNsites) { installedNsites.associateBy { it.address } }
    val cardActions = remember(context, clipboard, scope) {
        NsiteCardActions(
            onInstall = NsiteManager::startInstall,
            onCancelInstall = NsiteManager::cancelInstall,
            onOpen = { folderName -> openLocalNsiteUrl(context, folderName) },
            onToggleAutoUpdate = NsiteManager::setAutoUpdate,
            onDelete = NsiteManager::delete,
            onCopy = { text -> copyToClipboard(scope, clipboard, text) },
        )
    }
    val controls = NsiteFilterControls(
        searchQuery = viewModel.searchQuery,
        filter = viewModel.filter,
        sort = viewModel.sort,
        onSearchQueryChange = { viewModel.searchQuery = it },
        onFilterChange = { viewModel.filter = it },
        onToggleSort = viewModel::toggleSort,
    )
    val loadedNsites = (state as? NsiteManager.DiscoveryState.Loaded)?.nsites
    val visibleNsites = remember(loadedNsites, viewModel.searchQuery, viewModel.filter, viewModel.sort) {
        loadedNsites?.let(viewModel::filteredAndSorted).orEmpty()
    }

    Surface(modifier) {
        BrowseNsitesStateContent(
            state = state,
            visibleNsites = visibleNsites,
            controls = controls,
            installedByAddress = installedByAddress,
            installingProvider = { installProgressState.value },
            onClearFilters = viewModel::clearFilters,
            onNsiteRelays = onNsiteRelays,
            cardActions = cardActions,
        )
    }
}

@Composable
private fun BrowseNsitesStateContent(
    state: NsiteManager.DiscoveryState,
    visibleNsites: List<NsiteManager.DiscoveredNsite>,
    controls: NsiteFilterControls,
    installedByAddress: Map<String, NsiteInfo>,
    installingProvider: () -> NsiteManager.InstallProgress?,
    onClearFilters: () -> Unit,
    onNsiteRelays: () -> Unit,
    cardActions: NsiteCardActions,
) {
    val onRefresh = remember { { NsiteManager.startDiscovery(forceRefresh = true) } }
    when (state) {
        is NsiteManager.DiscoveryState.Loading, NsiteManager.DiscoveryState.Idle -> DiscoveringNsites()
        is NsiteManager.DiscoveryState.Error -> ActionableEmptyState(
            message = state.message,
            primaryLabel = stringResource(R.string.nsite_retry),
            onPrimary = onRefresh,
            secondaryLabel = stringResource(R.string.nsite_relays),
            onSecondary = onNsiteRelays,
        )
        is NsiteManager.DiscoveryState.Loaded -> LoadedNsitesBody(
            current = state,
            visibleNsites = visibleNsites,
            controls = controls,
            installedByAddress = installedByAddress,
            installingProvider = installingProvider,
            onClearFilters = onClearFilters,
            onNsiteRelays = onNsiteRelays,
            cardActions = cardActions,
        )
    }
}

@Composable
private fun LoadedNsitesBody(
    current: NsiteManager.DiscoveryState.Loaded,
    visibleNsites: List<NsiteManager.DiscoveredNsite>,
    controls: NsiteFilterControls,
    installedByAddress: Map<String, NsiteInfo>,
    installingProvider: () -> NsiteManager.InstallProgress?,
    onClearFilters: () -> Unit,
    onNsiteRelays: () -> Unit,
    cardActions: NsiteCardActions,
) {
    val onRefresh = remember { { NsiteManager.startDiscovery(forceRefresh = true) } }
    if (current.nsites.isEmpty() && !current.isRefreshing) {
        ActionableEmptyState(
            message = stringResource(R.string.no_nsites_found),
            primaryLabel = stringResource(R.string.nsite_retry),
            onPrimary = onRefresh,
            secondaryLabel = stringResource(R.string.nsite_relays),
            onSecondary = onNsiteRelays,
        )
        return
    }
    val installedCount = remember(current.nsites) {
        current.nsites.count { it.alreadyInstalled }
    }
    NsiteBrowserContent(
        controls = controls,
        summary = NsiteBrowserSummary(
            totalCount = current.nsites.size,
            installedCount = installedCount,
            isRefreshing = current.isRefreshing,
            onClearFilters = onClearFilters,
            onNsiteRelays = onNsiteRelays,
        ),
        nsites = visibleNsites,
        installedByAddress = installedByAddress,
        installingProvider = installingProvider,
        cardActions = cardActions,
    )
}

@Composable
private fun DiscoveringNsites() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(
                stringResource(R.string.discovering_nsites),
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun ActionableEmptyState(
    message: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPrimary) {
                    Text(primaryLabel)
                }
                if (secondaryLabel != null && onSecondary != null) {
                    TextButton(onClick = onSecondary) {
                        Text(secondaryLabel)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NsiteBrowserContent(
    controls: NsiteFilterControls,
    summary: NsiteBrowserSummary,
    nsites: List<NsiteManager.DiscoveredNsite>,
    installedByAddress: Map<String, NsiteInfo>,
    installingProvider: () -> NsiteManager.InstallProgress?,
    cardActions: NsiteCardActions,
) {
    val onRefresh = remember { { NsiteManager.startDiscovery(forceRefresh = true) } }
    var pullTriggered by remember { mutableStateOf(false) }
    LaunchedEffect(summary.isRefreshing) {
        if (!summary.isRefreshing) pullTriggered = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        NsiteSearchBar(
            searchQuery = controls.searchQuery,
            onSearchQueryChange = controls.onSearchQueryChange,
            isRefreshing = summary.isRefreshing,
            onRefresh = onRefresh,
            onNsiteRelays = summary.onNsiteRelays,
        )
        NsiteFilterChips(
            controls = controls,
            totalCount = summary.totalCount,
            installedCount = summary.installedCount,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (summary.isRefreshing && !pullTriggered) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        PullToRefreshBox(
            isRefreshing = pullTriggered && summary.isRefreshing,
            onRefresh = {
                pullTriggered = true
                onRefresh()
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (nsites.isEmpty()) {
                ActionableEmptyState(
                    message = stringResource(R.string.no_nsites_found),
                    primaryLabel = stringResource(R.string.nsite_clear_filters),
                    onPrimary = summary.onClearFilters,
                )
            } else {
                NsiteLazyList(
                    nsites = nsites,
                    installedByAddress = installedByAddress,
                    installingProvider = installingProvider,
                    actions = cardActions,
                )
            }
        }
    }
}

@Composable
private fun NsiteLazyList(
    nsites: List<NsiteManager.DiscoveredNsite>,
    installedByAddress: Map<String, NsiteInfo>,
    installingProvider: () -> NsiteManager.InstallProgress?,
    actions: NsiteCardActions,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val iconSizePx = remember(density) { with(density) { 44.dp.roundToPx() } }
    val avatarSizePx = remember(density) { with(density) { 18.dp.roundToPx() } }
    val nowMillis = remember(nsites) { System.currentTimeMillis() }
    val renderContext = remember(nowMillis, context, iconSizePx, avatarSizePx) {
        NsiteCardRenderContext(nowMillis, context, iconSizePx, avatarSizePx)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(
            items = nsites,
            key = { it.address },
            contentType = { "nsite" },
        ) { nsite ->
            NsiteCard(
                nsite = nsite,
                installedInfo = installedByAddress[nsite.address],
                renderContext = renderContext,
                installingProvider = installingProvider,
                actions = actions,
            )
        }
    }
}

@Composable
private fun NsiteSearchBar(
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onNsiteRelays: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Default.Clear,
                            contentDescription = stringResource(R.string.nsite_clear_search),
                        )
                    }
                }
            } else {
                null
            },
            placeholder = { Text(stringResource(R.string.search_nsites)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        )
        IconButton(onClick = onNsiteRelays) {
            Icon(
                imageVector = Icons.Default.Tune,
                contentDescription = stringResource(R.string.nsite_relays),
            )
        }
        IconButton(onClick = onRefresh, enabled = !isRefreshing) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = stringResource(R.string.nsite_refresh),
            )
        }
    }
}

@Composable
private fun NsiteFilterChips(
    controls: NsiteFilterControls,
    totalCount: Int,
    installedCount: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = controls.filter == NsiteFilter.ALL,
            onClick = { controls.onFilterChange(NsiteFilter.ALL) },
            label = { Text("${stringResource(R.string.nsite_filter_all)} ($totalCount)") },
        )
        FilterChip(
            selected = controls.filter == NsiteFilter.INSTALLED,
            onClick = { controls.onFilterChange(NsiteFilter.INSTALLED) },
            label = {
                val base = stringResource(R.string.installed)
                Text(if (installedCount > 0) "$base ($installedCount)" else base)
            },
        )
        FilterChip(
            selected = controls.sort == NsiteSort.NAME,
            onClick = controls.onToggleSort,
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.SwapVert,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            label = {
                Text(
                    stringResource(
                        if (controls.sort == NsiteSort.RECENT) R.string.nsite_sort_recent else R.string.nsite_sort_name,
                    ),
                )
            },
        )
    }
}

@Composable
private fun NsiteCard(
    nsite: NsiteManager.DiscoveredNsite,
    installedInfo: NsiteInfo?,
    renderContext: NsiteCardRenderContext,
    installingProvider: () -> NsiteManager.InstallProgress?,
    actions: NsiteCardActions,
) {
    var expanded by remember(nsite.address) { mutableStateOf(false) }

    OutlinedCard(
        onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            NsiteCardHeader(
                nsite = nsite,
                installedInfo = installedInfo,
                renderContext = renderContext,
                installingProvider = installingProvider,
                actions = actions,
            )
            NsiteCardInstallProgress(nsite = nsite, installingProvider = installingProvider)
            if (nsite.description.isNotBlank()) {
                Text(
                    text = nsite.description,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            NsiteCardFooter(nsite.fileCount, nsite.alreadyInstalled, expanded)
            AnimatedVisibility(visible = expanded) {
                NsiteExpandedDetails(
                    nsite = nsite,
                    installedInfo = installedInfo,
                    actions = actions,
                )
            }
        }
    }
}

@Composable
private fun NsiteCardHeader(
    nsite: NsiteManager.DiscoveredNsite,
    installedInfo: NsiteInfo?,
    renderContext: NsiteCardRenderContext,
    installingProvider: () -> NsiteManager.InstallProgress?,
    actions: NsiteCardActions,
) {
    val authorLabel = remember(nsite.authorName, nsite.pubkey) {
        nsite.authorName.ifBlank {
            if (nsite.pubkey.length > 12) "${nsite.pubkey.take(8)}…${nsite.pubkey.takeLast(4)}" else nsite.pubkey
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NsiteIcon(
            model = nsite.iconUrl,
            monogram = nsite.displayName.firstOrNull()?.toString(),
            size = 44.dp,
            context = renderContext.context,
            sizePx = renderContext.iconSizePx,
        )
        Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                text = nsite.displayName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(2.dp))
            NsiteAuthorLine(
                pictureUrl = nsite.authorPicture.ifBlank { null },
                authorLabel = authorLabel,
                showAuthorName = !authorLabel.equals(nsite.displayName, ignoreCase = true),
                relativeTime = relativeTimeShort(nsite.lastUpdated, renderContext.nowMillis),
                context = renderContext.context,
                sizePx = renderContext.avatarSizePx,
            )
        }
        NsiteCardAction(
            address = nsite.address,
            alreadyInstalled = nsite.alreadyInstalled,
            installingProvider = installingProvider,
            onInstall = { actions.onInstall(nsite) },
            onCancelInstall = actions.onCancelInstall,
            onOpen = { installedInfo?.let { actions.onOpen(it.folderName) } },
        )
    }
}

@Composable
private fun NsiteAuthorLine(
    pictureUrl: String?,
    authorLabel: String,
    showAuthorName: Boolean,
    relativeTime: String,
    context: Context,
    sizePx: Int,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AuthorAvatar(
            pictureUrl = pictureUrl,
            authorName = authorLabel,
            context = context,
            sizePx = sizePx,
        )
        Spacer(modifier = Modifier.width(6.dp))
        if (showAuthorName) {
            Text(
                text = authorLabel,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = " · $relativeTime",
                maxLines = 1,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = relativeTime,
                maxLines = 1,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NsiteCardAction(
    address: String,
    alreadyInstalled: Boolean,
    installingProvider: () -> NsiteManager.InstallProgress?,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onOpen: () -> Unit,
) {
    val active = installingProvider()
    val isThisInstalling = active != null && active.address == address
    when {
        isThisInstalling -> IconButton(onClick = onCancelInstall) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.cancel),
            )
        }
        alreadyInstalled -> FilledTonalButton(
            onClick = onOpen,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(stringResource(R.string.open))
        }
        else -> FilledTonalButton(
            onClick = onInstall,
            enabled = active == null,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(stringResource(R.string.install))
        }
    }
}

@Composable
private fun NsiteCardInstallProgress(
    nsite: NsiteManager.DiscoveredNsite,
    installingProvider: () -> NsiteManager.InstallProgress?,
) {
    val progress = installingProvider()?.takeIf { it.address == nsite.address } ?: return
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        if (progress.total > 0 && progress.downloaded > 0) {
            LinearProgressIndicator(
                progress = { (progress.downloaded.toFloat() / progress.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = if (progress.total > 0) {
                stringResource(R.string.nsite_installing_progress, progress.downloaded, progress.total)
            } else {
                stringResource(R.string.installing_nsite, nsite.displayName)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun NsiteCardFooter(
    fileCount: Int,
    alreadyInstalled: Boolean,
    expanded: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (fileCount > 0) {
            Text(
                text = stringResource(R.string.nsite_file_count, fileCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (alreadyInstalled) {
            if (fileCount > 0) {
                Text(
                    text = " · ",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.installed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = stringResource(R.string.nsite_details),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun NsiteExpandedDetails(
    nsite: NsiteManager.DiscoveredNsite,
    installedInfo: NsiteInfo?,
    actions: NsiteCardActions,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        HorizontalDivider(modifier = Modifier.padding(bottom = 8.dp))
        if (installedInfo != null) {
            val localUrl = "http://${installedInfo.folderName}.localhost:${Settings.port}"
            CopyableDetailRow(text = localUrl, onCopy = { actions.onCopy(localUrl) })
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.auto_update),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = installedInfo.autoUpdate,
                    onCheckedChange = { enabled -> actions.onToggleAutoUpdate(nsite.address, enabled) },
                )
            }
        }
        CopyableDetailRow(text = nsite.address, onCopy = { actions.onCopy(nsite.address) })
        if (installedInfo != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = { actions.onDelete(nsite.address) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }
}

@Composable
private fun CopyableDetailRow(
    text: String,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = onCopy, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = stringResource(R.string.copy),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun AuthorAvatar(
    pictureUrl: String?,
    authorName: String,
    context: Context,
    sizePx: Int,
) {
    var imageLoaded by remember(pictureUrl) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(18.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (!imageLoaded || pictureUrl == null) {
            AvatarFallback(authorName)
        }
        if (pictureUrl != null) {
            val request = remember(context, pictureUrl, sizePx) {
                ImageRequest.Builder(context)
                    .data(pictureUrl)
                    .size(sizePx)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(18.dp),
                onSuccess = { imageLoaded = true },
                onError = { imageLoaded = false },
            )
        }
    }
}

@Composable
private fun AvatarFallback(authorName: String) {
    if (authorName.isNotBlank()) {
        Text(
            authorName.take(1).uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    } else {
        Icon(
            imageVector = Icons.Default.Person,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(12.dp),
        )
    }
}

private fun relativeTimeShort(epochSeconds: Long, nowMillis: Long): String {
    val diffMillis = (nowMillis - epochSeconds * 1000).coerceAtLeast(0L)
    val minutes = diffMillis / 60_000
    val hours = diffMillis / 3_600_000
    val days = diffMillis / 86_400_000
    return when {
        minutes < 1 -> "now"
        minutes < 60 -> "${minutes}m"
        hours < 24 -> "${hours}h"
        days < 7 -> "${days}d"
        days < 30 -> "${days / 7}w"
        days < 365 -> "${days / 30}mo"
        else -> "${days / 365}y"
    }
}
