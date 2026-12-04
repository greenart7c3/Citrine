package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.server.Settings
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.TimeUtils
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpcAndStorageSecurityTest {
    @Test
    fun pokeyDefaultsToOptInAndRejectsExpiredOrProtectedEvents() {
        Settings.defaultValues()
        assertFalse(Settings.listenToPokeyBroadcasts)

        val pub = "a".repeat(64)
        val regular = Event("1".repeat(64), pub, TimeUtils.now(), 1, emptyArray(), "ok", "0".repeat(128))
        val expired = Event("2".repeat(64), pub, TimeUtils.now(), 1, arrayOf(arrayOf("expiration", "1")), "old", "0".repeat(128))
        val protectedEvent = Event("3".repeat(64), pub, TimeUtils.now(), 1, arrayOf(arrayOf("-")), "priv", "0".repeat(128))

        assertTrue(PokeyReceiver.shouldAcceptBroadcastEvent(regular))
        assertFalse(PokeyReceiver.shouldAcceptBroadcastEvent(expired))
        assertFalse(PokeyReceiver.shouldAcceptBroadcastEvent(protectedEvent))
    }
}
