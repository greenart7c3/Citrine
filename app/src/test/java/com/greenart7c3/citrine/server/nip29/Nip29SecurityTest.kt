package com.greenart7c3.citrine.server.nip29

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.database.EventWithTags
import com.greenart7c3.citrine.database.TagEntity
import com.greenart7c3.citrine.server.CustomWebSocketServer
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.server.recordingConnection
import com.greenart7c3.citrine.service.RelayIdentity
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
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
}
