package com.example.mediasorted

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
abstract class MediaEventDao {

    // Insert a new event.
    // Returns -1 if an event with the same eventKey already exists.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertEvent(event: MediaEventEntity): Long

    // Retrieve all media events
    @Query("SELECT * FROM media_events ORDER BY timestamp DESC")
    abstract fun getAllEvents(): Flow<List<MediaEventEntity>>

    // Retrieve events waiting to be processed
    @Query(
        "SELECT * FROM media_events " +
                "WHERE status = 'PENDING' ORDER BY timestamp ASC"
    )
    abstract suspend fun getPendingEvents(): List<MediaEventEntity>

    @Query(
        """
        SELECT * FROM media_events
        WHERE sourceApp = 'WHATSAPP'
        AND mediaType = 'DOCUMENT'
        AND status = 'PENDING'
        AND fileName IS NOT NULL
        AND TRIM(fileName) != ''
        ORDER BY timestamp ASC
        """
    )
    abstract suspend fun getPendingDocumentEvents(): List<MediaEventEntity>

    // Find pending document events using the exact filename.
    @Query(
        """
    SELECT * FROM media_events
    WHERE fileName = :fileName
    AND mediaType = 'DOCUMENT'
    AND sourceApp = 'WHATSAPP'
    AND status = 'PENDING'
    ORDER BY timestamp ASC
    """
    )
    abstract suspend fun getPendingDocumentEventsByFileName(
        fileName: String
    ): List<MediaEventEntity>

    /**
     * Temporary observer compatibility API. Remove in Stage 2B/2C when the observer
     * supplies a complete PreparedCopyOperationInput and uses claimAndPrepareOperation.
     */
    @Deprecated("Temporary legacy API; use the transactional claimAndPrepareOperation")
    @Query(
        """
    UPDATE media_events
    SET status = 'PROCESSING'
    WHERE id = :eventId AND status = 'PENDING'
    """
    )
    abstract suspend fun claimEvent(eventId: Int): Int


    /** Temporary observer compatibility API scheduled for removal in Stage 2B/2C. */
    @Deprecated("Temporary legacy API; use the transactional completeOperation")
    @Query(
        """
    UPDATE media_events
    SET status = 'COMPLETED',
        lastError = NULL
    WHERE id = :eventId AND status = 'PROCESSING'
    """
    )
    abstract suspend fun completeEvent(eventId: Int): Int


    /** Temporary observer compatibility API scheduled for removal in Stage 2B/2C. */
    @Deprecated("Temporary legacy API; use the transactional retryOperation")
    @Query(
        """
    UPDATE media_events
    SET status = 'PENDING',
        retryCount = retryCount + 1,
        lastError = :error
    WHERE id = :eventId AND status = 'PROCESSING'
    """
    )
    abstract suspend fun failEvent(eventId: Int, error: String): Int

    @Query(
        "SELECT * FROM media_copy_operations " +
            "WHERE operationId = :operationId LIMIT 1"
    )
    protected abstract suspend fun getCopyOperationById(
        operationId: String
    ): MediaCopyOperationEntity?

    @Query(
        "SELECT * FROM media_copy_operations " +
            "WHERE eventId = :eventId " +
            "AND phase NOT IN ('COMPLETED', 'ABANDONED', 'BLOCKED') " +
            "ORDER BY attemptNo DESC LIMIT 1"
    )
    protected abstract suspend fun getActiveCopyOperation(
        eventId: Int
    ): MediaCopyOperationEntity?

    @Query(
        "SELECT COALESCE(MAX(attemptNo), 0) + 1 " +
            "FROM media_copy_operations WHERE eventId = :eventId"
    )
    protected abstract suspend fun getNextCopyAttemptNo(eventId: Int): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertPreparedCopyOperation(
        operation: MediaCopyOperationEntity
    )

    @Query(
        "UPDATE media_events SET status = 'PROCESSING', processingStartedAt = :startedAt " +
            "WHERE id = :eventId AND status = 'PENDING'"
    )
    protected abstract suspend fun setPendingEventProcessing(eventId: Int, startedAt: Long): Int

