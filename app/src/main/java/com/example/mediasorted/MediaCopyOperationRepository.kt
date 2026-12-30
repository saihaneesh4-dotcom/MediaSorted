package com.example.mediasorted

class MediaCopyOperationRepository(
    private val mediaCopyOperationDao: MediaCopyOperationDao
) {

    suspend fun getByOperationId(operationId: String): MediaCopyOperationEntity? {
        return mediaCopyOperationDao.getByOperationId(operationId)
    }

    suspend fun getByEventId(eventId: Int): List<MediaCopyOperationEntity> {
        return mediaCopyOperationDao.getByEventId(eventId)
    }
}
