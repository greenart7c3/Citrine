package com.greenart7c3.citrine.server

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.server.CustomWebSocketServer.VerificationResult
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.vitorpamplona.negentropy.Negentropy
import com.vitorpamplona.negentropy.storage.StorageVector
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DoSBoundsTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val handler = CoroutineExceptionHandler { _, _ -> }
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + handler)
        GroupManager.clear()
        EventSubscription.install(scope, handler) {}
        EventSubscription.closeAll()
        NegentropyHandler.clearAllForTests()
    }

    @After
    fun tearDown() {
        NegentropyHandler.clearAllForTests()
        EventSubscription.closeAll()
        GroupManager.clear()
        scope.cancel()
        db.close()
    }

    @Test
    fun eventVerifierRejectsEventsExceedingMaxTagCount() = runBlocking {
        val verifier = EventVerifier(db, verifySignature = { true })
        val tooManyTags = Array(EventRepository.MAX_EVENT_TAGS + 1) { arrayOf("t", "x") }
        val event = Event("1".repeat(64), "a".repeat(64), 100L, 1, tooManyTags, "ok", "0".repeat(128))
        assertEquals(VerificationResult.EventTooLarge, verifier.verify(event, null, shouldVerify = true, fromAggregator = false))
    }

    @Test
    fun eventSubscriptionCapsSubscriptionsPerConnection() = runBlocking {
        val (conn, session) = recordingConnection(scope)
        try {
            repeat(EventSubscription.MAX_SUBSCRIPTIONS_PER_CONNECTION) { idx ->
                EventSubscription.subscribe(
                    subscriptionId = "sub-$idx",
                    filters = setOf(EventFilter(kinds = setOf(1), limit = 1)),
                    connection = conn,
                    appDatabase = db,
                    objectMapper = JacksonMapper.mapper,
                    count = false,
                )
            }
            assertEquals(EventSubscription.MAX_SUBSCRIPTIONS_PER_CONNECTION, EventSubscription.count())

            EventSubscription.subscribe(
                subscriptionId = "sub-overflow",
                filters = setOf(EventFilter(kinds = setOf(1), limit = 1)),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = false,
            )
            assertEquals(EventSubscription.MAX_SUBSCRIPTIONS_PER_CONNECTION, EventSubscription.count())
            waitUntil { session.sentFrames.any { it.contains("sub-overflow") && it.contains("too many concurrent subscriptions") } }
            assertTrue(session.sentFrames.any { it.contains("sub-overflow") && it.contains("too many concurrent subscriptions") })
        } finally {
            conn.finalize()
        }
    }

    @Test
    fun relayMessageHandlerRejectsExcessiveFiltersPerReq() = runBlocking {
        val server = CustomWebSocketServer("127.0.0.1", 4869, db, context, scope) {}
        val handler = RelayMessageHandler(server, db, JacksonMapper.mapper)
        val (conn, session) = recordingConnection(scope)
        try {
            val filters = (1..25).joinToString(",") { """{"kinds":[1],"limit":1}""" }
            handler.process("""["REQ","many-filters",$filters]""", conn)
            waitUntil { session.sentFrames.any { it.contains("many-filters") && it.contains("too many filters") } }
            assertTrue(session.sentFrames.any { it.contains("many-filters") && it.contains("too many filters") })
        } finally {
            conn.finalize()
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun negentropyRejectsMalformedPayloadAndEnforcesGlobalSessionCapAndTtl() = runBlocking {
        db.eventDao().insertEvents(
            listOf(EventEntity("1".repeat(64), "a".repeat(64), 1_700_000_000L, 1, "hi", "0".repeat(128))),
        )
        val clientStorage = StorageVector().apply {
            insert(1_700_000_001L, "2".repeat(64))
            seal()
        }
        val validInitialHex = Negentropy(clientStorage, 50_000L).initiate().toHexString()

        val filterNode = JacksonMapper.mapper.readTree("""{"kinds":[1]}""")
        val connections = mutableListOf<Pair<Connection, RecordingWebSocketSession>>()
        try {
            val (badConn, badSession) = recordingConnection(scope)
            connections.add(badConn to badSession)
            NegentropyHandler.handleOpen(badConn, "s-bad", filterNode, "6100", db, JacksonMapper.mapper)
            waitUntil { badSession.sentFrames.any { it.contains("s-bad") && it.contains("invalid negentropy message") } }
            assertTrue(badSession.sentFrames.any { it.contains("s-bad") && it.contains("invalid negentropy message") })

            repeat(4) { connIdx ->
                val pair = recordingConnection(scope)
                connections.add(pair)
                repeat(4) { subIdx ->
                    NegentropyHandler.handleOpen(pair.first, "s-$connIdx-$subIdx", filterNode, validInitialHex, db, JacksonMapper.mapper)
                }
            }
            val (extraConn, extraSession) = recordingConnection(scope)
            connections.add(extraConn to extraSession)
            NegentropyHandler.handleOpen(extraConn, "s-over", filterNode, validInitialHex, db, JacksonMapper.mapper)
            waitUntil { extraSession.sentFrames.any { it.contains("s-over") && it.contains("capacity reached") } }
            assertTrue(extraSession.sentFrames.any { it.contains("s-over") && it.contains("capacity reached") })

            NegentropyHandler.pruneExpiredSessions(System.currentTimeMillis() + NegentropyHandler.SESSION_TTL_MS + 1_000L)
            extraSession.sentFrames.clear()
            NegentropyHandler.handleOpen(extraConn, "s-after-prune", filterNode, validInitialHex, db, JacksonMapper.mapper)
            waitUntil { extraSession.sentFrames.any { it.contains("s-after-prune") && it.startsWith("[\"NEG-MSG\"") } }
            assertTrue(extraSession.sentFrames.any { it.contains("s-after-prune") && it.startsWith("[\"NEG-MSG\"") })
        } finally {
            connections.forEach { it.first.finalize() }
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            delay(20)
        }
    }
}
