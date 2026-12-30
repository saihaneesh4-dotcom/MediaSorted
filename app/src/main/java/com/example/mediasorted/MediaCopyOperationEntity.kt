package com.example.mediasorted

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "media_copy_operations",
    foreignKeys = [
        ForeignKey(
            entity = MediaEventEntity::class,
            parentColumns = ["id"],
            childColumns = ["eventId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["eventId", "attemptNo"], unique = true),
        Index(value = ["eventId"])
    ]
)
data class MediaCopyOperationEntity(
    @PrimaryKey
    val operationId: String,

    val eventId: Int,

    val attemptNo: Int,

    val phase: String,

    val sourceFileName: String,

    val sourceSha256: String,

    val sourceSize: Long,

    val destinationFolderUri: String,

    val temporaryRequestedName: String,

    val temporaryActualName: String? = null,

    val temporaryUri: String? = null,

    val finalName: String,

    val finalUri: String? = null,

    val createdAt: Long,

    val updatedAt: Long,

    val lastError: String? = null
)
