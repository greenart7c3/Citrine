package com.greenart7c3.citrine.utils

import com.greenart7c3.citrine.server.nip29.GroupManager
import com.greenart7c3.citrine.server.nip29.GroupState
import com.greenart7c3.citrine.server.nip29.Nip29
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.TimeUtils
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BroadcastPolicyTest {
    private val pub = "a".repeat(64)

    @Before
    fun setUp() {
        GroupManager.clear()
        GroupManager.groups["priv"] = GroupState(id = "priv", isPrivate = true)
        GroupManager.groups["hid"] = GroupState(id = "hid", isHidden = true)
        GroupManager.groups["pub"] = GroupState(id = "pub", isPrivate = false, isHidden = false)
    }

    @After
    fun tearDown() {
        GroupManager.clear()
    }

    private fun event(kind: Int, tags: Array<Array<String>> = emptyArray()): Event = Event(
        id = "1".repeat(64),
        pubKey = pub,
        createdAt = TimeUtils.now(),
        kind = kind,
        tags = tags,
        content = "body",
        sig = "0".repeat(128),
    )

    @Test
    fun blocksProtectedEphemeralExpiredPrivateAndRestrictedGroupEvents() {
        assertTrue(isEligibleForExternalBroadcast(event(1)))
        assertTrue(isEligibleForExternalBroadcast(event(9, arrayOf(arrayOf("h", "pub")))))

        assertFalse(isEligibleForExternalBroadcast(event(1, arrayOf(arrayOf("-")))))
        assertFalse(isEligibleForExternalBroadcast(event(1, arrayOf(arrayOf("-"))), includePrivateKinds = true))

        assertFalse(isEligibleForExternalBroadcast(event(20001)))
        assertFalse(isEligibleForExternalBroadcast(event(1, arrayOf(arrayOf("expiration", "1")))))

        assertFalse(isEligibleForExternalBroadcast(event(4)))
        assertTrue(isEligibleForExternalBroadcast(event(4), includePrivateKinds = true))

        assertFalse(isEligibleForExternalBroadcast(event(9, arrayOf(arrayOf("h", "priv")))))
        assertFalse(isEligibleForExternalBroadcast(event(9, arrayOf(arrayOf("h", "priv"))), includePrivateKinds = true))
        assertFalse(isEligibleForExternalBroadcast(event(Nip29.KIND_GROUP_METADATA, arrayOf(arrayOf("d", "hid")))))
        assertFalse(isEligibleForExternalBroadcast(event(Nip29.KIND_CREATE_INVITE, arrayOf(arrayOf("h", "pub"), arrayOf("code", "secret")))))
        assertFalse(isEligibleForExternalBroadcast(event(Nip29.KIND_JOIN_REQUEST, arrayOf(arrayOf("h", "pub"), arrayOf("code", "secret")))))
    }
}
