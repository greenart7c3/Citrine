package com.greenart7c3.citrine.server

import com.greenart7c3.citrine.database.EventWithTags
import com.greenart7c3.citrine.server.nip29.GroupManager
import com.greenart7c3.citrine.server.nip29.GroupState
import com.greenart7c3.citrine.server.nip29.Nip29
import com.greenart7c3.citrine.utils.KINDS_PRIVATE_EVENTS
import com.vitorpamplona.quartz.nip01Core.core.Event

object AuthGate {
    enum class Denial { AUTH_REQUIRED, RESTRICTED }

    /**
     * Why [connection] may not run [filter], or null when it may.
     *
     * Filters that explicitly target a managed private group's content (`#h`) or a hidden
     * group's metadata (`#d` + 39xxx kinds) without being authenticated as a member are
     * denied early, regardless of the global auth toggle. That is a courtesy signal: the
     * per-event [canRead] filter in [EventRepository.subscribe] and the live fanout remain
     * the actual boundary for filters that never mention the group id or omit kinds.
     */
    fun check(filter: EventFilter, connection: Connection): Denial? = nip29Check(filter, connection)
        ?: if (targetsPersonalEvents(filter)) participantCheck(filter, connection) else null

    fun filterCouldMatchPrivateEvents(filter: EventFilter): Boolean = filter.kinds.isEmpty() ||
        filter.kinds.any { KINDS_PRIVATE_EVENTS.contains(it) }

    fun canRead(event: Event, connection: Connection?): Boolean = canReadPersonalEvent(event, connection) &&
        GroupManager.canRead(event, connection)

    fun canRead(dbEvent: EventWithTags, connection: Connection?): Boolean = canReadPersonalEvent(dbEvent, connection) &&
        GroupManager.canRead(dbEvent, connection)

    private fun canReadPersonalEvent(event: Event, connection: Connection?): Boolean {
        if (!KINDS_PRIVATE_EVENTS.contains(event.kind)) return true
        val users = connection?.users ?: return false
        if (users.isEmpty()) return false
        return users.contains(event.pubKey) ||
            event.tags.any { it.size >= 2 && it[0] == "p" && users.contains(it[1]) }
    }

    private fun canReadPersonalEvent(dbEvent: EventWithTags, connection: Connection?): Boolean {
        if (!KINDS_PRIVATE_EVENTS.contains(dbEvent.event.kind)) return true
        val users = connection?.users ?: return false
        if (users.isEmpty()) return false
        return users.contains(dbEvent.event.pubkey) ||
            dbEvent.tags.any { it.col0Name == "p" && it.col1Value != null && users.contains(it.col1Value) }
    }

    private fun targetsPersonalEvents(filter: EventFilter): Boolean = filter.kinds.any { KINDS_PRIVATE_EVENTS.contains(it) } ||
        (filter.kinds.isEmpty() && (filter.tags.contains("p") || filter.authors.isNotEmpty()))

    private fun participantCheck(filter: EventFilter, connection: Connection): Denial? = when {
        connection.users.isEmpty() -> Denial.AUTH_REQUIRED
        isParticipant(filter, connection) -> null
        else -> Denial.RESTRICTED
    }

    private fun isParticipant(filter: EventFilter, connection: Connection): Boolean {
        val senders = filter.authors
        val receivers = filter.tags["p"].orEmpty()
        val allSendersAuthed = senders.isNotEmpty() && senders.all { connection.users.contains(it) }
        val allReceiversAuthed = receivers.isNotEmpty() && receivers.all { connection.users.contains(it) }
        return allSendersAuthed || allReceiversAuthed
    }

    private fun nip29Check(filter: EventFilter, connection: Connection): Denial? {
        if (!GroupManager.hasGroups()) return null
        val hGroups = filter.tags["h"].orEmpty().mapNotNull { GroupManager.get(it) }
        val inviteDenial = if (filter.kinds.any { it in Nip29.INVITE_SECRET_KINDS } && hGroups.isNotEmpty()) {
            inviteSecretDenial(hGroups, connection)
        } else {
            null
        }
        return inviteDenial ?: protectedGroupDenial(filter, hGroups, connection)
    }

    private fun protectedGroupDenial(filter: EventFilter, hGroups: List<GroupState>, connection: Connection): Denial? {
        val contentGroups = hGroups.filter { it.isPrivate }
        val metadataGroups = if (filter.kinds.any { it in Nip29.METADATA_KINDS }) {
            filter.tags["d"].orEmpty().mapNotNull { GroupManager.get(it) }
                .filter { it.isHidden }
        } else {
            emptyList()
        }
        val protectedGroups = contentGroups + metadataGroups
        if (protectedGroups.isEmpty()) return null
        if (connection.users.isEmpty()) return Denial.AUTH_REQUIRED
        val allowed = protectedGroups.all { group ->
            connection.users.any { user ->
                GroupManager.isPrivileged(group, user) || (!group.isDeleted && group.isMember(user))
            }
        }
        return if (allowed) null else Denial.RESTRICTED
    }

    private fun inviteSecretDenial(groups: List<GroupState>, connection: Connection): Denial? {
        if (connection.users.isEmpty()) return Denial.AUTH_REQUIRED
        val allPrivileged = groups.all { group ->
            connection.users.any { user -> GroupManager.isPrivileged(group, user) }
        }
        return if (allPrivileged) null else Denial.RESTRICTED
    }
}
