package com.greenart7c3.citrine.server

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.database.EventWithTags
import com.greenart7c3.citrine.database.TagEntity
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.server.nip29.GroupManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AuthGatePrivateEventsTest {
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope
    private val attackerPub = "a".repeat(64)
    private val victimPub = "b".repeat(64)
    private val peerPub = "c".repeat(64)

    @Before
    fun setUp() {
        GroupManager.clear()
        EventSubscription.closeAll()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val handler = CoroutineExceptionHandler { _, _ -> }
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + handler)
        EventSubscription.install(scope, handler) {}
    }

    @After
    fun tearDown() {
        EventSubscription.closeAll()
        GroupManager.clear()
        scope.cancel()
        db.close()
    }

    private suspend fun insertEvent(
        id: String,
        pubkey: String,
        kind: Int,
        content: String = "secret keyword",
        pTag: String? = null,
    ): EventWithTags {
        val entity = EventEntity(
            id = id,
            pubkey = pubkey,
            createdAt = 1_700_000_000L,
            kind = kind,
            content = content,
            sig = "0".repeat(128),
        )
        val tags = if (pTag != null) {
            listOf(
                TagEntity(
                    pkEvent = id,
                    position = 0,
                    col0Name = "p",
                    col1Value = pTag,
                    col2Differentiator = null,
                    col3Amount = null,
                    col4Plus = emptyList(),
                    kind = kind,
                ),
            )
        } else {
            emptyList()
        }
        val withTags = EventWithTags(entity, tags)
        db.eventDao().insertEvents(listOf(entity))
        if (tags.isNotEmpty()) {
            db.eventDao().insertTags(tags)
        }
        return withTags
    }

    @Test
    fun isParticipantRejectsMixedAttackerAndVictimFilters() {
        val (conn, _) = recordingConnection(scope, users = mutableSetOf(attackerPub))
        try {
            val mixedReceivers = EventFilter(
                kinds = setOf(4, 30078),
                tags = mapOf("p" to setOf(attackerPub, victimPub)),
            )
            assertEquals(AuthGate.Denial.RESTRICTED, AuthGate.check(mixedReceivers, conn))

            val mixedAuthors = EventFilter(
                kinds = setOf(4, 30078),
                authors = setOf(attackerPub, victimPub),
            )
            assertEquals(AuthGate.Denial.RESTRICTED, AuthGate.check(mixedAuthors, conn))

            val ownReceiver = EventFilter(
                kinds = setOf(4),
                tags = mapOf("p" to setOf(attackerPub)),
            )
            assertNull(AuthGate.check(ownReceiver, conn))

            val ownSenderToPeer = EventFilter(
                kinds = setOf(4),
                authors = setOf(attackerPub),
                tags = mapOf("p" to setOf(peerPub)),
            )
            assertNull(AuthGate.check(ownSenderToPeer, conn))
        } finally {
            conn.finalize()
        }
    }

    @Test
    fun unauthenticatedEmptyKindsFilterExcludesPrivateEventsAcrossReqCountNegentropyAndLiveFanout() = runBlocking {
        insertEvent("pub1", victimPub, kind = 1, content = "public needle")
        insertEvent("dm1", victimPub, kind = 4, content = "private needle", pTag = peerPub)
        insertEvent("app1", victimPub, kind = 30078, content = "appdata needle")
        insertEvent("gw1", peerPub, kind = 1059, content = "giftwrap needle", pTag = victimPub)

        val (conn, rec) = recordingConnection(scope)
        try {
            EventSubscription.subscribe(
                subscriptionId = "sub-unauth",
                filters = setOf(EventFilter(since = 0L)),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = false,
            )
            waitUntil { rec.sentFrames.any { it.startsWith("[\"EOSE\"") } }
            val reqFrames = rec.sentFrames.toList()
            assertTrue(reqFrames.any { it.contains("\"pub1\"") })
            assertFalse(reqFrames.any { it.contains("\"dm1\"") || it.contains("\"app1\"") || it.contains("\"gw1\"") })

            rec.sentFrames.clear()
            EventSubscription.subscribe(
                subscriptionId = "cnt-unauth",
                filters = setOf(EventFilter(since = 0L)),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = true,
            )
            waitUntil { rec.sentFrames.any { it.startsWith("[\"COUNT\"") } }
            assertTrue(rec.sentFrames.any { it.contains("\"count\":1") })

            rec.sentFrames.clear()
            val livePrivate = insertEvent("dm-live", victimPub, kind = 4, content = "live secret", pTag = peerPub)
            EventSubscription.executeAll(livePrivate, null)
            delay(150)
            assertFalse(rec.sentFrames.any { it.contains("\"dm-live\"") })
        } finally {
            conn.finalize()
        }
    }

    @Test
    fun authenticatedEmptyKindsFilterDeliversOnlyOwnPrivateEvents() = runBlocking {
        insertEvent("pub1", victimPub, kind = 1, content = "hello")
        insertEvent("victim-dm", victimPub, kind = 4, content = "victim secret", pTag = peerPub)
        insertEvent("own-dm", attackerPub, kind = 4, content = "attacker own", pTag = peerPub)
        insertEvent("to-attacker-dm", peerPub, kind = 4, content = "to attacker", pTag = attackerPub)

        val (conn, rec) = recordingConnection(scope, users = mutableSetOf(attackerPub))
        try {
            EventSubscription.subscribe(
                subscriptionId = "sub-authed",
                filters = setOf(EventFilter(since = 0L)),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = false,
            )
            waitUntil { rec.sentFrames.any { it.startsWith("[\"EOSE\"") } }
            val frames = rec.sentFrames.toList()
            assertTrue(frames.any { it.contains("\"pub1\"") })
            assertTrue(frames.any { it.contains("\"own-dm\"") })
            assertTrue(frames.any { it.contains("\"to-attacker-dm\"") })
            assertFalse(frames.any { it.contains("\"victim-dm\"") })

            rec.sentFrames.clear()
            EventSubscription.subscribe(
                subscriptionId = "cnt-authed",
                filters = setOf(EventFilter(since = 0L)),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = true,
            )
            waitUntil { rec.sentFrames.any { it.startsWith("[\"COUNT\"") } }
            assertTrue(rec.sentFrames.any { it.contains("\"count\":3") })
        } finally {
            conn.finalize()
        }
    }

    @Test
    fun deniedSubscriptionIsRemovedAndNeverReceivesLiveFanout() = runBlocking {
        val (conn, rec) = recordingConnection(scope)
        try {
            EventSubscription.subscribe(
                subscriptionId = "denied-dm",
                filters = setOf(EventFilter(kinds = setOf(4), tags = mapOf("p" to setOf(victimPub)))),
                connection = conn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = false,
            )
            waitUntil { rec.sentFrames.any { it.startsWith("[\"CLOSED\"") } }
            assertTrue(rec.sentFrames.any { it.contains("auth-required") })
            assertEquals(0, EventSubscription.count())
            assertFalse(EventSubscription.containsConnection(conn))

            rec.sentFrames.clear()
            val liveDm = insertEvent("dm-after-deny", peerPub, kind = 4, content = "secret", pTag = victimPub)
            EventSubscription.executeAll(liveDm, null)
            delay(150)
            assertFalse(rec.sentFrames.any { it.contains("\"dm-after-deny\"") })
        } finally {
            conn.finalize()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            delay(20)
        }
    }
}
