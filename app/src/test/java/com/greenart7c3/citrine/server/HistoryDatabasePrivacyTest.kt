package com.greenart7c3.citrine.server

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip02FollowList.ContactListEvent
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
class HistoryDatabasePrivacyTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var historyDb: AppDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var store: EventStore

    private val pub = "a".repeat(64)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        historyDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val handler = CoroutineExceptionHandler { _, _ -> }
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + handler)
        GroupManager.clear()
        EventSubscription.install(scope, handler) {}
        EventSubscription.closeAll()
        store = EventStore(db, context, onEphemeralEventStored = {}, historyDatabase = { historyDb })
    }

    @After
    fun tearDown() {
        EventSubscription.closeAll()
        GroupManager.clear()
        scope.cancel()
        historyDb.close()
        db.close()
    }

    @Test
    fun onlyContactListsMirrorToHistoryAndKind5PropagatesDeletion() = runBlocking {
        val privateAppData = Event(
            id = "1".repeat(64),
            pubKey = pub,
            createdAt = 100L,
            kind = 30078,
            tags = arrayOf(arrayOf("d", "secret-state")),
            content = "private",
            sig = "0".repeat(128),
        )
        store.store(privateAppData, null)
        assertFalse(historyDb.eventDao().existsById(privateAppData.id))

        val contactsOld = Event(
            id = "2".repeat(64),
            pubKey = pub,
            createdAt = 100L,
            kind = ContactListEvent.KIND,
            tags = emptyArray(),
            content = "",
            sig = "0".repeat(128),
        )
        val contactsNew = Event(
            id = "3".repeat(64),
            pubKey = pub,
            createdAt = 200L,
            kind = ContactListEvent.KIND,
            tags = emptyArray(),
            content = "",
            sig = "0".repeat(128),
        )
        store.store(contactsOld, null)
        store.store(contactsNew, null)
        assertTrue(historyDb.eventDao().existsById(contactsNew.id))

        val deleteContacts = Event(
            id = "4".repeat(64),
            pubKey = pub,
            createdAt = 300L,
            kind = 5,
            tags = arrayOf(arrayOf("e", contactsNew.id)),
            content = "",
            sig = "0".repeat(128),
        )
        store.store(deleteContacts, null)
        assertFalse(db.eventDao().existsById(contactsNew.id))
        assertFalse(historyDb.eventDao().existsById(contactsNew.id))
    }
}
