package com.greenart7c3.citrine.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.greenart7c3.citrine.service.NsiteManager
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub

enum class NsiteFilter {
    ALL,
    INSTALLED,
}

enum class NsiteSort {
    RECENT,
    NAME,
}

class BrowseNsitesViewModel : ViewModel() {
    var searchQuery by mutableStateOf("")
    var filter by mutableStateOf(NsiteFilter.ALL)
    var sort by mutableStateOf(NsiteSort.RECENT)

    fun clearFilters() {
        searchQuery = ""
        filter = NsiteFilter.ALL
    }

    fun toggleSort() {
        sort = if (sort == NsiteSort.RECENT) NsiteSort.NAME else NsiteSort.RECENT
    }

    /** Filters and sorts discovered [nsites] using the active query, filter chip, and sort order. */
    fun filteredAndSorted(nsites: List<NsiteManager.DiscoveredNsite>): List<NsiteManager.DiscoveredNsite> {
        val trimmed = searchQuery.trim()
        val decodedPubkey = decodeNpubOrNull(trimmed)
        val filtered = nsites.filter { nsite ->
            matchesFilter(nsite) && matchesQuery(nsite, trimmed, decodedPubkey)
        }
        return when (sort) {
            NsiteSort.RECENT -> filtered.sortedByDescending { it.lastUpdated }
            NsiteSort.NAME -> filtered.sortedBy { it.displayName.lowercase() }
        }
    }

    private fun matchesFilter(nsite: NsiteManager.DiscoveredNsite): Boolean = when (filter) {
        NsiteFilter.ALL -> true
        NsiteFilter.INSTALLED -> nsite.alreadyInstalled
    }

    private fun matchesQuery(
        nsite: NsiteManager.DiscoveredNsite,
        query: String,
        decodedPubkey: String?,
    ): Boolean {
        if (query.isEmpty()) return true
        if (decodedPubkey != null && nsite.pubkey.equals(decodedPubkey, ignoreCase = true)) return true
        if (nsite.displayName.contains(query, ignoreCase = true)) return true
        if (nsite.description.contains(query, ignoreCase = true)) return true
        if (nsite.authorName.contains(query, ignoreCase = true)) return true
        return nsite.dTag.contains(query, ignoreCase = true) || nsite.address.contains(query, ignoreCase = true)
    }

    private fun decodeNpubOrNull(query: String): String? {
        if (!query.startsWith("npub1", ignoreCase = true)) return null
        return runCatching { (Nip19Parser.uriToRoute(query)?.entity as? NPub)?.hex }.getOrNull()
    }

    companion object {
        fun factory(): ViewModelProvider.Factory = viewModelFactory {
            initializer { BrowseNsitesViewModel() }
        }
    }
}
