package com.example.mediasorted

import android.content.Context
import android.os.Environment
import android.os.FileObserver
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

class WhatsAppDocumentObserver(
    private val context: Context,
    private val eventRepository: EventRepository,
    private val observerScope: CoroutineScope
) : FileObserver(
    File(
        Environment.getExternalStorageDirectory(),
        "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"
    ).absolutePath,
    CLOSE_WRITE or CLOSE_NOWRITE
) {

    private enum class ReconciliationOutcome {
        PROCESSED_SUCCESSFULLY,
        NOT_PROCESSED
    }

    companion object {
        private const val TAG = "HANEESH_TEST"
        private const val FILE_STABILITY_DELAY_MS = 500L
        private const val RECONCILIATION_TIMEOUT_MS = 10_000L
        private const val RECONCILIATION_INTERVAL_MS = 500L
        private const val STARTUP_THROTTLE_MS = 100L
        private const val MAX_RECONCILIATION_PASSES = 2
        private const val MAX_QUEUED_RECHECKS = 2
    }

    private val documentsDirectory = File(
        Environment.getExternalStorageDirectory(),
        "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"
    )

    // Prevent simultaneous processing and coalesce duplicate triggers per filename.
    private val processingPaths = mutableSetOf<String>()
    private val rerunPaths = mutableSetOf<String>()
    private val processingLock = Any()

    init {
        Log.e(TAG, "DOCUMENT OBSERVER CREATED")
    }

    override fun onEvent(event: Int, path: String?) {

        if (path == null) return

        val isCloseWrite = event and CLOSE_WRITE != 0
        val isCloseNoWrite = event and CLOSE_NOWRITE != 0

        if (!isCloseWrite && !isCloseNoWrite) return

        Log.e(TAG, "DOCUMENT CLOSE EVENT -> $path")
        requestReconciliation(path, waitForEvent = true)
    }

    /** Request reconciliation after an event insert or another file-system trigger. */
    fun requestReconciliation(
        fileName: String,
        waitForEvent: Boolean = false,
        waitForSourceFile: Boolean = false
    ) {
        if (fileName.isBlank()) {
            Log.e(TAG, "REJECTED INVALID SOURCE FILENAME -> $fileName")
            return
        }

        observerScope.launch {
            reconcileFile(fileName, waitForEvent, waitForSourceFile)
        }
    }

    /** Reconcile persisted pending document events with files present after service startup. */
    fun reconcilePendingFilesOnStartup() {
        observerScope.launch {
            try {
                val pendingEvents = eventRepository.getPendingDocumentEvents()
                val fileNames = pendingEvents
                    .mapNotNull { it.fileName?.takeIf(String::isNotBlank) }
                    .distinct()

                for (fileName in fileNames) {
                    reconcileFile(fileName, waitForEvent = false, waitForSourceFile = false)
                    delay(STARTUP_THROTTLE_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "STARTUP DOCUMENT RECONCILIATION FAILED", e)
            }
        }
    }

    private suspend fun reconcileFile(
        fileName: String,
        waitForEvent: Boolean,
        waitForSourceFile: Boolean
    ) {
        val sourceFile = validatedSourceFile(fileName) ?: return

        if (!reservePath(fileName)) {
            Log.d(TAG, "RECONCILIATION ALREADY RUNNING; QUEUED AGAIN -> $fileName")
            return
        }

        reconcileReservedFile(fileName, sourceFile, waitForEvent, waitForSourceFile)
    }

    private fun validatedSourceFile(fileName: String): File? {
        if (fileName.isBlank() || fileName == "." || fileName == ".." ||
            fileName.contains('/') || fileName.contains('\\')
        ) {
            Log.e(TAG, "REJECTED INVALID SOURCE FILENAME -> $fileName")
            return null
        }

        return try {
            val canonicalDirectory = documentsDirectory.canonicalFile
            val canonicalSourceFile = File(documentsDirectory, fileName).canonicalFile
            if (canonicalSourceFile.parentFile != canonicalDirectory) {
                Log.e(TAG, "REJECTED SOURCE PATH OUTSIDE WHATSAPP DOCUMENTS -> $fileName")
                null
            } else {
                canonicalSourceFile
            }
        } catch (e: Exception) {
            Log.e(TAG, "REJECTED UNRESOLVABLE SOURCE FILENAME -> $fileName", e)
            null
        }
    }

    private fun reservePath(fileName: String): Boolean = synchronized(processingLock) {
        if (processingPaths.add(fileName)) {
            true
        } else {
            rerunPaths.add(fileName)
            false
        }
    }

    private suspend fun reconcileReservedFile(
        fileName: String,
        sourceFile: File,
        waitForEvent: Boolean,
        waitForSourceFile: Boolean
    ) {
        var ownsPath = true
        try {
            var runCount = 0
            while (true) {
                runCount++
                val outcome = reconcileFileOnce(
                    fileName,
                    sourceFile,
                    waitForEvent = waitForEvent || runCount > 1,
                    waitForSourceFile = waitForSourceFile || runCount > 1
                )

                val runAgain = if (outcome == ReconciliationOutcome.PROCESSED_SUCCESSFULLY) {
                    // A queued trigger may be a duplicate close event for the event just
                    // completed. Recheck Room before deciding whether another pass is useful.
                    var shouldRunAgain = false
                    var shouldHandOff = false
                    var queuedRechecks = 0
                    while (true) {
                        val hasPendingEvent = eventRepository
                            .getPendingDocumentEventsByFileName(fileName)
                            .isNotEmpty()

                        val decision = synchronized(processingLock) {
                            when {
                                hasPendingEvent && runCount < MAX_RECONCILIATION_PASSES -> {
                                    rerunPaths.remove(fileName)
                                    1 // A real pending event needs the bounded follow-up pass.
                                }
                                hasPendingEvent -> {
                                    rerunPaths.remove(fileName)
                                    processingPaths.remove(fileName)
                                    ownsPath = false
                                    3 // Hand off pending work after releasing this reservation.
                                }
                                rerunPaths.contains(fileName) &&
                                    queuedRechecks < MAX_QUEUED_RECHECKS -> {
                                    rerunPaths.remove(fileName)
                                    2 // Recheck a trigger that raced the query.
                                }
                                rerunPaths.contains(fileName) -> {
                                    rerunPaths.remove(fileName)
                                    processingPaths.remove(fileName)
                                    ownsPath = false
                                    3 // Transfer repeated racing triggers to a delayed invocation.
                                }
                                else -> {
                                    processingPaths.remove(fileName)
                                    ownsPath = false
                                    0 // No pending event or queued request remains.
                                }
                            }
                        }

                        when (decision) {
                            1 -> {
                                shouldRunAgain = true
                                break
                            }
                            2 -> {
                                queuedRechecks++
                                continue
                            }
                            3 -> {
                                shouldHandOff = true
                                break
                            }
                            else -> break
                        }
                    }
                    if (shouldHandOff) {
                        scheduleDeferredReconciliation(
                            fileName,
                            waitForEvent,
                            waitForSourceFile
                        )
                    }
                    shouldRunAgain
                } else {
                    val decision = synchronized(processingLock) {
                        when {
                            rerunPaths.contains(fileName) &&
                                runCount < MAX_RECONCILIATION_PASSES -> {
                                rerunPaths.remove(fileName)
                                1 // Run the existing bounded follow-up pass.
                            }
                            rerunPaths.remove(fileName) -> {
                                processingPaths.remove(fileName)
                                ownsPath = false
                                2 // Hand off the queued request after releasing the reservation.
                            }
                            else -> {
                                processingPaths.remove(fileName)
                                ownsPath = false
                                0 // No queued request remains.
                            }
                        }
                    }
                    if (decision == 2) {
                        scheduleDeferredReconciliation(
                            fileName,
                            waitForEvent,
                            waitForSourceFile
                        )
                    }
                    decision == 1
                }
                if (!runAgain) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "DOCUMENT RECONCILIATION FAILED -> $fileName", e)
        } finally {
            if (ownsPath) {
                synchronized(processingLock) {
                    processingPaths.remove(fileName)
                    rerunPaths.remove(fileName)
                }
            }
        }
    }

    private fun scheduleDeferredReconciliation(
        fileName: String,
        waitForEvent: Boolean,
        waitForSourceFile: Boolean
    ) {
        if (!observerScope.isActive) return

        observerScope.launch {
            delay(RECONCILIATION_INTERVAL_MS)
            reconcileFile(fileName, waitForEvent, waitForSourceFile)
        }
    }

    private suspend fun reconcileFileOnce(
        fileName: String,
        sourceFile: File,
        waitForEvent: Boolean,
        waitForSourceFile: Boolean
    ): ReconciliationOutcome {
        val deadline = SystemClock.elapsedRealtime() + RECONCILIATION_TIMEOUT_MS
        var previousNonZeroSize: Long? = null
        while (true) {
            val fileExists = sourceFile.exists() && sourceFile.isFile
            if (!fileExists && !waitForSourceFile) {
                Log.d(TAG, "SOURCE FILE NOT AVAILABLE -> $fileName")
                return ReconciliationOutcome.NOT_PROCESSED
            }

            val fileSize = if (fileExists) sourceFile.length() else 0L
            val fileIsStable = fileSize > 0L && previousNonZeroSize == fileSize
            previousNonZeroSize = fileSize.takeIf { it > 0L }

            val matchingEvents = eventRepository
                .getPendingDocumentEventsByFileName(fileName)

            when (matchingEvents.size) {
                0 -> {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    val shouldWaitForEvent = waitForEvent
                    val shouldWaitForFile = !fileExists && waitForSourceFile
                    val shouldWaitForStability = fileExists && !fileIsStable
                    if (remaining <= 0L ||
                        !(shouldWaitForEvent || shouldWaitForFile || shouldWaitForStability)
                    ) {
                        if (remaining <= 0L) {
                            Log.e(TAG, "RECONCILIATION TIMED OUT -> $fileName")
                        } else {
                            Log.e(TAG, "NO PENDING ROOM MATCH -> $fileName")
                        }
                        return ReconciliationOutcome.NOT_PROCESSED
                    }
                    delay(minOf(RECONCILIATION_INTERVAL_MS, remaining))
                }
                1 -> {
                    when {
                        fileIsStable -> {
                            Log.e(TAG, "FILE READY -> $fileName SIZE=$fileSize")
                            return if (processPendingEvent(matchingEvents.single())) {
                                ReconciliationOutcome.PROCESSED_SUCCESSFULLY
                            } else {
                                ReconciliationOutcome.NOT_PROCESSED
                            }
                        }
                        !fileExists && !waitForSourceFile -> {
                            Log.d(TAG, "SOURCE FILE NOT AVAILABLE -> $fileName")
                            return ReconciliationOutcome.NOT_PROCESSED
                        }
                    }

                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        Log.e(TAG, "FILE DID NOT BECOME AVAILABLE AND STABLE -> $fileName")
                        return ReconciliationOutcome.NOT_PROCESSED
                    }
                    delay(minOf(FILE_STABILITY_DELAY_MS, remaining))
                }
                else -> {
                    Log.e(
                        TAG,
                        "AMBIGUOUS MATCH -> ${matchingEvents.size} EVENTS FOR $fileName"
                    )
                    return ReconciliationOutcome.NOT_PROCESSED
                }
            }
        }
    }

    private suspend fun processPendingEvent(matchedEvent: MediaEventEntity): Boolean {
        Log.e(TAG, "MATCH FOUND -> EVENT ${matchedEvent.id}")
        Log.e(TAG, "GROUP -> ${matchedEvent.groupName}")
        Log.e(TAG, "FILENAME -> ${matchedEvent.fileName}")

        // Keep the claim and its terminal status transition together across service shutdown.
        return withContext(NonCancellable) {
            try {
                // The conditional SQL update remains the final guard against duplicate claims.
                val claimed = eventRepository.claimEvent(matchedEvent.id)
                if (claimed != 1) {
                    Log.e(TAG, "EVENT ALREADY CLAIMED OR PROCESSED -> ${matchedEvent.id}")
                    return@withContext false
                }

                val success = MediaProcessor.processEvent(matchedEvent, context)
                if (success) {
                    val completed = eventRepository.completeEvent(matchedEvent.id)
                    if (completed == 1) {
                        Log.e(TAG, "EVENT COMPLETED SUCCESSFULLY -> ${matchedEvent.id}")
                        true
                    } else {
                        Log.e(TAG, "COPY SUCCEEDED BUT STATUS UPDATE FAILED -> ${matchedEvent.id}")
                        false
                    }
                } else {
                    val reset = eventRepository.failEvent(
                        matchedEvent.id,
                        "MediaProcessor failed to copy document"
                    )
                    Log.e(TAG, "EVENT RETURNED TO PENDING -> ${matchedEvent.id}; UPDATED=$reset")
                    false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Copy outcome may be unknown; keep PROCESSING rather than risk a duplicate copy.
                Log.e(TAG, "CLAIMED EVENT OUTCOME UNKNOWN -> ${matchedEvent.id}", e)
                false
            }
        }
    }
}
