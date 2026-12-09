package com.greenart7c3.citrine.ui.settings

import com.greenart7c3.citrine.service.NsiteManager
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import com.vitorpamplona.quartz.utils.Hex
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowseNsitesViewModelTest {
    private val pubkeyA = "a".repeat(64)
    private val pubkeyB = "b".repeat(64)

    private fun sampleNsite(
        address: String,
        pubkey: String = pubkeyA,
        displayName: String,
        description: String = "",
        authorName: String = "",
        dTag: String = "",
        lastUpdated: Long = 100L,
        alreadyInstalled: Boolean = false,
    ) = NsiteManager.DiscoveredNsite(
        address = address,
        pubkey = pubkey,
        kind = NsiteManager.KIND_NAMED_SITE,
        dTag = dTag,
        displayName = displayName,
        description = description,
        authorName = authorName,
        aggregateHash = "hash",
        serverHints = emptyList(),
        iconUrl = null,
        lastUpdated = lastUpdated,
        alreadyInstalled = alreadyInstalled,
        fileCount = 3,
    )

    @Test
    fun filtersByInstalledAndSortsByRecentOrName() {
        val vm = BrowseNsitesViewModel()
        val nsites = listOf(
            sampleNsite("35128:$pubkeyA:zeta", displayName = "Zeta", lastUpdated = 300L, alreadyInstalled = false),
            sampleNsite("35128:$pubkeyA:alpha", displayName = "Alpha", lastUpdated = 100L, alreadyInstalled = true),
            sampleNsite("35128:$pubkeyB:beta", pubkey = pubkeyB, displayName = "Beta", lastUpdated = 200L, alreadyInstalled = true),
        )

        assertEquals(listOf("Zeta", "Beta", "Alpha"), vm.filteredAndSorted(nsites).map { it.displayName })

        vm.toggleSort()
        assertEquals(NsiteSort.NAME, vm.sort)
        assertEquals(listOf("Alpha", "Beta", "Zeta"), vm.filteredAndSorted(nsites).map { it.displayName })

        vm.filter = NsiteFilter.INSTALLED
        assertEquals(listOf("Alpha", "Beta"), vm.filteredAndSorted(nsites).map { it.displayName })

        vm.clearFilters()
        assertEquals(NsiteFilter.ALL, vm.filter)
        assertEquals("", vm.searchQuery)
    }

    @Test
    fun searchesByNameDescriptionDTagAndNpub() {
        val vm = BrowseNsitesViewModel()
        val nsites = listOf(
            sampleNsite("35128:$pubkeyA:notes", pubkey = pubkeyA, displayName = "Grimoire", description = "Nostr client", authorName = "Alice", dTag = "notes"),
            sampleNsite("35128:$pubkeyB:blog", pubkey = pubkeyB, displayName = "My Blog", description = "Essays", authorName = "Bob", dTag = "blog"),
        )

        vm.searchQuery = "nostr"
        assertEquals(listOf("Grimoire"), vm.filteredAndSorted(nsites).map { it.displayName })

        vm.searchQuery = "blog"
        assertEquals(listOf("My Blog"), vm.filteredAndSorted(nsites).map { it.displayName })

        val npubB = Hex.decode(pubkeyB).toNpub()
        vm.searchQuery = npubB
        assertEquals(listOf("My Blog"), vm.filteredAndSorted(nsites).map { it.displayName })
    }
}
