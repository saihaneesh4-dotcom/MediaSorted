package com.example.mediasorted

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MediaEventLifecycleTransactionTest {

    private lateinit var database: MediaDatabase
    private lateinit var eventRepository: EventRepository
    private lateinit var eventDao: MediaEventDao
    private lateinit var operationRepository: MediaCopyOperationRepository

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, MediaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        eventDao = database.mediaEventDao()
        eventRepository = EventRepository(eventDao)
        operationRepository = MediaCopyOperationRepository(database.mediaCopyOperationDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun claimSetsProcessingAndCreatesPreparedOperation() = runBlocking {
        val event = insertEvent()

        val result = eventRepository.claimAndPrepareOperation(
            event.id,
            preparedInput(),
            processingStartedAt = 5_000L
        )

        assertTrue(result is ClaimOperationResult.Claimed)
        val operation = (result as ClaimOperationResult.Claimed).operation
        assertEquals(CopyOperationPhase.PREPARED.name, operation.phase)
        assertEquals(event.id, operation.eventId)
        assertEquals(1, operation.attemptNo)
        assertEquals(preparedInput().sourceSha256, operation.sourceSha256)
        assertNotNull(UUID.fromString(operation.operationId))

        val claimedEvent = eventDao.getEventById(event.id)!!
        assertEquals("PROCESSING", claimedEvent.status)
        assertEquals(5_000L, claimedEvent.processingStartedAt)
    }

    @Test
    fun preparedInputRejectsZeroSourceSize() {
        var threwIllegalArgumentException = false
        try {
            PreparedCopyOperationInput(
                sourceFileName = "test.pdf",
                sourceSha256 = "a".repeat(64),
                sourceSize = 0L,
                destinationFolderUri = "content://test/destination",
                temporaryRequestedName = "test__ms_test_a1.partial",
                finalName = "test__ms_test_a1.pdf"
            )
        } catch (_: IllegalArgumentException) {
            threwIllegalArgumentException = true
        }
        assertTrue("Expected zero source size to be rejected", threwIllegalArgumentException)
    }

    @Test
    fun claimRejectsMissingAndNonPendingEventsWithoutCreatingOperation() = runBlocking {
        assertEquals(
            ClaimOperationResult.EventNotFound,
            eventRepository.claimAndPrepareOperation(900, preparedInput(), 1L)
        )

        val completedEvent = insertEvent(status = "COMPLETED")
        val result = eventRepository.claimAndPrepareOperation(
            completedEvent.id,
            preparedInput(),
            2L
        )

        assertEquals(ClaimOperationResult.EventNotPending("COMPLETED"), result)
        assertTrue(operationRepository.getByEventId(completedEvent.id).isEmpty())
        assertNull(eventDao.getEventById(completedEvent.id)?.processingStartedAt)
    }

    @Test
    fun concurrentClaimsCreateExactlyOneActiveOperation() = runBlocking {
        val event = insertEvent()

        val results = coroutineScope {
            listOf(
                async(Dispatchers.Default) {
                    eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 10L)
                },
                async(Dispatchers.Default) {
                    eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 11L)
                }
            ).map { it.await() }
        }

        assertEquals(1, results.count { it is ClaimOperationResult.Claimed })
        assertEquals(1, operationRepository.getByEventId(event.id).size)
        assertTrue(results.any { it is ClaimOperationResult.ActiveOperationExists })
    }

    @Test
    fun attemptsIncreaseSequentiallyAndActiveOperationIsRejected() = runBlocking {
        val event = insertEvent()
        val firstClaim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 20L)
            as ClaimOperationResult.Claimed
        assertEquals(1, firstClaim.operation.attemptNo)

        assertEquals(
            ClaimOperationResult.ActiveOperationExists(firstClaim.operation),
            eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 21L)
        )

        assertEquals(
            LifecycleTransitionResult.Applied,
            eventRepository.retryOperation(
                event.id,
                firstClaim.operation.operationId,
                "transient failure",
                RetrySafety.SAFE_TO_RETRY,
                updatedAt = 22L
            )
        )

        val secondClaim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 23L)
            as ClaimOperationResult.Claimed
        assertEquals(2, secondClaim.operation.attemptNo)
        assertEquals(listOf(1, 2), operationRepository.getByEventId(event.id).map { it.attemptNo })
    }

    @Test
    fun completionIsAtomicAndIdempotent() = runBlocking {
        val event = insertEvent(lastError = "old error")
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 30L)
            as ClaimOperationResult.Claimed
        markFinalVerified(claim.operation.operationId)

        assertEquals(
            LifecycleTransitionResult.Applied,
            eventRepository.completeOperation(event.id, claim.operation.operationId, 31L)
        )
        assertEquals(
            LifecycleTransitionResult.AlreadyApplied,
            eventRepository.completeOperation(event.id, claim.operation.operationId, 32L)
        )
        assertEquals(
            LifecycleTransitionResult.Conflict("Event or operation is not active"),
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "cannot retry completed operation",
                RetrySafety.SAFE_TO_RETRY,
                updatedAt = 33L
            )
        )

        val completedEvent = eventDao.getEventById(event.id)!!
        val completedOperation = operationRepository
            .getByOperationId(claim.operation.operationId)!!
        assertEquals("COMPLETED", completedEvent.status)
        assertNull(completedEvent.processingStartedAt)
        assertNull(completedEvent.lastError)
        assertEquals(CopyOperationPhase.COMPLETED.name, completedOperation.phase)
    }

    @Test
    fun completionFromPreparedIsRejectedWithoutMutation() = runBlocking {
        val event = insertEvent(lastError = "keep this error")
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 34L)
            as ClaimOperationResult.Claimed

        assertEquals(
            LifecycleTransitionResult.Conflict("Copy operation is not FINAL_VERIFIED"),
            eventRepository.completeOperation(event.id, claim.operation.operationId, 35L)
        )

        val unchangedEvent = eventDao.getEventById(event.id)!!
        val unchangedOperation = operationRepository
            .getByOperationId(claim.operation.operationId)!!
        assertEquals("PROCESSING", unchangedEvent.status)
        assertEquals(34L, unchangedEvent.processingStartedAt)
        assertEquals("keep this error", unchangedEvent.lastError)
        assertEquals(CopyOperationPhase.PREPARED.name, unchangedOperation.phase)
        assertNull(unchangedOperation.lastError)
    }

    @Test
    fun retryRequiresExplicitSafetyAndIncrementsOnlyOnce() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 40L)
            as ClaimOperationResult.Claimed

        assertEquals(
            LifecycleTransitionResult.RetryNotSafe,
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "unknown copy outcome",
                RetrySafety.UNSAFE_TO_RETRY,
                updatedAt = 41L
            )
        )
        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)

        assertEquals(
            LifecycleTransitionResult.Applied,
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "safe transient failure",
                RetrySafety.SAFE_TO_RETRY,
                updatedAt = 42L
            )
        )
        assertEquals(
            LifecycleTransitionResult.AlreadyApplied,
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "different repeated error",
                RetrySafety.SAFE_TO_RETRY,
                updatedAt = 43L
            )
        )

        val retriedEvent = eventDao.getEventById(event.id)!!
        val abandonedOperation = operationRepository
            .getByOperationId(claim.operation.operationId)!!
        assertEquals("PENDING", retriedEvent.status)
        assertNull(retriedEvent.processingStartedAt)
        assertEquals(1, retriedEvent.retryCount)
        assertEquals("safe transient failure", retriedEvent.lastError)
        assertEquals(CopyOperationPhase.ABANDONED.name, abandonedOperation.phase)
        assertEquals("safe transient failure", abandonedOperation.lastError)
    }

    @Test
    fun blockingIsAtomicIdempotentAndExcludedFromPendingQueries() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 50L)
            as ClaimOperationResult.Claimed

        assertEquals(
            LifecycleTransitionResult.Applied,
            eventRepository.blockOperation(
                event.id,
                claim.operation.operationId,
                "source content changed",
                updatedAt = 51L
            )
        )
        assertEquals(
            LifecycleTransitionResult.AlreadyApplied,
            eventRepository.blockOperation(
                event.id,
                claim.operation.operationId,
                "later diagnostic",
                updatedAt = 52L
            )
        )

        val blockedEvent = eventDao.getEventById(event.id)!!
        val blockedOperation = operationRepository
            .getByOperationId(claim.operation.operationId)!!
        assertEquals("BLOCKED", blockedEvent.status)
        assertNull(blockedEvent.processingStartedAt)
        assertEquals("source content changed", blockedEvent.lastError)
        assertEquals(CopyOperationPhase.BLOCKED.name, blockedOperation.phase)
        assertEquals("source content changed", blockedOperation.lastError)
        assertFalse(eventDao.getPendingEvents().any { it.id == event.id })
    }

    @Test
    fun mismatchedEventAndOperationIdsConflictWithoutMutation() = runBlocking {
        val firstEvent = insertEvent()
        val secondEvent = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(
            firstEvent.id,
            preparedInput(),
            60L
        ) as ClaimOperationResult.Claimed

        assertEquals(
            LifecycleTransitionResult.Conflict("Operation belongs to another event"),
            eventRepository.completeOperation(secondEvent.id, claim.operation.operationId, 61L)
        )
        assertEquals(
            LifecycleTransitionResult.Conflict("Operation belongs to another event"),
            eventRepository.retryOperation(
                secondEvent.id,
                claim.operation.operationId,
                "wrong pair",
                RetrySafety.SAFE_TO_RETRY,
                62L
            )
        )
        assertEquals(
            LifecycleTransitionResult.Conflict("Operation belongs to another event"),
            eventRepository.blockOperation(secondEvent.id, claim.operation.operationId, "wrong pair", 63L)
        )
        assertEquals("PROCESSING", eventDao.getEventById(firstEvent.id)?.status)
        assertEquals("PENDING", eventDao.getEventById(secondEvent.id)?.status)
        assertEquals(CopyOperationPhase.PREPARED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun missingOperationReturnsTypedResult() = runBlocking {
        val event = insertEvent()
        assertEquals(
            LifecycleTransitionResult.OperationNotFound,
            eventRepository.completeOperation(event.id, UUID.randomUUID().toString(), 70L)
        )
    }

    @Test
    fun operationInsertFailureRollsBackEventClaim() = runBlocking {
        val event = insertEvent()
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_copy_operation_insert
            BEFORE INSERT ON media_copy_operations
            BEGIN
                SELECT RAISE(ABORT, 'injected operation insert failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 80L)
        }

        val unchangedEvent = eventDao.getEventById(event.id)!!
        assertEquals("PENDING", unchangedEvent.status)
        assertNull(unchangedEvent.processingStartedAt)
        assertTrue(operationRepository.getByEventId(event.id).isEmpty())
    }

    @Test
    fun completionRollsBackOperationWhenEventUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 90L)
            as ClaimOperationResult.Claimed
        markFinalVerified(claim.operation.operationId)
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_event_completion
            BEFORE UPDATE OF status ON media_events
            WHEN NEW.status = 'COMPLETED'
            BEGIN
                SELECT RAISE(ABORT, 'injected event completion failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.completeOperation(event.id, claim.operation.operationId, 91L)
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.FINAL_VERIFIED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun retryRollsBackOperationWhenEventUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 100L)
            as ClaimOperationResult.Claimed
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_event_retry
            BEFORE UPDATE OF status ON media_events
            WHEN NEW.status = 'PENDING'
            BEGIN
                SELECT RAISE(ABORT, 'injected event retry failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "safe failure",
                RetrySafety.SAFE_TO_RETRY,
                101L
            )
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.PREPARED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun retryRollsBackEventWhenOperationUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 105L)
            as ClaimOperationResult.Claimed
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_operation_retry
            BEFORE UPDATE OF phase ON media_copy_operations
            WHEN NEW.phase = 'ABANDONED'
            BEGIN
                SELECT RAISE(ABORT, 'injected operation retry failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.retryOperation(
                event.id,
                claim.operation.operationId,
                "safe failure",
                RetrySafety.SAFE_TO_RETRY,
                106L
            )
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.PREPARED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun blockingRollsBackOperationWhenEventUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 110L)
            as ClaimOperationResult.Claimed
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_event_block
            BEFORE UPDATE OF status ON media_events
            WHEN NEW.status = 'BLOCKED'
            BEGIN
                SELECT RAISE(ABORT, 'injected event block failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.blockOperation(
                event.id,
                claim.operation.operationId,
                "blocked failure",
                111L
            )
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.PREPARED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun blockingRollsBackEventWhenOperationUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 115L)
            as ClaimOperationResult.Claimed
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_operation_block
            BEFORE UPDATE OF phase ON media_copy_operations
            WHEN NEW.phase = 'BLOCKED'
            BEGIN
                SELECT RAISE(ABORT, 'injected operation block failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.blockOperation(
                event.id,
                claim.operation.operationId,
                "blocked failure",
                116L
            )
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.PREPARED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    @Test
    fun completionRollsBackEventWhenOperationUpdateFails() = runBlocking {
        val event = insertEvent()
        val claim = eventRepository.claimAndPrepareOperation(event.id, preparedInput(), 120L)
            as ClaimOperationResult.Claimed
        markFinalVerified(claim.operation.operationId)
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_operation_completion
            BEFORE UPDATE OF phase ON media_copy_operations
            WHEN NEW.phase = 'COMPLETED'
            BEGIN
                SELECT RAISE(ABORT, 'injected operation completion failure');
            END
            """
        )

        expectSqlFailure {
            eventRepository.completeOperation(event.id, claim.operation.operationId, 121L)
        }

        assertEquals("PROCESSING", eventDao.getEventById(event.id)?.status)
        assertEquals(CopyOperationPhase.FINAL_VERIFIED.name,
            operationRepository.getByOperationId(claim.operation.operationId)?.phase)
    }

    private suspend fun insertEvent(status: String = "PENDING", lastError: String? = null): MediaEventEntity {
        val event = MediaEventEntity(
            eventKey = UUID.randomUUID().toString(),
            sourceApp = "WHATSAPP",
            groupName = "Test chat",
            mediaType = "DOCUMENT",
            notificationText = "test notification",
            fileName = "test.pdf",
            timestamp = System.currentTimeMillis(),
            status = status,
            lastError = lastError
        )
        val id = eventDao.insertEvent(event)
        return eventDao.getEventById(id.toInt())!!
    }

    private fun preparedInput() = PreparedCopyOperationInput(
        sourceFileName = "test.pdf",
        sourceSha256 = "a".repeat(64),
        sourceSize = 123L,
        destinationFolderUri = "content://test/destination",
        temporaryRequestedName = "test__ms_test_a1.partial",
        finalName = "test__ms_test_a1.pdf"
    )

    private fun markFinalVerified(operationId: String) {
        database.openHelper.writableDatabase.execSQL(
            "UPDATE media_copy_operations SET phase = ? WHERE operationId = ?",
            arrayOf(CopyOperationPhase.FINAL_VERIFIED.name, operationId)
        )
    }

    private suspend fun expectSqlFailure(block: suspend () -> Unit) {
        var failed = false
        try {
            block()
        } catch (_: SQLiteException) {
            failed = true
        }
        assertTrue("Expected injected SQLite failure", failed)
    }
}
