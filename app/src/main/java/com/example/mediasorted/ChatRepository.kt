package com.example.mediasorted

data class ChatUpdateResult(
    val chat: ChatEntity,
    val isNewChat: Boolean,
    val nameChanged: Boolean,
    val previousName: String? = null
)

class ChatRepository(
    private val chatDao: ChatDao
) {

    suspend fun registerOrUpdateChat(
        chatId: String,
        displayName: String
    ): ChatUpdateResult = chatDao.registerOrUpdateChat(chatId, displayName)
}