    @Query(
        "UPDATE media_copy_operations " +
            "SET phase = 'COMPLETED', updatedAt = :updatedAt, lastError = NULL " +
            "WHERE eventId = :eventId AND operationId = :operationId " +
            "AND phase = 'FINAL_VERIFIED'"
    )
    protected abstract suspend fun setCopyOperationCompleted(
        eventId: Int,
        operationId: String,
        updatedAt: Long
    ): Int

    @Query(
        "UPDATE media_events " +
            "SET status = 'COMPLETED', processingStartedAt = NULL, lastError = NULL " +
            "WHERE id = :eventId AND status = 'PROCESSING'"
    )
    protected abstract suspend fun setEventCompleted(eventId: Int): Int

    @Query(
        "UPDATE media_copy_operations " +
            "SET phase = 'ABANDONED', updatedAt = :updatedAt, lastError = :error " +
            "WHERE eventId = :eventId AND operationId = :operationId " +
            "AND phase NOT IN ('COMPLETED', 'ABANDONED', 'BLOCKED')"
    )
    protected abstract suspend fun setCopyOperationAbandoned(
        eventId: Int,
        operationId: String,
        updatedAt: Long,
        error: String
    ): Int

    @Query(
        "UPDATE media_events " +
            "SET status = 'PENDING', processingStartedAt = NULL, " +
            "retryCount = retryCount + 1, lastError = :error " +
            "WHERE id = :eventId AND status = 'PROCESSING'"
    )
    protected abstract suspend fun setEventPendingAfterRetry(eventId: Int, error: String): Int

    @Query(
        "UPDATE media_copy_operations " +
            "SET phase = 'BLOCKED', updatedAt = :updatedAt, lastError = :error " +
            "WHERE eventId = :eventId AND operationId = :operationId " +
            "AND phase NOT IN ('COMPLETED', 'ABANDONED', 'BLOCKED')"
    )
    protected abstract suspend fun setCopyOperationBlocked(
        eventId: Int,
        operationId: String,
        updatedAt: Long,
        error: String
    ): Int

    @Query(
        "UPDATE media_events " +
            "SET status = 'BLOCKED', processingStartedAt = NULL, lastError = :error " +
            "WHERE id = :eventId AND status = 'PROCESSING'"
    )
    protected abstract suspend fun setEventBlocked(eventId: Int, error: String): Int

    @Transaction
    open suspend fun claimAndPrepareOperation(
        eventId: Int,
        input: PreparedCopyOperationInput,
        processingStartedAt: Long = System.currentTimeMillis()
    ): ClaimOperationResult {
        val activeOperation = getActiveCopyOperation(eventId)
        if (activeOperation != null) {
            return ClaimOperationResult.ActiveOperationExists(activeOperation)
        }

        val event = getEventById(eventId) ?: return ClaimOperationResult.EventNotFound
        if (event.status != "PENDING") {
            return ClaimOperationResult.EventNotPending(event.status)
        }

        if (setPendingEventProcessing(eventId, processingStartedAt) != 1) {
            val activeAfterRace = getActiveCopyOperation(eventId)
            if (activeAfterRace != null) {
                return ClaimOperationResult.ActiveOperationExists(activeAfterRace)
            }
            val currentEvent = getEventById(eventId)
                ?: return ClaimOperationResult.EventNotFound
            return ClaimOperationResult.EventNotPending(currentEvent.status)
        }

        val operationId = newCopyOperationId()
        val attemptNo = getNextCopyAttemptNo(eventId)
        val now = System.currentTimeMillis()
        val operation = MediaCopyOperationEntity(
            operationId = operationId,
            eventId = eventId,
            attemptNo = attemptNo,
            phase = CopyOperationPhase.PREPARED.name,
            sourceFileName = input.sourceFileName,
            sourceSha256 = input.sourceSha256,
            sourceSize = input.sourceSize,
            destinationFolderUri = input.destinationFolderUri,
            temporaryRequestedName = input.temporaryRequestedName,
            finalName = input.finalName,
            createdAt = now,
            updatedAt = now
        )
        // Any insert failure escapes this @Transaction method and rolls back the event claim.
        insertPreparedCopyOperation(operation)
        return ClaimOperationResult.Claimed(operation)
    }

