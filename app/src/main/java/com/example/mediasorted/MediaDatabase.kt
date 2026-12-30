package com.example.mediasorted

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MediaEventEntity::class,
        ChatEntity::class,
        MediaCopyOperationEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class MediaDatabase : RoomDatabase() {

    abstract fun mediaEventDao(): MediaEventDao

    abstract fun chatDao(): ChatDao

    abstract fun mediaCopyOperationDao(): MediaCopyOperationDao

    companion object {

        @Volatile
        private var INSTANCE: MediaDatabase? = null

        // Migration from database version 1 to version 2
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {

                // Add the new eventKey column
                db.execSQL(
                    """
                    ALTER TABLE media_events
                    ADD COLUMN eventKey TEXT NOT NULL DEFAULT ''
                    """
                )

                // Give every existing record a unique legacy key
                db.execSQL(
                    """
                    UPDATE media_events
                    SET eventKey = 'LEGACY_' || id
                    WHERE eventKey = ''
                    """
                )

                // Create the unique index
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX index_media_events_eventKey
                    ON media_events(eventKey)
                    """
                )
            }
        }

        // Migration from database version 2 to version 3
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {

                // Create the chats table
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS chats (
                        chatId TEXT NOT NULL,
                        displayName TEXT NOT NULL,
                        previousDisplayName TEXT,
                        updatedAt INTEGER NOT NULL,
                        PRIMARY KEY(chatId)
                    )
                    """
                )
            }
        }

        // Migration from database version 3 to version 4
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE media_events ADD COLUMN chatId TEXT"
                )
            }
        }

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE media_events ADD COLUMN processingStartedAt INTEGER"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS media_copy_operations (
                        operationId TEXT NOT NULL,
                        eventId INTEGER NOT NULL,
                        attemptNo INTEGER NOT NULL,
                        phase TEXT NOT NULL,
                        sourceFileName TEXT NOT NULL,
                        sourceSha256 TEXT NOT NULL,
                        sourceSize INTEGER NOT NULL,
                        destinationFolderUri TEXT NOT NULL,
                        temporaryRequestedName TEXT NOT NULL,
                        temporaryActualName TEXT,
                        temporaryUri TEXT,
                        finalName TEXT NOT NULL,
                        finalUri TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL,
                        lastError TEXT,
                        PRIMARY KEY(operationId),
                        FOREIGN KEY(eventId) REFERENCES media_events(id)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX index_media_copy_operations_eventId_attemptNo
                    ON media_copy_operations(eventId, attemptNo)
                    """
                )
                db.execSQL(
                    """
                    CREATE INDEX index_media_copy_operations_eventId
                    ON media_copy_operations(eventId)
                    """
                )
            }
        }

        fun getDatabase(context: Context): MediaDatabase {

            return INSTANCE ?: synchronized(this) {

                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MediaDatabase::class.java,
                    "mediasorted_database"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5
                    )
                    .build()

                INSTANCE = instance

                instance
            }
        }
    }
}
