package com.greenart7c3.citrine.ui.settings

import androidx.compose.ui.text.input.TextFieldValue
import com.greenart7c3.citrine.server.NsiteInfo
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebClientsSettingsViewModelTest {
    private class RecordingWebClientActions(
        initialWebClients: Map<String, String> = emptyMap(),
        private val nsites: List<NsiteInfo> = emptyList(),
        expectedEvents: Int = 0,
        private val failFirstPersistCount: Int = 0,
        private val persistGate: CountDownLatch? = null,
    ) : WebClientActions {
        @Volatile
        private var inMemory: Map<String, String> = ConcurrentHashMap(initialWebClients)
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val persistedSnapshots: MutableList<Map<String, String>> = Collections.synchronizedList(mutableListOf())
        private val latch = CountDownLatch(expectedEvents)
        private val persistAttempts = AtomicInteger(0)

        override fun currentWebClients(): Map<String, String> = inMemory.toMap()

        override fun updateInMemory(webClients: Map<String, String>) {
            inMemory = ConcurrentHashMap(webClients)
        }

        override fun persist() {
            persistGate?.await(5, TimeUnit.SECONDS)
            val attempt = persistAttempts.incrementAndGet()
            if (attempt <= failFirstPersistCount) {
                events.add("persist-failed:$attempt")
                latch.countDown()
                error("Simulated persistence failure")
            }
            val snapshot = inMemory.toMap()
            persistedSnapshots.add(snapshot)
            events.add("persist:${snapshot.keys.sorted().joinToString(",")}")
            latch.countDown()
        }

        override fun startServer(key: String, uri: String) {
            events.add("start:$key=$uri")
            latch.countDown()
        }

        override fun stopServer(key: String) {
            events.add("stop:$key")
            latch.countDown()
        }

        override fun installedNsites(): List<NsiteInfo> = nsites

        fun awaitEvents(): Boolean = latch.await(5, TimeUnit.SECONDS)
    }

    @Test
    fun validatesBlankInvalidNormalizedAndNsiteCollisions() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val actions = RecordingWebClientActions(
                nsites = listOf(NsiteInfo(folderName = "grimoire")),
            )
            val vm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = WebClientMutationQueue(),
            )

            assertEquals(WebClientNameValidation.Blank, vm.validateWebClientName(""))
            assertEquals(WebClientNameValidation.Blank, vm.validateWebClientName("   "))
            assertEquals(WebClientNameValidation.Invalid, vm.validateWebClientName("my_app"))
            assertEquals(WebClientNameValidation.Invalid, vm.validateWebClientName("my app"))
            assertEquals(WebClientNameValidation.Invalid, vm.validateWebClientName("-bad"))
            assertEquals(WebClientNameValidation.Invalid, vm.validateWebClientName("a.b"))
            assertEquals(WebClientNameValidation.Invalid, vm.validateWebClientName("Grimoire"))
            assertEquals(
                WebClientNameValidation.Valid("myapp"),
                vm.validateWebClientName(" MyApp "),
            )
            assertEquals(
                WebClientNameValidation.Valid("myapp"),
                vm.validateWebClientName("http://MyApp.localhost:4869/"),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun addWebClientNormalizesPersistsHotStartsAndOverwrites() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val actions = RecordingWebClientActions(expectedEvents = 4)
            val vm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = WebClientMutationQueue(),
            )

            vm.webPath = TextFieldValue("MyApp")
            assertTrue(vm.addWebClient("MyApp", "content://tree/1"))
            assertEquals(mapOf("/myapp" to "content://tree/1"), vm.webClients)
            assertEquals("", vm.webPath.text)

            assertTrue(vm.addWebClient("myapp.localhost:4869", "content://tree/2"))
            assertEquals(mapOf("/myapp" to "content://tree/2"), vm.webClients)

            assertFalse(vm.addWebClient("bad_name", "content://tree/3"))
            assertEquals(mapOf("/myapp" to "content://tree/2"), vm.webClients)

            assertTrue(actions.awaitEvents())
            assertEquals(
                listOf(
                    "persist:/myapp",
                    "start:/myapp=content://tree/1",
                    "persist:/myapp",
                    "start:/myapp=content://tree/2",
                ),
                actions.events.toList(),
            )
            assertEquals(mapOf("/myapp" to "content://tree/2"), actions.persistedSnapshots.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun removeWebClientRemovesPersistsAndHotStopsInFifoOrder() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val persistGate = CountDownLatch(1)
            val actions = RecordingWebClientActions(
                expectedEvents = 4,
                persistGate = persistGate,
            )
            val vm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = WebClientMutationQueue(),
            )

            assertTrue(vm.addWebClient("TestApp", "content://tree/1"))
            vm.removeWebClient("/nonexistent")
            vm.removeWebClient("/testapp")
            persistGate.countDown()

            assertTrue(vm.webClients.isEmpty())
            assertTrue(actions.awaitEvents())
            assertEquals(
                listOf(
                    "persist:",
                    "start:/testapp=content://tree/1",
                    "stop:/testapp",
                    "persist:",
                ),
                actions.events.toList(),
            )
            assertEquals(emptyMap<String, String>(), actions.persistedSnapshots.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun quickBackAndReopenSeesSynchronousStateAndSerializesAcrossViewModels() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val persistGate = CountDownLatch(1)
            val sharedQueue = WebClientMutationQueue()
            val actions = RecordingWebClientActions(
                expectedEvents = 4,
                persistGate = persistGate,
            )

            val firstVm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = sharedQueue,
            )
            assertTrue(firstVm.addWebClient("QuickApp", "content://tree/1"))

            val reopenedVm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = sharedQueue,
            )
            assertEquals(mapOf("/quickapp" to "content://tree/1"), reopenedVm.webClients)

            reopenedVm.removeWebClient("/quickapp")
            assertTrue(reopenedVm.webClients.isEmpty())
            persistGate.countDown()

            assertTrue(actions.awaitEvents())
            assertEquals(
                listOf(
                    "persist:",
                    "start:/quickapp=content://tree/1",
                    "stop:/quickapp",
                    "persist:",
                ),
                actions.events.toList(),
            )
            assertEquals(emptyMap<String, String>(), actions.currentWebClients())
            assertEquals(emptyMap<String, String>(), actions.persistedSnapshots.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun queueSurvivesPersistExceptionAndProcessesSubsequentMutations() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val actions = RecordingWebClientActions(
                expectedEvents = 4,
                failFirstPersistCount = 1,
            )
            val vm = WebClientsSettingsViewModel(
                actions = actions,
                appScope = scope,
                mutationQueue = WebClientMutationQueue(),
            )

            assertTrue(vm.addWebClient("FirstApp", "content://tree/1"))
            assertTrue(vm.addWebClient("SecondApp", "content://tree/2"))

            assertTrue(actions.awaitEvents())
            assertEquals(
                listOf(
                    "persist-failed:1",
                    "start:/firstapp=content://tree/1",
                    "persist:/firstapp,/secondapp",
                    "start:/secondapp=content://tree/2",
                ),
                actions.events.toList(),
            )
            assertEquals(
                mapOf(
                    "/firstapp" to "content://tree/1",
                    "/secondapp" to "content://tree/2",
                ),
                actions.persistedSnapshots.last(),
            )
        } finally {
            scope.cancel()
        }
    }
}
