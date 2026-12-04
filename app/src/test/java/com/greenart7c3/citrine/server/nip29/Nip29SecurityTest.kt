package com.greenart7c3.citrine.server.nip29

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.database.EventWithTags
import com.greenart7c3.citrine.database.GroupMemberEntity
import com.greenart7c3.citrine.database.TagEntity
import com.greenart7c3.citrine.json.JacksonMapper
import com.greenart7c3.citrine.server.AuthGate
import com.greenart7c3.citrine.server.CustomWebSocketServer
import com.greenart7c3.citrine.server.EventFilter
import com.greenart7c3.citrine.server.EventSubscription
import com.greenart7c3.citrine.server.EventVerifier
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.server.recordingConnection
import com.greenart7c3.citrine.service.RelayIdentity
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
class Nip29SecurityTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var server: CustomWebSocketServer

    private val relayPub = "9".repeat(64)
    private val adminPub = "a".repeat(64)
    private val memberPub = "b".repeat(64)
    private val strangerPub = "c".repeat(64)
    private var savedOwnerPubkey = ""
    private var savedSignerPackage = ""

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        savedOwnerPubkey = Settings.ownerPubkey
        savedSignerPackage = Settings.relaySignerPackageName
        Settings.ownerPubkey = relayPub
        Settings.relaySignerPackageName = "com.test.signer"
        RelayIdentity.install(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val handler = CoroutineExceptionHandler { _, _ -> }
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + handler)
        GroupManager.install(context, scope)
        GroupManager.clear()
        EventSubscription.install(scope, handler) {}
        EventSubscription.closeAll()
        server = CustomWebSocketServer("127.0.0.1", 4869, db, context, scope) {}
    }

    @After
    fun tearDown() {
        GroupManager.clear()
        Settings.ownerPubkey = savedOwnerPubkey
        Settings.relaySignerPackageName = savedSignerPackage
        scope.cancel()
        db.close()
    }

    private fun seedPrivateHiddenGroup(id: String) {
        GroupManager.groups[id] = GroupState(
            id = id,
            isPrivate = true,
            isHidden = true,
            isRestricted = true,
            isClosed = true,
            members = mapOf(
                adminPub to setOf(Nip29.ROLE_ADMIN),
                memberPub to emptySet(),
            ),
            createdAt = 100L,
            updatedAt = 100L,
        )
    }

    @Test
    fun multiHTagCannotBypassPrivateGroupReadOrWriteGate() = runBlocking {
        seedPrivateHiddenGroup("secret")
        val event = Event(
            id = "1".repeat(64),
            pubKey = strangerPub,
            createdAt = 200L,
            kind = 9,
            tags = arrayOf(arrayOf("h", "unmanaged"), arrayOf("h", "secret")),
            content = "sneak",
            sig = "0".repeat(128),
        )

        val result = Nip29Handler.process(event, server, db)
        assertTrue(result is Nip29Result.Reject)

        val (strangerConn, _) = recordingConnection(scope, users = mutableSetOf(strangerPub))
        val (memberConn, _) = recordingConnection(scope, users = mutableSetOf(memberPub))
        assertFalse(GroupManager.canRead(event, strangerConn))
        assertTrue(GroupManager.canRead(event, memberConn))

        val dbEvent = EventWithTags(
            event = EventEntity(event.id, event.pubKey, event.createdAt, event.kind, event.content, event.sig),
            tags = listOf(
                TagEntity(pkEvent = event.id, position = 0, col0Name = "h", col1Value = "unmanaged", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = 9),
                TagEntity(pkEvent = event.id, position = 1, col0Name = "h", col1Value = "secret", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = 9),
            ),
        )
        assertFalse(GroupManager.canRead(dbEvent, strangerConn))
        assertTrue(GroupManager.canRead(dbEvent, memberConn))
    }

    @Test
    fun multiDTagMetadataCannotBypassHiddenGroupGate() = runBlocking {
        seedPrivateHiddenGroup("hidden")
        val event = Event(
            id = "2".repeat(64),
            pubKey = strangerPub,
            createdAt = 200L,
            kind = Nip29.KIND_GROUP_METADATA,
            tags = arrayOf(arrayOf("d", "public-unmanaged"), arrayOf("d", "hidden")),
            content = "",
            sig = "0".repeat(128),
        )

        val result = Nip29Handler.process(event, server, db)
        assertTrue(result is Nip29Result.Reject)

        val (strangerConn, _) = recordingConnection(scope, users = mutableSetOf(strangerPub))
        assertFalse(GroupManager.canRead(event, strangerConn))

        val dbEvent = EventWithTags(
            event = EventEntity(event.id, event.pubKey, event.createdAt, event.kind, event.content, event.sig),
            tags = listOf(
                TagEntity(pkEvent = event.id, position = 0, col0Name = "d", col1Value = "public-unmanaged", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = event.kind),
                TagEntity(pkEvent = event.id, position = 1, col0Name = "d", col1Value = "hidden", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = event.kind),
            ),
        )
        assertFalse(GroupManager.canRead(dbEvent, strangerConn))
    }

    @Test
    fun crossGroupModeration9005CannotCensorOtherGroupsOrGlobalEvents() = runBlocking {
        seedPrivateHiddenGroup("attacker")
        seedPrivateHiddenGroup("victim")
        val targetId = "5".repeat(64)
        val modId = "6".repeat(64)
        db.eventDao().insertEvents(
            listOf(EventEntity(modId, adminPub, 300L, Nip29.KIND_DELETE_EVENT, "", "0".repeat(128))),
        )
        db.eventDao().insertTags(
            listOf(
                TagEntity(pkEvent = modId, position = 0, col0Name = "h", col1Value = "attacker", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = Nip29.KIND_DELETE_EVENT),
                TagEntity(pkEvent = modId, position = 1, col0Name = "e", col1Value = targetId, col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = Nip29.KIND_DELETE_EVENT),
            ),
        )

        val verifier = EventVerifier(db, verifySignature = { true })
        val victimGroupEvent = Event(targetId, memberPub, 250L, 9, arrayOf(arrayOf("h", "victim")), "hi", "0".repeat(128))
        val globalEvent = Event(targetId, memberPub, 250L, 1, emptyArray(), "global", "0".repeat(128))
        val attackerGroupEvent = Event(targetId, memberPub, 250L, 9, arrayOf(arrayOf("h", "attacker")), "same", "0".repeat(128))

        assertEquals(CustomWebSocketServer.VerificationResult.Valid, verifier.verify(victimGroupEvent, null, shouldVerify = true, fromAggregator = false))
        assertEquals(CustomWebSocketServer.VerificationResult.Valid, verifier.verify(globalEvent, null, shouldVerify = true, fromAggregator = false))
        assertEquals(CustomWebSocketServer.VerificationResult.Deleted, verifier.verify(attackerGroupEvent, null, shouldVerify = true, fromAggregator = false))
    }

    @Test
    fun outOfOrderModerationEventIsRejectedAndTimestampAdvances() = runBlocking {
        seedPrivateHiddenGroup("ordered")
        val staleEdit = Event(
            id = "7".repeat(64),
            pubKey = adminPub,
            createdAt = 50L,
            kind = Nip29.KIND_EDIT_METADATA,
            tags = arrayOf(arrayOf("h", "ordered"), arrayOf("public")),
            content = "",
            sig = "0".repeat(128),
        )
        assertTrue(Nip29Handler.process(staleEdit, server, db) is Nip29Result.Reject)

        val freshRemove = Event(
            id = "8".repeat(64),
            pubKey = adminPub,
            createdAt = 250L,
            kind = Nip29.KIND_REMOVE_USER,
            tags = arrayOf(arrayOf("h", "ordered"), arrayOf("p", memberPub)),
            content = "",
            sig = "0".repeat(128),
        )
        val accept = Nip29Handler.process(freshRemove, server, db)
        assertTrue(accept is Nip29Result.Accept)
        GroupManager.removeUser(db, "ordered", memberPub, 250L)
        assertEquals(250L, GroupManager.get("ordered")?.updatedAt)
        assertFalse(GroupManager.get("ordered")?.isMember(memberPub) == true)

        val replayPut = Event(
            id = "9".repeat(64),
            pubKey = adminPub,
            createdAt = 200L,
            kind = Nip29.KIND_PUT_USER,
            tags = arrayOf(arrayOf("h", "ordered"), arrayOf("p", memberPub)),
            content = "",
            sig = "0".repeat(128),
        )
        assertTrue(Nip29Handler.process(replayPut, server, db) is Nip29Result.Reject)
    }

    @Test
    fun unloadedGroupStateFailsClosedAndTombstonedPrivateGroupStaysPrivate() = runBlocking {
        seedPrivateHiddenGroup("tomb")
        GroupManager.markLoading()
        val (strangerConn, _) = recordingConnection(scope, users = mutableSetOf(strangerPub))
        val (ownerConn, _) = recordingConnection(scope, users = mutableSetOf(relayPub))
        val msg = Event("a".repeat(64), memberPub, 300L, 9, arrayOf(arrayOf("h", "tomb")), "secret", "0".repeat(128))

        assertFalse(GroupManager.canRead(msg, strangerConn))
        assertTrue(Nip29Handler.process(msg, server, db) is Nip29Result.Reject)

        GroupManager.isLoaded = true
        GroupManager.deleteGroup(db, "tomb", keepEventId = "b".repeat(64))

        assertTrue(GroupManager.hasPrivateGroups())
        assertFalse(GroupManager.canRead(msg, strangerConn))
        assertTrue(GroupManager.canRead(msg, ownerConn))

        val staleMetadata = Event("c".repeat(64), relayPub, 301L, Nip29.KIND_GROUP_METADATA, arrayOf(arrayOf("d", "tomb")), "", "0".repeat(128))
        assertTrue(Nip29Handler.process(staleMetadata, server, db) is Nip29Result.Reject)
    }

    @Test
    fun createGroupCompletesBeforeOkAckIsSent() = runBlocking {
        val (conn, session) = recordingConnection(scope, users = mutableSetOf(adminPub))
        try {
            val createEvent = Event(
                id = "d".repeat(64),
                pubKey = adminPub,
                createdAt = 400L,
                kind = Nip29.KIND_CREATE_GROUP,
                tags = arrayOf(arrayOf("h", "syncgroup"), arrayOf("private")),
                content = "",
                sig = "0".repeat(128),
            )
            server.innerProcessEvent(createEvent, conn, shouldVerify = false)

            assertTrue(GroupManager.get("syncgroup")?.isPrivate == true)
            assertTrue(GroupManager.get("syncgroup")?.isAdmin(adminPub) == true)
            val deadline = System.currentTimeMillis() + 3_000L
            while (session.sentFrames.isEmpty() && System.currentTimeMillis() < deadline) {
                delay(20)
            }
            assertTrue(session.sentFrames.any { it.contains("\"OK\"") && it.contains(createEvent.id) && it.contains("true") })
        } finally {
            conn.finalize()
        }
    }

    @Test
    fun inviteCodesAreScopedPerGroupSingleUseAndAdminOnlyReadable() = runBlocking {
        seedPrivateHiddenGroup("alpha")
        seedPrivateHiddenGroup("beta")
        listOf("alpha", "beta").forEach { id ->
            db.groupDao().upsertGroup(GroupManager.get(id)!!.toEntity())
            db.groupDao().upsertMember(GroupMemberEntity(id, adminPub, Nip29.ROLE_ADMIN))
            db.groupDao().upsertMember(GroupMemberEntity(id, memberPub, ""))
        }
        GroupManager.addInvite(db, "alpha", "shared-code", 100L)
        GroupManager.addInvite(db, "beta", "shared-code", 101L)

        GroupManager.load(db)
        assertTrue("shared-code" in GroupManager.get("alpha")!!.invites)
        assertTrue("shared-code" in GroupManager.get("beta")!!.invites)

        assertTrue(GroupManager.consumeInvite(db, "alpha", "shared-code"))
        assertFalse(GroupManager.consumeInvite(db, "alpha", "shared-code"))
        assertTrue("shared-code" in GroupManager.get("beta")!!.invites)

        val inviteEvent = Event("e".repeat(64), adminPub, 500L, Nip29.KIND_CREATE_INVITE, arrayOf(arrayOf("h", "beta"), arrayOf("code", "shared-code")), "", "0".repeat(128))
        val joinEvent = Event("f".repeat(64), strangerPub, 501L, Nip29.KIND_JOIN_REQUEST, arrayOf(arrayOf("h", "beta"), arrayOf("code", "shared-code")), "", "0".repeat(128))
        val (strangerConn, _) = recordingConnection(scope, users = mutableSetOf(strangerPub))
        val (memberConn, _) = recordingConnection(scope, users = mutableSetOf(memberPub))
        val (adminConn, _) = recordingConnection(scope, users = mutableSetOf(adminPub))

        assertFalse(GroupManager.canRead(inviteEvent, strangerConn))
        assertFalse(GroupManager.canRead(inviteEvent, memberConn))
        assertTrue(GroupManager.canRead(inviteEvent, adminConn))
        assertFalse(GroupManager.canRead(joinEvent, strangerConn))
        assertFalse(GroupManager.canRead(joinEvent, memberConn))
        assertTrue(GroupManager.canRead(joinEvent, adminConn))
    }

    @Test
    fun hiddenGroupProbeHasNoClosedOracleAndLimitRefillsPastUnauthorizedRows() = runBlocking {
        seedPrivateHiddenGroup("ghost")
        val (strangerConn, session) = recordingConnection(scope)
        try {
            val dProbe = EventFilter(kinds = setOf(Nip29.KIND_GROUP_METADATA), tags = mapOf("d" to setOf("ghost")))
            val hProbe = EventFilter(kinds = setOf(9), tags = mapOf("h" to setOf("ghost")))
            assertNull(AuthGate.check(dProbe, strangerConn))
            assertNull(AuthGate.check(hProbe, strangerConn))

            val publicId = "10".repeat(32)
            val privateId = "20".repeat(32)
            db.eventDao().insertEvents(
                listOf(
                    EventEntity(publicId, memberPub, 100L, 9, "public msg", "0".repeat(128)),
                    EventEntity(privateId, memberPub, 200L, 9, "private msg", "0".repeat(128)),
                ),
            )
            db.eventDao().insertTags(
                listOf(
                    TagEntity(pkEvent = privateId, position = 0, col0Name = "h", col1Value = "ghost", col2Differentiator = null, col3Amount = null, col4Plus = emptyList(), kind = 9),
                ),
            )

            EventSubscription.subscribe(
                subscriptionId = "limit-refill",
                filters = setOf(EventFilter(kinds = setOf(9), limit = 1)),
                connection = strangerConn,
                appDatabase = db,
                objectMapper = JacksonMapper.mapper,
                count = false,
            )
            val deadline = System.currentTimeMillis() + 3_000L
            while (session.sentFrames.none { it.startsWith("[\"EOSE\"") } && System.currentTimeMillis() < deadline) {
                delay(20)
            }
            assertTrue(session.sentFrames.any { it.contains(publicId) })
            assertFalse(session.sentFrames.any { it.contains(privateId) })
        } finally {
            strangerConn.finalize()
        }
    }
}
