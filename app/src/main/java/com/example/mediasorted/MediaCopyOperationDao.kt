package com.example.mediasorted

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

@Dao
interface MediaCopyOperationDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(operation: MediaCopyOperationEntity)

    @Query("SELECT * FROM media_copy_operations WHERE operationId = :operationId")
    suspend fun getByOperationId(operationId: String): MediaCopyOperationEntity?

    @Query(
        "SELECT * FROM media_copy_operations " +
            "WHERE eventId = :eventId ORDER BY attemptNo ASC"
    )
    suspend fun getByEventId(eventId: Int): List<MediaCopyOperationEntity>

    @Update
    suspend fun update(operation: MediaCopyOperationEntity)

    @Delete
    suspend fun delete(operation: MediaCopyOperationEntity)
}
