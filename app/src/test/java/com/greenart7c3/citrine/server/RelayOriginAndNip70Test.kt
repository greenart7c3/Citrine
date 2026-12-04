package com.greenart7c3.citrine.server

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RelayOriginAndNip70Test {
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope
    private var savedUseTor = false
    private var savedHost = ""
    private var savedPort = 0
    private var savedWebClients: Map<String, String> = emptyMap()

    @Before
    fun setUp() {
        savedUseTor = Settings.useTor
        savedHost = Settings.host
        savedPort = Settings.port
        savedWebClients = Settings.webClients.toMap()
        Settings.host = "127.0.0.1"
        Settings.port = 4869
        Settings.webClients.clear()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    @After
    fun tearDown() {
        Settings.useTor = savedUseTor
        Settings.host = savedHost
        Settings.port = savedPort
        Settings.webClients.clear()
        Settings.webClients.putAll(savedWebClients)
        scope.cancel()
        db.close()
    }

    @Test
    fun nip70ProtectedEventRequiresAuthOnLoopbackWhenTorIsEnabled() = runBlocking {
        val authorPub = "a".repeat(64)
        val protectedEvent = Event(
            id = "e".repeat(64),
            pubKey = authorPub,
            createdAt = TimeUtils.now(),
            kind = 1,
            tags = arrayOf(arrayOf("-")),
            content = "protected note",
            sig = "f".repeat(128),
        )
        val verifier = EventVerifier(db) { true }

        Settings.useTor = true
        val (unauthConn, _) = recordingConnection(scope, remoteHost = "127.0.0.1", remoteAddress = "127.0.0.1")
        val (authedConn, _) = recordingConnection(
            scope,
            users = mutableSetOf(authorPub),
            remoteHost = "127.0.0.1",
            remoteAddress = "127.0.0.1",
        )
        try {
            assertEquals(
                CustomWebSocketServer.VerificationResult.AuthRequiredForProtectedEvent,
                verifier.verify(protectedEvent, unauthConn, shouldVerify = true, fromAggregator = false),
            )
            assertEquals(
                CustomWebSocketServer.VerificationResult.Valid,
                verifier.verify(protectedEvent, authedConn, shouldVerify = true, fromAggregator = false),
            )
        } finally {
            unauthConn.finalize()
            authedConn.finalize()
        }
    }

    @Test
    fun webSocketOriginCheckRejectsUntrustedWebAndNsiteOrigins() {
        Settings.webClients["/jumble"] = "content://jumble"

        assertTrue(RelayHostValidator.isAllowedWebSocketOrigin(null))
        assertTrue(RelayHostValidator.isAllowedWebSocketOrigin("http://127.0.0.1:4869"))
        assertTrue(RelayHostValidator.isAllowedWebSocketOrigin("http://localhost:4869"))
        assertTrue(RelayHostValidator.isAllowedWebSocketOrigin("http://jumble.localhost:4869"))
        assertFalse(RelayHostValidator.isAllowedWebSocketOrigin("https://evil.example"))
        assertFalse(RelayHostValidator.isAllowedWebSocketOrigin("http://nsite1234567890abcdef.localhost:4869"))
        assertFalse(RelayHostValidator.isAllowedWebSocketOrigin("null"))
    }
}