    @Transaction
    open suspend fun completeOperation(
        eventId: Int,
        operationId: String,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        val operation = getCopyOperationById(operationId)
            ?: return LifecycleTransitionResult.OperationNotFound
        if (operation.eventId != eventId) {
            return LifecycleTransitionResult.Conflict("Operation belongs to another event")
        }
        val event = getEventById(eventId) ?: return LifecycleTransitionResult.EventNotFound

        if (operation.phase == CopyOperationPhase.COMPLETED.name &&
            event.status == "COMPLETED" && event.processingStartedAt == null
        ) {
            return LifecycleTransitionResult.AlreadyApplied
        }
        if (operation.phase != CopyOperationPhase.FINAL_VERIFIED.name) {
            return LifecycleTransitionResult.Conflict(
                "Copy operation is not FINAL_VERIFIED"
            )
        }
        if (event.status != "PROCESSING") {
            return LifecycleTransitionResult.Conflict("Event or operation is not active")
        }

        check(setCopyOperationCompleted(eventId, operationId, updatedAt) == 1) {
            "Copy operation changed during completion"
        }
        check(setEventCompleted(eventId) == 1) {
            "Event changed during completion"
        }
        return LifecycleTransitionResult.Applied
    }

    @Transaction
    open suspend fun retryOperation(
        eventId: Int,
        operationId: String,
        error: String,
        retrySafety: RetrySafety,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        val operation = getCopyOperationById(operationId)
            ?: return LifecycleTransitionResult.OperationNotFound
        if (operation.eventId != eventId) {
            return LifecycleTransitionResult.Conflict("Operation belongs to another event")
        }
        val event = getEventById(eventId) ?: return LifecycleTransitionResult.EventNotFound

        if (operation.phase == CopyOperationPhase.ABANDONED.name &&
            event.status == "PENDING" && event.processingStartedAt == null
        ) {
            return LifecycleTransitionResult.AlreadyApplied
        }
        if (CopyOperationPhase.entries.none {
                it.name == operation.phase && !it.isTerminal
            } || event.status != "PROCESSING"
        ) {
            return LifecycleTransitionResult.Conflict("Event or operation is not active")
        }
        if (retrySafety != RetrySafety.SAFE_TO_RETRY) {
            return LifecycleTransitionResult.RetryNotSafe
        }

        check(setCopyOperationAbandoned(eventId, operationId, updatedAt, error) == 1) {
            "Copy operation changed during retry"
        }
        check(setEventPendingAfterRetry(eventId, error) == 1) {
            "Event changed during retry"
        }
        return LifecycleTransitionResult.Applied
    }

    @Transaction
    open suspend fun blockOperation(
        eventId: Int,
        operationId: String,
        error: String,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        val operation = getCopyOperationById(operationId)
            ?: return LifecycleTransitionResult.OperationNotFound
        if (operation.eventId != eventId) {
            return LifecycleTransitionResult.Conflict("Operation belongs to another event")
        }
        val event = getEventById(eventId) ?: return LifecycleTransitionResult.EventNotFound

        if (operation.phase == CopyOperationPhase.BLOCKED.name &&
            event.status == "BLOCKED" && event.processingStartedAt == null
        ) {
            return LifecycleTransitionResult.AlreadyApplied
        }
        if (CopyOperationPhase.entries.none {
                it.name == operation.phase && !it.isTerminal
            } || event.status != "PROCESSING"
        ) {
            return LifecycleTransitionResult.Conflict("Event or operation is not active")
        }

        check(setCopyOperationBlocked(eventId, operationId, updatedAt, error) == 1) {
            "Copy operation changed during blocking"
        }
        check(setEventBlocked(eventId, error) == 1) {
            "Event changed during blocking"
        }
        return LifecycleTransitionResult.Applied
    }

    // Retrieve an event using its ID
    @Query("SELECT * FROM media_events WHERE id = :eventId")
    abstract suspend fun getEventById(eventId: Int): MediaEventEntity?

    // Check whether an event already exists
    @Query("SELECT EXISTS(SELECT 1 FROM media_events WHERE eventKey = :eventKey)")
    abstract suspend fun eventExists(eventKey: String): Boolean

    // Delete an event
    @Delete
    abstract suspend fun deleteEvent(event: MediaEventEntity)

    // Delete all completed events
    @Query("DELETE FROM media_events WHERE status = 'COMPLETED'")
    abstract suspend fun deleteCompletedEvents()
}
