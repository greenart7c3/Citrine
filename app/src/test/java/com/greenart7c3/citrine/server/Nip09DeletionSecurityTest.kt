package com.greenart7c3.citrine.server

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import com.greenart7c3.citrine.database.TagEntity
import com.greenart7c3.citrine.server.CustomWebSocketServer.VerificationResult
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip23LongContent.LongFormContentEvent
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Nip09DeletionSecurityTest {
    private lateinit var db: AppDatabase
    private lateinit var verifier: EventVerifier

    private val attackerPub = "a".repeat(64)
    private val victimPub = "b".repeat(64)

    @Before
    fun setUp() {
        GroupManager.clear()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        verifier = EventVerifier(db, verifySignature = { true })
    }

    @After
    fun tearDown() {
        GroupManager.clear()
        db.close()
    }

    @Test
    fun foreignKind5CannotPreemptivelyCensorVictimEventByETag() = runBlocking {
        val victimEventId = "1".repeat(64)
        val attackerDeleteId = "2".repeat(64)
        db.eventDao().insertEvents(
            listOf(EventEntity(attackerDeleteId, attackerPub, 500L, 5, "", "0".repeat(128))),
        )
        db.eventDao().insertTags(
            listOf(
                TagEntity(
                    pkEvent = attackerDeleteId,
                    position = 0,
                    col0Name = "e",
                    col1Value = victimEventId,
                    col2Differentiator = null,
                    col3Amount = null,
                    col4Plus = emptyList(),
                    kind = 5,
                ),
            ),
        )

        val victimEvent = Event(victimEventId, victimPub, 400L, 1, emptyArray(), "hello", "0".repeat(128))
        assertEquals(VerificationResult.Valid, verifier.verify(victimEvent, null, shouldVerify = true, fromAggregator = false))

        val victimDeleteId = "3".repeat(64)
        db.eventDao().insertEvents(
            listOf(EventEntity(victimDeleteId, victimPub, 600L, 5, "", "0".repeat(128))),
        )
        db.eventDao().insertTags(
            listOf(
                TagEntity(
                    pkEvent = victimDeleteId,
                    position = 0,
                    col0Name = "e",
                    col1Value = victimEventId,
                    col2Differentiator = null,
                    col3Amount = null,
                    col4Plus = emptyList(),
                    kind = 5,
                ),
            ),
        )
        assertEquals(VerificationResult.Deleted, verifier.verify(victimEvent, null, shouldVerify = true, fromAggregator = false))
    }

    @Test
    fun foreignKind5WithOverflowTimestampAndATagIsRejectedAndCannotCensorVictim() = runBlocking {
        val address = "30023:$victimPub:slug"
        val overflowTimestamp = Int.MAX_VALUE.toLong() + 10_000L
        val attackerDelete = Event(
            id = "4".repeat(64),
            pubKey = attackerPub,
            createdAt = overflowTimestamp,
            kind = 5,
            tags = arrayOf(arrayOf("a", address)),
            content = "",
            sig = "0".repeat(128),
        )
        assertEquals(
            VerificationResult.TaggedPubKeyMismatch,
            verifier.verify(attackerDelete, null, shouldVerify = true, fromAggregator = false),
        )

        db.eventDao().insertEvents(
            listOf(EventEntity(attackerDelete.id, attackerPub, overflowTimestamp, 5, "", "0".repeat(128))),
        )
        db.eventDao().insertTags(
            listOf(
                TagEntity(
                    pkEvent = attackerDelete.id,
                    position = 0,
                    col0Name = "a",
                    col1Value = address,
                    col2Differentiator = null,
                    col3Amount = null,
                    col4Plus = emptyList(),
                    kind = 5,
                ),
            ),
        )

        val victimArticle = LongFormContentEvent(
            id = "5".repeat(64),
            pubKey = victimPub,
            createdAt = 1_700_000_000L,
            tags = arrayOf(arrayOf("d", "slug")),
            content = "article",
            sig = "0".repeat(128),
        )
        assertEquals(VerificationResult.Valid, verifier.verify(victimArticle, null, shouldVerify = true, fromAggregator = false))
    }
}
