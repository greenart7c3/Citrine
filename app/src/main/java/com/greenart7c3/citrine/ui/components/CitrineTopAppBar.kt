package com.greenart7c3.citrine.ui.components

import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.ui.navigation.Route

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CitrineTopAppBar(
    destinationRoute: String,
    modifier: Modifier = Modifier,
) {
    val titleRes = titleResForRoute(destinationRoute) ?: return
    CenterAlignedTopAppBar(
        title = { Text(text = stringResource(titleRes)) },
        modifier = modifier,
    )
}

private val exactRouteTitles = mapOf(
    Route.DatabaseInfo.route to R.string.database,
    Route.DownloadYourEventsUserScreen.route to R.string.download_your_events,
    Route.Rebroadcast.route to R.string.rebroadcast_events,
    Route.RelayInfoSettings.route to R.string.settings_category_relay_info,
    Route.AccessControlSettings.route to R.string.settings_category_access_control,
    Route.NetworkSettings.route to R.string.settings_category_network,
    Route.AggregatorSettings.route to R.string.settings_category_aggregator,
    Route.RetentionSettings.route to R.string.settings_category_retention,
    Route.BackupSettings.route to R.string.settings_category_backup,
    Route.WebClientsSettings.route to R.string.settings_category_web_clients,
    Route.Nip86Settings.route to R.string.settings_category_nip86,
    Route.BrowseNsites.route to R.string.browse_nsites,
    Route.NsiteRelaysSettings.route to R.string.nsite_relays,
)

private fun titleResForRoute(destinationRoute: String): Int? = exactRouteTitles[destinationRoute]
    ?: when {
        destinationRoute.startsWith("Feed") -> R.string.feed
        destinationRoute.startsWith("Contacts") -> R.string.restore_follows
        else -> null
    }
