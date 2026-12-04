package com.greenart7c3.citrine.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

interface GroupInviteDao {
    @Query("SELECT * FROM GroupInviteEntity")
    suspend fun getAllInvites(): List<GroupInviteEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertInvite(invite: GroupInviteEntity)

    @Query("DELETE FROM GroupInviteEntity WHERE groupId = :groupId AND code = :code")
    suspend fun deleteInvite(groupId: String, code: String): Int

    @Query("DELETE FROM GroupInviteEntity WHERE groupId = :groupId")
    suspend fun deleteInvites(groupId: String)
}

@Dao
interface GroupDao : GroupInviteDao {
    @Query("SELECT * FROM GroupEntity")
    suspend fun getAllGroups(): List<GroupEntity>

    @Query("SELECT * FROM GroupMemberEntity")
    suspend fun getAllMembers(): List<GroupMemberEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertGroupIfAbsent(group: GroupEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroup(group: GroupEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMember(member: GroupMemberEntity)

    @Query("DELETE FROM GroupMemberEntity WHERE groupId = :groupId AND pubkey = :pubkey")
    suspend fun deleteMember(groupId: String, pubkey: String)

    @Query("DELETE FROM GroupMemberEntity WHERE groupId = :groupId")
    suspend fun deleteMembers(groupId: String)

    /** Tombstones the group (blocks id reuse) and clears its membership and invites. */
    @Transaction
    suspend fun tombstoneGroup(group: GroupEntity) {
        upsertGroup(group.copy(isDeleted = true))
        deleteMembers(group.id)
        deleteInvites(group.id)
    }
}
