package com.example.mediasorted

class MediaCopyOperationRepository(
    private val mediaCopyOperationDao: MediaCopyOperationDao
) {

    suspend fun insert(operation: MediaCopyOperationEntity) {
        mediaCopyOperationDao.insert(operation)
    }

    suspend fun getByOperationId(operationId: String): MediaCopyOperationEntity? {
        return mediaCopyOperationDao.getByOperationId(operationId)
    }

    suspend fun getByEventId(eventId: Int): List<MediaCopyOperationEntity> {
        return mediaCopyOperationDao.getByEventId(eventId)
    }

    suspend fun update(operation: MediaCopyOperationEntity) {
        mediaCopyOperationDao.update(operation)
    }

    suspend fun delete(operation: MediaCopyOperationEntity) {
        mediaCopyOperationDao.delete(operation)
    }
}
