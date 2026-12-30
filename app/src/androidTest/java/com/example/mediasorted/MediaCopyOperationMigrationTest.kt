package com.example.mediasorted

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaCopyOperationMigrationTest {

    @Test
    fun migrationPreservesEventsAndCreatesCopyOperationSchema() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "media-copy-migration-${System.nanoTime()}.db"
        context.deleteDatabase(databaseName)

        val legacyDatabase = Version4Database(context, databaseName)
        legacyDatabase.writableDatabase.close()
        legacyDatabase.close()

        val database = Room.databaseBuilder(
            context,
            MediaDatabase::class.java,
            databaseName
        )
            .addMigrations(MediaDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()

        try {
            val firstEvent = database.mediaEventDao().getEventById(17)
            val secondEvent = database.mediaEventDao().getEventById(18)

            assertEquals(2, sqlCount(database.openHelper.writableDatabase, "media_events"))
            assertNotNull(firstEvent)
            assertNotNull(secondEvent)
            assertEquals("legacy-event-17", firstEvent?.eventKey)
            assertEquals("WHATSAPP", firstEvent?.sourceApp)
            assertEquals("Legacy group", firstEvent?.groupName)
            assertEquals("DOCUMENT", firstEvent?.mediaType)
            assertEquals("legacy notification", firstEvent?.notificationText)
            assertEquals("legacy-chat-17", firstEvent?.chatId)
            assertEquals("legacy.pdf", firstEvent?.fileName)
            assertEquals(17_000L, firstEvent?.timestamp)
            assertEquals("PROCESSING", firstEvent?.status)
            assertEquals(3, firstEvent?.retryCount)
            assertEquals("previous failure", firstEvent?.lastError)
            assertNull(firstEvent?.processingStartedAt)
            assertEquals("legacy-event-18", secondEvent?.eventKey)
            assertEquals("COMPLETED", secondEvent?.status)
            assertNull(secondEvent?.processingStartedAt)

            val sqlDb = database.openHelper.writableDatabase
            sqlDb.query("PRAGMA foreign_key_list('media_copy_operations')").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("media_events", cursor.getString(cursor.getColumnIndexOrThrow("table")))
                assertEquals("eventId", cursor.getString(cursor.getColumnIndexOrThrow("from")))
                assertEquals("id", cursor.getString(cursor.getColumnIndexOrThrow("to")))
                assertEquals("CASCADE", cursor.getString(cursor.getColumnIndexOrThrow("on_delete")))
            }

            val indices = mutableMapOf<String, Boolean>()
            sqlDb.query("PRAGMA index_list('media_copy_operations')").use { cursor ->
                while (cursor.moveToNext()) {
                    indices[cursor.getString(cursor.getColumnIndexOrThrow("name"))] =
                        cursor.getInt(cursor.getColumnIndexOrThrow("unique")) == 1
                }
            }
            assertEquals(
                true,
                indices["index_media_copy_operations_eventId_attemptNo"]
            )
            assertEquals(false, indices["index_media_copy_operations_eventId"])
            assertEquals(
                listOf("eventId", "attemptNo"),
                indexColumns(sqlDb, "index_media_copy_operations_eventId_attemptNo")
            )
            assertEquals(
                listOf("eventId"),
                indexColumns(sqlDb, "index_media_copy_operations_eventId")
            )

            val operation = MediaCopyOperationEntity(
                operationId = "operation-token-17-1",
                eventId = 17,
                attemptNo = 1,
                phase = "PREPARED",
                sourceFileName = "legacy.pdf",
                sourceSha256 = "abc123",
                sourceSize = 123L,
                destinationFolderUri = "content://destination/group",
                temporaryRequestedName = "legacy_ms_17_a1.partial",
                finalName = "legacy__ms_17_a1.pdf",
                createdAt = 1_000L,
                updatedAt = 1_000L
            )
            val operationDao = database.mediaCopyOperationDao()
            insertOperationFixture(sqlDb, operation)
            assertEquals(listOf(operation), operationDao.getByEventId(17))

            var uniqueConstraintThrown = false
            try {
                insertOperationFixture(
                    sqlDb,
                    operation.copy(operationId = "another-token")
                )
            } catch (_: SQLiteConstraintException) {
                uniqueConstraintThrown = true
            }
            assertTrue("(eventId, attemptNo) must be unique", uniqueConstraintThrown)

            database.mediaEventDao().deleteEvent(firstEvent!!)
            assertNull(operationDao.getByOperationId(operation.operationId))
            assertTrue(operationDao.getByEventId(17).isEmpty())
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun indexColumns(
        database: androidx.sqlite.db.SupportSQLiteDatabase,
        indexName: String
    ): List<String> {
        return database.query("PRAGMA index_info('$indexName')").use { cursor ->
            val columns = mutableListOf<String>()
            while (cursor.moveToNext()) {
                columns += cursor.getString(cursor.getColumnIndexOrThrow("name"))
            }
            columns
        }
    }

    private fun sqlCount(
        database: androidx.sqlite.db.SupportSQLiteDatabase,
        tableName: String
    ): Int {
        return database.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }
    }

    private fun insertOperationFixture(
        database: androidx.sqlite.db.SupportSQLiteDatabase,
        operation: MediaCopyOperationEntity
    ) {
        database.execSQL(
            """
            INSERT INTO media_copy_operations (
                operationId, eventId, attemptNo, phase, sourceFileName, sourceSha256,
                sourceSize, destinationFolderUri, temporaryRequestedName, finalName,
                createdAt, updatedAt
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            arrayOf<Any?>(
                operation.operationId,
                operation.eventId,
                operation.attemptNo,
                operation.phase,
                operation.sourceFileName,
                operation.sourceSha256,
                operation.sourceSize,
                operation.destinationFolderUri,
                operation.temporaryRequestedName,
                operation.finalName,
                operation.createdAt,
                operation.updatedAt
            )
        )
    }

    private class Version4Database(
        context: Context,
        name: String
    ) : SQLiteOpenHelper(context, name, null, 4) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE media_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    eventKey TEXT NOT NULL,
                    sourceApp TEXT NOT NULL,
                    groupName TEXT NOT NULL,
                    mediaType TEXT NOT NULL,
                    notificationText TEXT NOT NULL,
                    chatId TEXT,
                    fileName TEXT,
                    timestamp INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    retryCount INTEGER NOT NULL,
                    lastError TEXT
                )
                """
            )
            db.execSQL(
                "CREATE UNIQUE INDEX index_media_events_eventKey ON media_events(eventKey)"
            )
            db.execSQL(
                """
                CREATE TABLE chats (
                    chatId TEXT NOT NULL,
                    displayName TEXT NOT NULL,
                    previousDisplayName TEXT,
                    updatedAt INTEGER NOT NULL,
                    PRIMARY KEY(chatId)
                )
                """
            )

            db.insertOrThrow(
                "media_events",
                null,
                eventValues(
                    17,
                    "legacy-event-17",
                    "PROCESSING",
                    "Legacy group",
                    "legacy.pdf",
                    3,
                    "legacy-chat-17",
                    "previous failure"
                )
            )
            db.insertOrThrow(
                "media_events",
                null,
                eventValues(
                    18,
                    "legacy-event-18",
                    "COMPLETED",
                    "Another group",
                    "done.pdf",
                    1
                )
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("Unexpected legacy database upgrade: $oldVersion -> $newVersion")
        }

        private fun eventValues(
            id: Int,
            eventKey: String,
            status: String,
            groupName: String,
            fileName: String,
            retryCount: Int,
            chatId: String? = null,
            lastError: String? = null
        ) = ContentValues().apply {
            put("id", id)
            put("eventKey", eventKey)
            put("sourceApp", "WHATSAPP")
            put("groupName", groupName)
            put("mediaType", "DOCUMENT")
            put("notificationText", "legacy notification")
            if (chatId == null) putNull("chatId") else put("chatId", chatId)
            put("fileName", fileName)
            put("timestamp", id.toLong() * 1_000L)
            put("status", status)
            put("retryCount", retryCount)
            if (lastError == null) putNull("lastError") else put("lastError", lastError)
        }
    }
}
