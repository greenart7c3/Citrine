package com.greenart7c3.citrine.server.nip29

import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.server.CustomWebSocketServer
import com.greenart7c3.citrine.service.RelayIdentity
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.TimeUtils

sealed class Nip29Result {
    /** Not a managed-group event — continue down the normal processing path. */
    object NotApplicable : Nip29Result()

    /** Refuse the event. [message] is the full NIP-01 OK reason, prefix included. */
    data class Reject(val message: String) : Nip29Result()

    /** Store the event normally, then run [postSave] (membership changes, regens). */
    data class Accept(val postSave: (suspend () -> Unit)? = null) : Nip29Result()
}

/**
 * NIP-29 write-path rules, applied by [CustomWebSocketServer.innerProcessEvent] after an
 * event passes normal verification. Events for group ids this relay doesn't manage
 * always return [Nip29Result.NotApplicable] so mirrored/backed-up group content from
 * other relays keeps flowing unmanaged.
 */
object Nip29Handler {
    private val HEX_KEY_REGEX = Regex("^[0-9a-f]{64}$")

    suspend fun process(event: Event, server: CustomWebSocketServer, db: AppDatabase): Nip29Result {
        if (event.kind in Nip29.METADATA_KINDS) return metadataEvent(event)
        val groupIds = GroupManager.groupIdsOf(event)
        return when {
            groupIds.isEmpty() -> Nip29Result.NotApplicable
            !GroupManager.isLoaded -> Nip29Result.Reject("error: groups are still loading")
            groupIds.size > 1 -> multiGroupRefusal(event.kind, groupIds)
            else -> singleGroupProcess(event, groupIds.single(), server, db)
        }
    }

    private fun multiGroupRefusal(kind: Int, groupIds: List<String>): Nip29Result {
        val touchesManagedGroup = kind == Nip29.KIND_CREATE_GROUP ||
            groupIds.any { GroupManager.get(it) != null }
        return if (touchesManagedGroup) {
            Nip29Result.Reject("invalid: event cannot reference multiple groups")
        } else {
            Nip29Result.NotApplicable
        }
    }

    private fun singleGroupProcess(event: Event, groupId: String, server: CustomWebSocketServer, db: AppDatabase): Nip29Result {
        if (event.kind == Nip29.KIND_CREATE_GROUP) return createGroup(event, groupId, server, db)
        val group = GroupManager.get(groupId) ?: return Nip29Result.NotApplicable
        return if (group.isDeleted) {
            Nip29Result.Reject("blocked: group '$groupId' has been deleted")
        } else {
            groupEvent(event, group, groupId, server, db)
        }
    }

    private fun metadataEvent(event: Event): Nip29Result {
        if (!GroupManager.isLoaded) return Nip29Result.Reject("error: groups are still loading")
        val groupIds = GroupManager.groupIdsOf(event)
        val managedTargets = groupIds.mapNotNull { GroupManager.get(it) }
        return when {
            managedTargets.isEmpty() -> Nip29Result.NotApplicable
            managedTargets.any { it.isDeleted } -> Nip29Result.Reject("blocked: group has been deleted")
            groupIds.size > 1 -> Nip29Result.Reject("invalid: group metadata event cannot target multiple groups")
            event.pubKey == GroupManager.relayPubKey -> Nip29Result.NotApplicable
            else -> Nip29Result.Reject("blocked: group metadata events can only be published by this relay")
        }
    }

    private fun createGroup(event: Event, groupId: String, server: CustomWebSocketServer, db: AppDatabase): Nip29Result = when {
        !Nip29.isValidGroupId(groupId) -> Nip29Result.Reject("invalid: group id must be 1-64 characters of a-z, A-Z, 0-9, - or _")
        GroupManager.get(groupId) != null -> Nip29Result.Reject("duplicate: group '$groupId' already exists on this relay")
        else -> Nip29Result.Accept {
            if (GroupManager.createGroup(db, groupId, event) != null) {
                GroupManager.scheduleRegen(server, groupId)
            }
        }
    }

    private fun groupEvent(event: Event, group: GroupState, groupId: String, server: CustomWebSocketServer, db: AppDatabase): Nip29Result = when (event.kind) {
        Nip29.KIND_PUT_USER,
        Nip29.KIND_REMOVE_USER,
        Nip29.KIND_EDIT_METADATA,
        Nip29.KIND_DELETE_EVENT,
        Nip29.KIND_DELETE_GROUP,
        Nip29.KIND_CREATE_INVITE,
        Nip29.KIND_UPDATE_PIN_LIST,
        -> moderate(event, group, server, db)

        Nip29.KIND_JOIN_REQUEST -> joinRequest(event, group, server, db)

        Nip29.KIND_LEAVE_REQUEST -> leaveRequest(event, group, server)

        else -> {
            if (isRefusedPoster(group, event.pubKey)) {
                Nip29Result.Reject("restricted: not a member of group '$groupId'")
            } else {
                Nip29Result.Accept()
            }
        }
    }

    private fun isRefusedPoster(group: GroupState, pubkey: String): Boolean = group.isRestricted && !group.isMember(pubkey) && !GroupManager.isPrivileged(group, pubkey)

