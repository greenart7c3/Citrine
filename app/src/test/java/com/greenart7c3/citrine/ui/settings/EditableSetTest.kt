package com.greenart7c3.citrine.ui.settings

import com.greenart7c3.citrine.utils.toNostrKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import com.vitorpamplona.quartz.utils.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditableSetTest {
    private val hexA = "a".repeat(64)
    private val hexB = "b".repeat(64)
    private val hexC = "c".repeat(64)
    private val npubA = Hex.decode(hexA).toNpub()
    private val npubB = Hex.decode(hexB).toNpub()
    private val nprofileC = NProfile.create(hexC, listOf(RelayUrlNormalizer.normalize("wss://relay.damus.io")))

    @Test
    fun toNostrKeyAcceptsHexNpubNprofileAndNostrPrefix() {
        assertEquals(hexA, hexA.toNostrKey())
        assertEquals(hexA, hexA.uppercase().toNostrKey())
        assertEquals(hexA, npubA.toNostrKey())
        assertEquals(hexA, "nostr:$npubA".toNostrKey())
        assertEquals(hexA, "NOSTR:$npubA".toNostrKey())
        assertEquals(hexC, nprofileC.toNostrKey())
        assertEquals(hexC, "nostr:$nprofileC".toNostrKey())
        assertEquals(hexB, "  \"$npubB\"  ".toNostrKey())
        assertEquals(hexA, "[$npubA]".toNostrKey())
    }

    @Test
    fun toNostrKeyRejectsShortHexBlankAndInvalidStrings() {
        assertNull("".toNostrKey())
        assertNull("   ".toNostrKey())
        assertNull("abcd".toNostrKey())
        assertNull("a".repeat(63).toNostrKey())
        assertNull("a".repeat(65).toNostrKey())
        assertNull("g".repeat(64).toNostrKey())
        assertNull("npub1notvalid".toNostrKey())
        assertNull("not-a-key".toNostrKey())
    }

    @Test
    fun pasteAddsMultipleNpubsSeparatedByMixedDelimitersAndDeduplicates() {
        val set = EditableSet(setOf(hexA)) { it.toNostrKey() }
        val pasted = "$npubA, $npubB\nnostr:$nprofileC; ${hexB.uppercase()}   $npubB"

        val result = set.paste(pasted)

        assertEquals(BatchAddResult(added = 2, duplicates = 3, invalid = 0), result)
        assertTrue(result.hasAnyValid)
        assertEquals(setOf(hexA, hexB, hexC), set.values)
        assertEquals("", set.input.text)
    }

    @Test
    fun pasteAcceptsCompactSpacedAndPrettyPrintedJsonArraysOfNpubs() {
        val compactSet = EditableSet<String>(emptySet()) { it.toNostrKey() }
        assertEquals(BatchAddResult(added = 2, duplicates = 0, invalid = 0), compactSet.paste("[\"$npubA\", \"$npubB\"]"))
        assertEquals(setOf(hexA, hexB), compactSet.values)
        assertEquals("", compactSet.input.text)

        val prettySet = EditableSet<String>(emptySet()) { it.toNostrKey() }
        val prettyJson = "[\n  \"$npubA\",\n  \"$npubB\"\n]"
        assertEquals(BatchAddResult(added = 2, duplicates = 0, invalid = 0), prettySet.paste(prettyJson))
        assertEquals(setOf(hexA, hexB), prettySet.values)
        assertEquals("", prettySet.input.text)

        val spacedSet = EditableSet<String>(emptySet()) { it.toNostrKey() }
        assertEquals(BatchAddResult(added = 2, duplicates = 0, invalid = 0), spacedSet.paste("[ \"$npubA\", \"$npubB\" ]"))
        assertEquals(setOf(hexA, hexB), spacedSet.values)
        assertEquals("", spacedSet.input.text)

        val emptyArraySet = EditableSet<String>(emptySet()) { it.toNostrKey() }
        val emptyResult = emptyArraySet.paste("[]")
        assertEquals(BatchAddResult(added = 0, duplicates = 0, invalid = 0), emptyResult)
        assertFalse(emptyResult.hasAnyValid)
    }

    @Test
    fun pasteAddsValidEntriesAndRetainsOnlyInvalidTokensInInput() {
        val set = EditableSet<String>(emptySet()) { it.toNostrKey() }
        val pasted = "$npubA\nbad-token-1\n$npubB, bad-token-2"

        val result = set.paste(pasted)

        assertEquals(BatchAddResult(added = 2, duplicates = 0, invalid = 2), result)
        assertTrue(result.hasAnyValid)
        assertEquals(setOf(hexA, hexB), set.values)
        assertEquals("bad-token-1\nbad-token-2", set.input.text)
    }

    @Test
    fun pasteReportsDuplicatePlusInvalidWithoutZeroAddedConfusion() {
        val set = EditableSet(setOf(hexA)) { it.toNostrKey() }

        val result = set.paste("$npubA, bad-token")

        assertEquals(BatchAddResult(added = 0, duplicates = 1, invalid = 1), result)
        assertTrue(result.hasAnyValid)
        assertEquals(setOf(hexA), set.values)
        assertEquals("bad-token", set.input.text)
    }

    @Test
    fun pasteLeavesInputUntouchedWhenAllTokensAreInvalidOrBlank() {
        val set = EditableSet<String>(emptySet()) { it.toNostrKey() }

        val blankResult = set.paste("   \n\t ")
        assertEquals(BatchAddResult(added = 0, duplicates = 0, invalid = 0), blankResult)
        assertFalse(blankResult.hasAnyValid)

        val invalidResult = set.paste("foo, bar")
        assertEquals(BatchAddResult(added = 0, duplicates = 0, invalid = 2), invalidResult)
        assertFalse(invalidResult.hasAnyValid)
        assertTrue(set.values.isEmpty())
        assertEquals("foo, bar", set.input.text)
    }

    @Test
    fun pasteHandlesMultipleKinds() {
        val kinds = EditableSet(setOf(1)) { it.toIntOrNull() }

        assertEquals(BatchAddResult(added = 2, duplicates = 1, invalid = 0), kinds.paste("1, 3, 7"))
        assertEquals(setOf(1, 3, 7), kinds.values)
        assertEquals("", kinds.input.text)

        assertFalse(kinds.paste("not-a-kind").hasAnyValid)
        assertEquals(setOf(1, 3, 7), kinds.values)
    }

    @Test
    fun toggleEntireListSelectsAllThenDeselectsAllWithoutAffectingOtherSelections() {
        val list = listOf(hexA, hexB)
        val initial = setOf(hexC, hexA)

        val selectedAll = toggleEntireList(initial, list)
        assertEquals(setOf(hexA, hexB, hexC), selectedAll)

        val deselectedAll = toggleEntireList(selectedAll, list)
        assertEquals(setOf(hexC), deselectedAll)
    }
}
