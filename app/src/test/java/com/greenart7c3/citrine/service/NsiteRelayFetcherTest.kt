package com.greenart7c3.citrine.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NsiteRelayFetcherTest {
    @Test
    fun awaitWithGraceWindowReturnsShortlyAfterFirstEoseInsteadOfFullTimeout() {
        runBlocking {
            val allDone = CompletableDeferred<Unit>()
            val firstEose = CompletableDeferred<Unit>()
            launch {
                delay(20L)
                firstEose.complete(Unit)
            }
            val start = System.currentTimeMillis()
            NsiteRelayFetcher.awaitWithGraceWindow(
                allDone = allDone,
                firstEoseWithData = firstEose,
                timeoutMs = 5_000L,
                graceAfterFirstEoseMs = 80L,
            )
            val elapsed = System.currentTimeMillis() - start
            assertTrue("Expected grace-window return well under 5000ms, took ${elapsed}ms", elapsed < 1_000L)
        }
    }

    @Test
    fun awaitWithGraceWindowReturnsImmediatelyWhenAllRelaysDone() {
        runBlocking {
            val allDone = CompletableDeferred<Unit>()
            val firstEose = CompletableDeferred<Unit>()
            firstEose.complete(Unit)
            allDone.complete(Unit)

            val start = System.currentTimeMillis()
            NsiteRelayFetcher.awaitWithGraceWindow(
                allDone = allDone,
                firstEoseWithData = firstEose,
                timeoutMs = 5_000L,
                graceAfterFirstEoseMs = 2_000L,
            )
            val elapsed = System.currentTimeMillis() - start
            assertTrue("Expected immediate return, took ${elapsed}ms", elapsed < 500L)
        }
    }

    @Test
    fun parseAuthorProfileExtractsDisplayNameAndFiltersPrivatePictures() {
        val publicProfile = parseNsiteAuthorProfile(
            """{"display_name":"Alice","name":"alice_old","picture":"https://example.com/a.png"}""",
            isPrivateIp = { false },
        )
        assertEquals("Alice", publicProfile.name)
        assertEquals("https://example.com/a.png", publicProfile.picture)

        val privatePictureProfile = parseNsiteAuthorProfile(
            """{"name":"Bob","picture":"http://127.0.0.1/secret.png"}""",
            isPrivateIp = { it.contains("127.0.0.1") },
        )
        assertEquals("Bob", privatePictureProfile.name)
        assertEquals("", privatePictureProfile.picture)

        val invalidJson = parseNsiteAuthorProfile("not-json", isPrivateIp = { false })
        assertEquals("", invalidJson.name)
        assertEquals("", invalidJson.picture)
    }
}
