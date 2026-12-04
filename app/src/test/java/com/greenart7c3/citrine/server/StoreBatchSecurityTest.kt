package com.greenart7c3.citrine.server

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.greenart7c3.citrine.server.nip29.GroupState
import com.greenart7c3.citrine.server.nip29.Nip29
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip18Reposts.RepostEvent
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
class StoreBatchSecurityTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var historyDb: AppDatabase
    private lateinit var store: EventStore
    private var savedMaxSize = 0

    private val pubA = "a".repeat(64)
    private val pubB = "b".repeat(64)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        savedMaxSize = Settings.maxEventSize
        Settings.maxEventSize = 100
        GroupManager.clear()
        GroupManager.groups["managed"] = GroupState(id = "managed", isPrivate = true)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        historyDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = EventStore(db, context, onEphemeralEventStored = {}, historyDatabase = { historyDb }, verifySignature = { true })
    }

    @After
    fun tearDown() {
        Settings.maxEventSize = savedMaxSize
        GroupManager.clear()
        historyDb.close()
        db.close()
    }

    @Test
    fun storeBatchRejectsOversizedProtectedRepostManagedGroupAndForeignDeletes() = runBlocking {
        val valid = Event("1".repeat(64), pubA, 100L, 1, emptyArray(), "ok", "0".repeat(128))
        val oversized = Event("2".repeat(64), pubA, 100L, 1, emptyArray(), "x".repeat(101), "0".repeat(128))
        val embeddedProtected = Event("3".repeat(64), pubB, 100L, 1, arrayOf(arrayOf("-")), "secret", "0".repeat(128))
        val protectedRepost = Event("4".repeat(64), pubA, 101L, RepostEvent.KIND, emptyArray(), embeddedProtected.toJson(), "0".repeat(128))
        val managedGroupEvent = Event("5".repeat(64), pubA, 102L, Nip29.KIND_DELETE_EVENT, arrayOf(arrayOf("h", "managed")), "", "0".repeat(128))
        val foreignAddressDelete = Event("6".repeat(64), pubA, 103L, 5, arrayOf(arrayOf("a", "30023:$pubB:slug")), "", "0".repeat(128))

        store.storeBatch(listOf(valid, oversized, protectedRepost, managedGroupEvent, foreignAddressDelete))

        assertTrue(db.eventDao().existsById(valid.id))
        assertFalse(db.eventDao().existsById(oversized.id))
        assertFalse(db.eventDao().existsById(protectedRepost.id))
        assertFalse(db.eventDao().existsById(managedGroupEvent.id))
        assertFalse(db.eventDao().existsById(foreignAddressDelete.id))
    }
}
