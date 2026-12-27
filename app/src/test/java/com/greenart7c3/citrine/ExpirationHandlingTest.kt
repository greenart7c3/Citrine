package com.greenart7c3.citrine

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.database.toEventWithTags
import com.greenart7c3.citrine.server.CustomWebSocketServer.VerificationResult
import com.greenart7c3.citrine.server.EventFilter
import com.greenart7c3.citrine.server.EventRepository
import com.greenart7c3.citrine.server.EventRepository.SelectMode
import com.greenart7c3.citrine.server.EventVerifier
import com.greenart7c3.citrine.server.OlderThan
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.greenart7c3.citrine.service.EventCleanup
import com.greenart7c3.citrine.service.MaintenanceCoordinator
import com.greenart7c3.citrine.ui.ContactsViewModel
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip02FollowList.ContactListEvent
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.utils.TimeUtils
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExpirationHandlingTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var historyDb: AppDatabase
    private lateinit var scope: CoroutineScope

    private var savedDeleteOlderThan = OlderThan.NEVER
    private var savedNeverDeleteFrom: Set<String> = emptySet()
    private var savedPreservedKinds: Set<Int> = emptySet()
    private var savedMaxEventSize = 0
    private var savedAllowedKinds: Set<Int> = emptySet()
    private var savedRejectedKinds: Set<Int> = emptySet()
    private var savedAllowedPubKeys: Set<String> = emptySet()
    private var savedAllowedTaggedPubKeys: Set<String> = emptySet()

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
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        savedDeleteOlderThan = Settings.deleteEventsOlderThan
        savedNeverDeleteFrom = Settings.neverDeleteFrom
        savedPreservedKinds = Settings.preservedKindsFromDeletion
        savedMaxEventSize = Settings.maxEventSize
        savedAllowedKinds = Settings.allowedKinds
        savedRejectedKinds = Settings.rejectedKinds
        savedAllowedPubKeys = Settings.allowedPubKeys
        savedAllowedTaggedPubKeys = Settings.allowedTaggedPubKeys

        Settings.deleteEventsOlderThan = OlderThan.NEVER
        Settings.neverDeleteFrom = emptySet()
        Settings.preservedKindsFromDeletion = emptySet()
        Settings.maxEventSize = 0
        Settings.allowedKinds = emptySet()
        Settings.rejectedKinds = emptySet()
        Settings.allowedPubKeys = emptySet()
        Settings.allowedTaggedPubKeys = emptySet()

        GroupManager.clear()
        Citrine.cancelJob()
        Citrine.job = null
        Citrine.isImportingEvents = false
    }

    @After
    fun tearDown() {
        Citrine.cancelJob()
        Citrine.job = null
        Citrine.isImportingEvents = false
        GroupManager.clear()

        Settings.deleteEventsOlderThan = savedDeleteOlderThan
        Settings.neverDeleteFrom = savedNeverDeleteFrom
        Settings.preservedKindsFromDeletion = savedPreservedKinds
        Settings.maxEventSize = savedMaxEventSize
        Settings.allowedKinds = savedAllowedKinds
        Settings.rejectedKinds = savedRejectedKinds
        Settings.allowedPubKeys = savedAllowedPubKeys
        Settings.allowedTaggedPubKeys = savedAllowedTaggedPubKeys

        scope.cancel()
        historyDb.close()
        db.close()
    }

    private fun testEvent(
        idSeed: String,
        kind: Int = 1,
        createdAt: Long = TimeUtils.now(),
        tags: Array<Array<String>> = emptyArray(),
        content: String = "content-$idSeed",
    ): Event = Event(
        id = idSeed.padEnd(64, '0').take(64),
        pubKey = pub,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content,
        sig = "0".repeat(128),
    )

    private fun countTags(database: AppDatabase, eventId: String): Int {
        val cursor = database.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM TagEntity WHERE pkEvent = ?",
            arrayOf(eventId),
        )
        return cursor.use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    @Test
    fun toEventWithTagsMatchesQuartzExpirationAcrossMalformedLeadingTags() {
        val targetExpiry = 1_900_000_000L

        val singleValid = testEvent(
            idSeed = "1",
            tags = arrayOf(arrayOf("expiration", targetExpiry.toString())),
        )
        assertEquals(singleValid.expiration(), singleValid.toEventWithTags().event.expiresAt)
        assertEquals(targetExpiry, singleValid.toEventWithTags().event.expiresAt)

        val missingValueFirst = testEvent(
            idSeed = "2",
            tags = arrayOf(
                arrayOf("expiration"),
                arrayOf("expiration", targetExpiry.toString()),
            ),
        )
        assertEquals(missingValueFirst.expiration(), missingValueFirst.toEventWithTags().event.expiresAt)
        assertEquals(targetExpiry, missingValueFirst.toEventWithTags().event.expiresAt)

        val emptyValueFirst = testEvent(
            idSeed = "3",
            tags = arrayOf(
                arrayOf("expiration", ""),
                arrayOf("expiration", targetExpiry.toString()),
            ),
        )
        assertEquals(emptyValueFirst.expiration(), emptyValueFirst.toEventWithTags().event.expiresAt)
        assertEquals(targetExpiry, emptyValueFirst.toEventWithTags().event.expiresAt)

        val nonNumericFirst = testEvent(
            idSeed = "4",
            tags = arrayOf(
                arrayOf("expiration", "not-a-number"),
                arrayOf("expiration", targetExpiry.toString()),
            ),
        )
        assertEquals(nonNumericFirst.expiration(), nonNumericFirst.toEventWithTags().event.expiresAt)
        assertEquals(targetExpiry, nonNumericFirst.toEventWithTags().event.expiresAt)

        val onlyMalformed = testEvent(
            idSeed = "5",
            tags = arrayOf(
                arrayOf("expiration"),
                arrayOf("expiration", ""),
                arrayOf("expiration", "abc"),
            ),
        )
        assertNull(onlyMalformed.expiration())
        assertNull(onlyMalformed.toEventWithTags().event.expiresAt)

        val noExpirationTag = testEvent(idSeed = "6", tags = arrayOf(arrayOf("t", "nostr")))
        assertNull(noExpirationTag.expiration())
        assertNull(noExpirationTag.toEventWithTags().event.expiresAt)
    }

    @Test
    fun boundaryExpirationMatchesQuartzInDaoAndRepository() = runBlocking {
        val boundaryNow = 2_000_000_000L
        val pastEntity = EventEntity("1".repeat(64), pub, 100L, 1, "past", "0".repeat(128), expiresAt = boundaryNow - 1)
        val exactEntity = EventEntity("2".repeat(64), pub, 100L, 1, "exact", "0".repeat(128), expiresAt = boundaryNow)
        val futureEntity = EventEntity("3".repeat(64), pub, 100L, 1, "future", "0".repeat(128), expiresAt = boundaryNow + 1)
        val noneEntity = EventEntity("4".repeat(64), pub, 100L, 1, "none", "0".repeat(128), expiresAt = null)
        db.eventDao().insertEvents(listOf(pastEntity, exactEntity, futureEntity, noneEntity))

        db.eventDao().deleteEventsWithExpirations(boundaryNow)

        assertFalse(db.eventDao().existsById(pastEntity.id))
        assertFalse(db.eventDao().existsById(exactEntity.id))
        assertTrue(db.eventDao().existsById(futureEntity.id))
        assertTrue(db.eventDao().existsById(noneEntity.id))

        val (querySql, _) = EventRepository.createQuery(EventFilter(), SelectMode.FULL_EVENTS)
        assertTrue(querySql.contains("(EventEntity.expiresAt IS NULL OR EventEntity.expiresAt > ?)"))

        db.eventDao().deleteAll()
        val liveNow = TimeUtils.now()
        val livePast = EventEntity("5".repeat(64), pub, liveNow, 1, "livePast", "0".repeat(128), expiresAt = liveNow - 10)
        val liveExact = EventEntity("6".repeat(64), pub, liveNow, 1, "liveExact", "0".repeat(128), expiresAt = liveNow)
        val liveFuture = EventEntity("7".repeat(64), pub, liveNow, 1, "liveFuture", "0".repeat(128), expiresAt = liveNow + 3_600)
        val liveNone = EventEntity("8".repeat(64), pub, liveNow, 1, "liveNone", "0".repeat(128), expiresAt = null)
        db.eventDao().insertEvents(listOf(livePast, liveExact, liveFuture, liveNone))

        val queriedIds = EventRepository.query(db, EventFilter()).map { it.event.id }.toSet()
        assertEquals(setOf(liveFuture.id, liveNone.id), queriedIds)
        assertEquals(2, EventRepository.countQuery(db, EventFilter()))
    }

    @Test
    fun cleanupPurgesExpiredHistoryPreservesUnexpiredHistoryAndFiltersContactsViewModel() = runBlocking {
        val now = TimeUtils.now()
        val tenDaysAgo = now - 10L * 86_400L

        val expiredContact = testEvent(
            idSeed = "1",
            kind = ContactListEvent.KIND,
            createdAt = now - 100L,
            tags = arrayOf(arrayOf("p", "b".repeat(64)), arrayOf("expiration", (now - 10L).toString())),
        )
        val oldUnexpiredContact = testEvent(
            idSeed = "2",
            kind = ContactListEvent.KIND,
            createdAt = tenDaysAgo,
            tags = arrayOf(arrayOf("p", "c".repeat(64))),
        )
        val futureContact = testEvent(
            idSeed = "3",
            kind = ContactListEvent.KIND,
            createdAt = now - 50L,
            tags = arrayOf(arrayOf("p", "d".repeat(64)), arrayOf("expiration", (now + 3_600L).toString())),
        )
        val boundaryContact = testEvent(
            idSeed = "4",
            kind = ContactListEvent.KIND,
            createdAt = now - 20L,
            tags = arrayOf(arrayOf("p", "e".repeat(64)), arrayOf("expiration", now.toString())),
        )
        val oldNote = testEvent(idSeed = "5", kind = 1, createdAt = tenDaysAgo)

        listOf(expiredContact, oldUnexpiredContact, oldNote).forEach {
            db.eventDao().insertEventWithTagsWithoutFanout(db, it.toEventWithTags())
        }
        listOf(expiredContact, oldUnexpiredContact, futureContact, boundaryContact).forEach {
            historyDb.eventDao().insertEventWithTagsWithoutFanout(historyDb, it.toEventWithTags())
        }

        val expectedLive = setOf(oldUnexpiredContact.id, futureContact.id)
        assertEquals(expectedLive, historyDb.eventDao().getContactLists(pub, now).map { it.event.id }.toSet())
        assertEquals(expectedLive, ContactsViewModel(db, historyDb).contactLists(pub).map { it.id }.toSet())

        Settings.deleteEventsOlderThan = OlderThan.DAY
        assertTrue(EventCleanup(scope).eventsToDelete(db, historyDatabase = historyDb, runAgeRetention = true))

        assertTrue(Citrine.job?.isCompleted == true)
        assertFalse(db.eventDao().existsById(expiredContact.id))
        assertFalse(db.eventDao().existsById(oldUnexpiredContact.id))
        assertFalse(db.eventDao().existsById(oldNote.id))
        assertFalse(historyDb.eventDao().existsById(expiredContact.id))
        assertFalse(historyDb.eventDao().existsById(boundaryContact.id))
        assertEquals(0, countTags(db, expiredContact.id))
        assertEquals(0, countTags(historyDb, expiredContact.id))
        assertTrue(historyDb.eventDao().existsById(oldUnexpiredContact.id))
        assertTrue(historyDb.eventDao().existsById(futureContact.id))
    }

    @Test
    fun eventsToDeleteWaitsForPriorJobAndRespectsImportFlagAndCancellation() = runBlocking {
        val now = TimeUtils.now()
        val expiredEvent = testEvent(
            idSeed = "a",
            tags = arrayOf(arrayOf("expiration", (now - 30L).toString())),
        )
        db.eventDao().insertEventWithTagsWithoutFanout(db, expiredEvent.toEventWithTags())

        val cleanup = EventCleanup(scope)

        Citrine.isImportingEvents = true
        assertFalse(cleanup.eventsToDelete(db, historyDb))
        assertTrue(db.eventDao().existsById(expiredEvent.id))
        assertNull(Citrine.job)
        Citrine.isImportingEvents = false

        val releaseImportWait = CompletableDeferred<Unit>()
        val priorJobBeforeImport = scope.launch { releaseImportWait.await() }
        Citrine.job = priorJobBeforeImport
        val skippedAfterWait = async(start = CoroutineStart.UNDISPATCHED) { cleanup.eventsToDelete(db, historyDb) }
        assertTrue(skippedAfterWait.isActive)
        Citrine.isImportingEvents = true
        releaseImportWait.complete(Unit)
        assertFalse(skippedAfterWait.await())
        assertTrue(db.eventDao().existsById(expiredEvent.id))
        assertSame(priorJobBeforeImport, Citrine.job)
        Citrine.isImportingEvents = false

        val releasePrior = CompletableDeferred<Unit>()
        val priorCompletedNormally = AtomicBoolean(false)
        val priorJob = scope.launch {
            releasePrior.await()
            priorCompletedNormally.set(true)
        }
        Citrine.job = priorJob
        val waitedCleanup = async(start = CoroutineStart.UNDISPATCHED) { cleanup.eventsToDelete(db, historyDb) }
        assertTrue(waitedCleanup.isActive)
        assertTrue(db.eventDao().existsById(expiredEvent.id))
        releasePrior.complete(Unit)
        assertTrue(waitedCleanup.await())
        assertTrue(priorCompletedNormally.get())
        assertFalse(priorJob.isCancelled)
        assertFalse(db.eventDao().existsById(expiredEvent.id))
        assertTrue(Citrine.job?.isCompleted == true)

        val cancelledScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        cancelledScope.cancel()
        val cancelledCleanup = EventCleanup(cancelledScope)
        assertFalse(cancelledCleanup.eventsToDelete(db, historyDb))
    }

    @Test
    fun eventsToDeleteAwaitsReplacementJobWithoutOverwritingIt() = runBlocking {
        val now = TimeUtils.now()
        val expiredEvent = testEvent(
            idSeed = "b",
            tags = arrayOf(arrayOf("expiration", (now - 30L).toString())),
        )
        db.eventDao().insertEventWithTagsWithoutFanout(db, expiredEvent.toEventWithTags())

        val cleanup = EventCleanup(scope)
        val releaseFirst = CompletableDeferred<Unit>()
        val firstJob = scope.launch { releaseFirst.await() }
        Citrine.job = firstJob

        val cleanupDeferred = async(start = CoroutineStart.UNDISPATCHED) { cleanup.eventsToDelete(db, historyDb) }
        assertTrue(cleanupDeferred.isActive)

        val releaseReplacement = CompletableDeferred<Unit>()
        val replacementCompleted = AtomicBoolean(false)
        val replacementJob = scope.launch {
            releaseReplacement.await()
            replacementCompleted.set(true)
        }
        Citrine.job = replacementJob
        firstJob.cancel()
        firstJob.join()
        yield()

        assertTrue(cleanupDeferred.isActive)
        assertSame(replacementJob, Citrine.job)
        assertFalse(replacementJob.isCancelled)
        assertTrue(db.eventDao().existsById(expiredEvent.id))

        releaseReplacement.complete(Unit)
        assertTrue(cleanupDeferred.await())
        assertTrue(replacementCompleted.get())
        assertFalse(replacementJob.isCancelled)
        assertFalse(db.eventDao().existsById(expiredEvent.id))
        assertTrue(Citrine.job?.isCompleted == true)
    }

    @Test
    fun maintenanceCoordinatorSequencesCleanupBeforeBackupAndGuardsReentrancy() = runBlocking {
        val now = TimeUtils.now()
        val expiredMain = testEvent(
            idSeed = "1",
            tags = arrayOf(arrayOf("expiration", (now - 30L).toString())),
        )
        val expiredHistory = testEvent(
            idSeed = "2",
            kind = ContactListEvent.KIND,
            tags = arrayOf(arrayOf("expiration", (now - 30L).toString())),
        )
        db.eventDao().insertEventWithTagsWithoutFanout(db, expiredMain.toEventWithTags())
        historyDb.eventDao().insertEventWithTagsWithoutFanout(historyDb, expiredHistory.toEventWithTags())

        val cleanup = EventCleanup(scope)
        val coordinator = MaintenanceCoordinator(scope, cleanup, ageRetentionIntervalMs = 60_000L)

        val releaseBlockingPrior = CompletableDeferred<Unit>()
        Citrine.job = scope.launch { releaseBlockingPrior.await() }

        val backupCount = AtomicInteger(0)
        val mainCleanAtBackup = AtomicBoolean(false)
        val historyCleanAtBackup = AtomicBoolean(false)
        val idleAtBackup = AtomicBoolean(false)

        val firstTick = coordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { historyDb },
            nowMs = 10_000L,
            isAutoBackupDue = { true },
            isBackupIdle = { Citrine.job == null || Citrine.job?.isCompleted == true },
            startAutoBackup = {
                backupCount.incrementAndGet()
                runBlocking {
                    mainCleanAtBackup.set(!db.eventDao().existsById(expiredMain.id))
                    historyCleanAtBackup.set(!historyDb.eventDao().existsById(expiredHistory.id))
                }
                idleAtBackup.set(Citrine.job?.isCompleted == true && !Citrine.isImportingEvents)
            },
        )
        assertNotNull(firstTick)

        val overlappingTick = coordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { historyDb },
            nowMs = 10_500L,
            isAutoBackupDue = { true },
            isBackupIdle = { true },
            startAutoBackup = { backupCount.incrementAndGet() },
        )
        assertNull(overlappingTick)

        releaseBlockingPrior.complete(Unit)
        firstTick?.join()

        assertEquals(1, backupCount.get())
        assertTrue(mainCleanAtBackup.get())
        assertTrue(historyCleanAtBackup.get())
        assertTrue(idleAtBackup.get())
    }

    @Test
    fun maintenanceCoordinatorDefersAgeRetentionAndSkipsBackupWhenCleanupSkippedOrCancelled() = runBlocking {
        val now = TimeUtils.now()
        val oldNote = testEvent(idSeed = "9", kind = 1, createdAt = now - 10L * 86_400L)
        db.eventDao().insertEventWithTagsWithoutFanout(db, oldNote.toEventWithTags())
        Settings.deleteEventsOlderThan = OlderThan.DAY

        val cleanup = EventCleanup(scope)
        val coordinator = MaintenanceCoordinator(scope, cleanup, ageRetentionIntervalMs = 60_000L)
        val backupCount = AtomicInteger(0)

        Citrine.isImportingEvents = true
        assertNull(
            coordinator.scheduleCleanupAndBackup(
                database = db,
                historyDatabaseProvider = { historyDb },
                nowMs = 10_000L,
                isAutoBackupDue = { true },
                isBackupIdle = { true },
                startAutoBackup = { backupCount.incrementAndGet() },
            ),
        )
        assertEquals(0, backupCount.get())
        assertTrue(db.eventDao().existsById(oldNote.id))

        Citrine.isImportingEvents = false
        val followUpTick = coordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { historyDb },
            nowMs = 15_000L,
            isAutoBackupDue = { false },
            isBackupIdle = { true },
            startAutoBackup = { backupCount.incrementAndGet() },
        )
        assertNotNull(followUpTick)
        followUpTick?.join()
        assertFalse(db.eventDao().existsById(oldNote.id))

        val cancelledCleanupScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        cancelledCleanupScope.cancel()
        val cancelledCoordinator = MaintenanceCoordinator(scope, EventCleanup(cancelledCleanupScope))
        val cancelledTick = cancelledCoordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { historyDb },
            nowMs = 20_000L,
            isAutoBackupDue = { true },
            isBackupIdle = { true },
            startAutoBackup = { backupCount.incrementAndGet() },
        )
        assertNotNull(cancelledTick)
        cancelledTick?.join()
        assertEquals(0, backupCount.get())
    }

    @Test
    fun verifierEnforcesNip40ExpirationWithoutConnectionWhilePreservingNip70AndUnverifiedPaths() = runBlocking {
        val now = TimeUtils.now()
        val verifier = EventVerifier(db, verifySignature = { true })

        val expired = testEvent(
            idSeed = "1",
            tags = arrayOf(arrayOf("expiration", (now - 60L).toString())),
        )
        val malformedThenExpired = testEvent(
            idSeed = "2",
            tags = arrayOf(
                arrayOf("expiration", ""),
                arrayOf("expiration", (now - 60L).toString()),
            ),
        )
        val future = testEvent(
            idSeed = "3",
            tags = arrayOf(arrayOf("expiration", (now + 3_600L).toString())),
        )
        val protectedEvent = testEvent(
            idSeed = "4",
            tags = arrayOf(arrayOf("-")),
        )

        assertEquals(
            VerificationResult.Expired,
            verifier.verify(expired, connection = null, shouldVerify = true, fromAggregator = false),
        )
        assertEquals(
            VerificationResult.Expired,
            verifier.verify(malformedThenExpired, connection = null, shouldVerify = true, fromAggregator = false),
        )
        assertEquals(
            VerificationResult.Valid,
            verifier.verify(future, connection = null, shouldVerify = true, fromAggregator = false),
        )
        assertEquals(
            VerificationResult.Valid,
            verifier.verify(protectedEvent, connection = null, shouldVerify = true, fromAggregator = false),
        )
        assertEquals(
            VerificationResult.Valid,
            verifier.verify(expired, connection = null, shouldVerify = false, fromAggregator = false),
        )
    }
}
