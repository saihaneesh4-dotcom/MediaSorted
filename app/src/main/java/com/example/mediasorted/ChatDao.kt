package com.example.mediasorted

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class ChatDao {

    // Insert a chat only if it doesn't already exist.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertChat(chat: ChatEntity): Long

    // Retrieve a chat using its WhatsApp shortcut ID.
    @Query("SELECT * FROM chats WHERE chatId = :chatId LIMIT 1")
    abstract suspend fun getChatById(chatId: String): ChatEntity?

    // Update the display name while preserving the previous name.
    @Query("""
        UPDATE chats
        SET displayName = :newName,
            previousDisplayName = :oldName,
            updatedAt = :updatedAt
        WHERE chatId = :chatId
    """)
    abstract suspend fun updateChatName(
        chatId: String,
        oldName: String,
        newName: String,
        updatedAt: Long
    ): Int

    // Retrieve all registered chats.
    @Query("SELECT * FROM chats ORDER BY displayName COLLATE NOCASE ASC")
    abstract suspend fun getAllChats(): List<ChatEntity>

    /** Atomically inserts or updates the chat and returns the persisted row. */
    @Transaction
    open suspend fun registerOrUpdateChat(
        chatId: String,
        displayName: String
    ): ChatUpdateResult {
        val normalizedName = displayName.trim()
        require(chatId.isNotBlank()) { "chatId must not be blank" }

        val existingChat = getChatById(chatId)
        if (existingChat == null) {
            val insertedId = insertChat(
                ChatEntity(chatId = chatId, displayName = normalizedName)
            )
            val savedChat = getChatById(chatId)
                ?: throw IllegalStateException("Failed to save chat")

            return ChatUpdateResult(
                chat = savedChat,
                isNewChat = insertedId != -1L,
                nameChanged = false
            )
        }

        // Blank notification titles must not erase a known display name.
        if (normalizedName.isNotEmpty() && existingChat.displayName != normalizedName) {
            updateChatName(
                chatId = chatId,
                oldName = existingChat.displayName,
                newName = normalizedName,
                updatedAt = System.currentTimeMillis()
            )
            val updatedChat = getChatById(chatId)
                ?: throw IllegalStateException("Failed to update chat")
            return ChatUpdateResult(
                chat = updatedChat,
                isNewChat = false,
                nameChanged = updatedChat.displayName != existingChat.displayName,
                previousName = if (updatedChat.displayName != existingChat.displayName) {
                    existingChat.displayName
                } else null
            )
        }

        return ChatUpdateResult(
            chat = existingChat,
            isNewChat = false,
            nameChanged = false
        )
    }
}
