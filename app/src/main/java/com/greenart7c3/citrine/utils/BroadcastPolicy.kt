package com.greenart7c3.citrine.utils

import com.greenart7c3.citrine.server.nip29.GroupManager
import com.greenart7c3.citrine.server.nip29.Nip29
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip40Expiration.isExpired
import com.vitorpamplona.quartz.nip70ProtectedEvts.isProtected

fun isEligibleForExternalBroadcast(event: Event, includePrivateKinds: Boolean = false): Boolean = when {
    event.isProtected() -> false
    event.isEphemeral() -> false
    event.isExpired() -> false
    !includePrivateKinds && KINDS_PRIVATE_EVENTS.contains(event.kind) -> false
    event.kind in Nip29.INVITE_SECRET_KINDS -> false
    targetsRestrictedManagedGroup(event) -> false
    else -> true
}

private fun targetsRestrictedManagedGroup(event: Event): Boolean {
    val groupIds = GroupManager.groupIdsOf(event)
    if (groupIds.isEmpty()) return false
    if (!GroupManager.isLoaded) return true
    return groupIds.any { id ->
        val group = GroupManager.get(id) ?: return@any false
        group.isPrivate || group.isHidden || group.isDeleted
    }
}