    private fun moderate(event: Event, group: GroupState, server: CustomWebSocketServer, db: AppDatabase): Nip29Result {
        if (!GroupManager.isPrivileged(group, event.pubKey)) {
            return Nip29Result.Reject("restricted: missing permission to moderate group '${group.id}'")
        }
        if (event.kind in Nip29.STATE_MUTATING_MODERATION_KINDS && event.createdAt < group.updatedAt) {
            return Nip29Result.Reject("invalid: moderation event is older than current group state")
        }

        return when (event.kind) {
            Nip29.KIND_PUT_USER -> Nip29Result.Accept { putUsers(event, group, server, db) }

            Nip29.KIND_REMOVE_USER -> Nip29Result.Accept { removeUsers(event, group, server, db) }

            Nip29.KIND_EDIT_METADATA -> Nip29Result.Accept {
                GroupManager.editMetadata(db, group.id, event)
                GroupManager.scheduleRegen(server, group.id)
            }

            Nip29.KIND_DELETE_EVENT -> Nip29Result.Accept { deleteGroupEvents(event, group, db) }

            Nip29.KIND_DELETE_GROUP -> Nip29Result.Accept {
                GroupManager.deleteGroup(db, group.id, keepEventId = event.id)
            }

            Nip29.KIND_CREATE_INVITE -> createInvite(event, group, db)

            Nip29.KIND_UPDATE_PIN_LIST -> Nip29Result.Accept()

            else -> Nip29Result.NotApplicable
        }
    }

    private suspend fun putUsers(event: Event, group: GroupState, server: CustomWebSocketServer, db: AppDatabase) {
        taggedPubkeys(event).forEach { tag ->
            GroupManager.putUser(db, group.id, tag[1], GroupState.rolesFromPTag(tag), event.createdAt)
        }
        GroupManager.scheduleRegen(server, group.id)
    }

    private suspend fun removeUsers(event: Event, group: GroupState, server: CustomWebSocketServer, db: AppDatabase) {
        taggedPubkeys(event).forEach { tag ->
            GroupManager.removeUser(db, group.id, tag[1], event.createdAt)
        }
        GroupManager.scheduleRegen(server, group.id)
    }

    private suspend fun deleteGroupEvents(event: Event, group: GroupState, db: AppDatabase) {
        val targetIds = event.tags
            .filter { it.size > 1 && it[0] == "e" }
            .map { it[1] }
            .filter { it != event.id }
        targetIds.forEach { targetId ->
            val target = db.eventDao().getById(targetId) ?: return@forEach
            val belongsToGroup = target.tags.any { it.col0Name == "h" && it.col1Value == group.id }
            if (belongsToGroup) {
                db.eventDao().delete(listOf(targetId))
            }
        }
    }

    private fun createInvite(event: Event, group: GroupState, db: AppDatabase): Nip29Result {
        val code = event.tags.firstOrNull { it.size > 1 && it[0] == "code" }?.get(1)
        return if (code.isNullOrBlank()) {
            Nip29Result.Reject("invalid: create-invite requires a code tag")
        } else {
            Nip29Result.Accept {
                GroupManager.addInvite(db, group.id, code, event.createdAt)
            }
        }
    }

    private fun joinRequest(event: Event, group: GroupState, server: CustomWebSocketServer, db: AppDatabase): Nip29Result {
        if (group.isMember(event.pubKey)) {
            return Nip29Result.Reject("duplicate: already a member of group '${group.id}'")
        }
        val requiredCode = if (group.isClosed) {
            val code = event.tags.firstOrNull { it.size > 1 && it[0] == "code" }?.get(1)
            if (code == null || code !in group.invites) {
                return Nip29Result.Reject("blocked: group '${group.id}' is closed, a valid invite code is required")
            }
            code
        } else {
            null
        }
        return Nip29Result.Accept {
            if (requiredCode != null && !GroupManager.consumeInvite(db, group.id, requiredCode)) {
                return@Accept
            }
            issueRelaySignedMembershipEvent(server, group.id, event.pubKey, add = true)
        }
    }

    private fun leaveRequest(event: Event, group: GroupState, server: CustomWebSocketServer): Nip29Result {
        if (!group.isMember(event.pubKey)) {
            return Nip29Result.Accept()
        }
        return Nip29Result.Accept {
            issueRelaySignedMembershipEvent(server, group.id, event.pubKey, add = false)
        }
    }

    private suspend fun issueRelaySignedMembershipEvent(server: CustomWebSocketServer, groupId: String, pubkey: String, add: Boolean) {
        val signer = RelayIdentity.signer()
        val kind = if (add) Nip29.KIND_PUT_USER else Nip29.KIND_REMOVE_USER
        val tags = if (add) {
            arrayOf(arrayOf("h", groupId), arrayOf("p", pubkey, Nip29.ROLE_MEMBER))
        } else {
            arrayOf(arrayOf("h", groupId), arrayOf("p", pubkey))
        }
        val signed: Event = signer.sign(
            createdAt = maxOf(TimeUtils.now(), GroupManager.get(groupId)?.updatedAt ?: 0L),
            kind = kind,
            tags = tags,
            content = "",
        )
        server.innerProcessEvent(signed, connection = null, shouldVerify = false)
    }

    private fun taggedPubkeys(event: Event): List<Array<String>> = event.tags.filter {
        it.size > 1 && it[0] == "p" && HEX_KEY_REGEX.matches(it[1])
    }
}
