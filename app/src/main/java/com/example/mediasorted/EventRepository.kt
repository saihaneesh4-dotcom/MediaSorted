package com.example.mediasorted

import kotlinx.coroutines.flow.Flow

class EventRepository(
    private val mediaEventDao: MediaEventDao
) {

    // Insert an event. Returns -1 if it is a duplicate.
    suspend fun insertEvent(event: MediaEventEntity): Long {
        return mediaEventDao.insertEvent(event)
    }

    // Observe all events
    fun getAllEvents(): Flow<List<MediaEventEntity>> {
        return mediaEventDao.getAllEvents()
    }

    // Get events waiting to be processed
    suspend fun getPendingEvents(): List<MediaEventEntity> {
        return mediaEventDao.getPendingEvents()
    }

    suspend fun getPendingDocumentEvents(): List<MediaEventEntity> {
        return mediaEventDao.getPendingDocumentEvents()
    }

    // Find pending WhatsApp documents by filename.
    suspend fun getPendingDocumentEventsByFileName(
        fileName: String
    ): List<MediaEventEntity> {
        return mediaEventDao.getPendingDocumentEventsByFileName(fileName)
    }

    // Get an event by its database ID
    suspend fun getEventById(eventId: Int): MediaEventEntity? {
        return mediaEventDao.getEventById(eventId)
    }

    // Check whether an event already exists
    suspend fun eventExists(eventKey: String): Boolean {
        return mediaEventDao.eventExists(eventKey)
    }

    // Delete an event
    suspend fun deleteEvent(event: MediaEventEntity) {
        mediaEventDao.deleteEvent(event)
    }

    // Delete completed events
    suspend fun deleteCompletedEvents() {
        mediaEventDao.deleteCompletedEvents()
    }

    /**
     * Temporary legacy compatibility API for WhatsAppDocumentObserver.
     * Scheduled for removal in Stage 2B/2C after observer integration.
     */
    @Deprecated("Temporary legacy API; use claimAndPrepareOperation after observer integration")
    suspend fun claimEvent(eventId: Int): Int {
        return mediaEventDao.claimEvent(eventId)
    }

    /** Temporary legacy compatibility API; scheduled for removal in Stage 2B/2C. */
    @Deprecated("Temporary legacy API; use completeOperation after observer integration")
    suspend fun completeEvent(eventId: Int): Int {
        return mediaEventDao.completeEvent(eventId)
    }

    /** Temporary legacy compatibility API; scheduled for removal in Stage 2B/2C. */
    @Deprecated("Temporary legacy API; use retryOperation after observer integration")
    suspend fun failEvent(eventId: Int, error: String): Int {
        return mediaEventDao.failEvent(eventId, error)
    }

    suspend fun claimAndPrepareOperation(
        eventId: Int,
        input: PreparedCopyOperationInput,
        processingStartedAt: Long = System.currentTimeMillis()
    ): ClaimOperationResult {
        return mediaEventDao.claimAndPrepareOperation(
            eventId,
            input,
            processingStartedAt
        )
    }

    suspend fun completeOperation(
        eventId: Int,
        operationId: String,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        return mediaEventDao.completeOperation(eventId, operationId, updatedAt)
    }

    suspend fun retryOperation(
        eventId: Int,
        operationId: String,
        error: String,
        retrySafety: RetrySafety,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        return mediaEventDao.retryOperation(
            eventId,
            operationId,
            error,
            retrySafety,
            updatedAt
        )
    }

    suspend fun blockOperation(
        eventId: Int,
        operationId: String,
        error: String,
        updatedAt: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        return mediaEventDao.blockOperation(eventId, operationId, error, updatedAt)
    }
}
