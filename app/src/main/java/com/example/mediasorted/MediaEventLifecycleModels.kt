package com.example.mediasorted

import java.util.UUID

/** Persisted operation phases. The first six phases are nonterminal. */
enum class CopyOperationPhase(val isTerminal: Boolean) {
    PREPARED(false),
    TEMP_CREATED(false),
    WRITING(false),
    TEMP_VERIFIED(false),
    PROMOTING(false),
    FINAL_VERIFIED(false),
    COMPLETED(true),
    ABANDONED(true),
    BLOCKED(true)
}

/** Complete metadata required to create a PREPARED copy operation without placeholder values. */
data class PreparedCopyOperationInput(
    val sourceFileName: String,
    val sourceSha256: String,
    val sourceSize: Long,
    val destinationFolderUri: String,
    val temporaryRequestedName: String,
    val finalName: String
) {
    init {
        require(sourceFileName.isNotBlank()) { "Source filename must not be blank" }
        require(sourceSha256.matches(Regex("[0-9a-fA-F]{64}"))) {
            "Source SHA-256 must contain 64 hexadecimal characters"
        }
        require(sourceSize > 0L) { "Source size must be positive" }
        require(destinationFolderUri.isNotBlank()) { "Destination folder URI must not be blank" }
        require(temporaryRequestedName.isNotBlank()) { "Temporary filename must not be blank" }
        require(finalName.isNotBlank()) { "Final filename must not be blank" }
    }
}

sealed interface ClaimOperationResult {
    data class Claimed(val operation: MediaCopyOperationEntity) : ClaimOperationResult
    data object EventNotFound : ClaimOperationResult
    data class EventNotPending(val currentStatus: String) : ClaimOperationResult
    data class ActiveOperationExists(val operation: MediaCopyOperationEntity) : ClaimOperationResult
}

enum class RetrySafety {
    SAFE_TO_RETRY,
    UNSAFE_TO_RETRY
}

sealed interface LifecycleTransitionResult {
    data object Applied : LifecycleTransitionResult
    data object AlreadyApplied : LifecycleTransitionResult
    data object EventNotFound : LifecycleTransitionResult
    data object OperationNotFound : LifecycleTransitionResult
    data class Conflict(val reason: String) : LifecycleTransitionResult
    data object RetryNotSafe : LifecycleTransitionResult
}

internal fun newCopyOperationId(): String = UUID.randomUUID().toString()
