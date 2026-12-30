package com.example.mediasorted

import androidx.room.Dao
import androidx.room.Query

@Dao
interface MediaCopyOperationDao {

    @Query("SELECT * FROM media_copy_operations WHERE operationId = :operationId")
    suspend fun getByOperationId(operationId: String): MediaCopyOperationEntity?

    @Query(
        "SELECT * FROM media_copy_operations " +
            "WHERE eventId = :eventId ORDER BY attemptNo ASC"
    )
    suspend fun getByEventId(eventId: Int): List<MediaCopyOperationEntity>
}
