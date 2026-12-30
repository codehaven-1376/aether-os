package com.aetheros.app.chat

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val tsMs: Long,
)

data class Chat(
    val id: String,
    val title: String,
    val createdMs: Long,
    val messages: List<ChatMessage>,
)

/**
 * On-device chat persistence: one JSON file in filesDir. Chats survive
 * restart; titles come from the first user message. API keys never reach
 * this store — the router redacts them before a message is saved.
 */
class ChatStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "chats.json")
    private val lock = Any()

    fun loadChats(): List<Chat> = synchronized(lock) {
        if (!file.isFile) return emptyList()
        try {
            val array = JSONArray(file.readText())
            (0 until array.length()).map { index ->
                val obj = array.getJSONObject(index)
                val messagesJson = obj.optJSONArray("messages") ?: JSONArray()
                Chat(
                    id = obj.getString("id"),
                    title = obj.optString("title", "Chat"),
                    createdMs = obj.optLong("createdMs", 0L),
                    messages = (0 until messagesJson.length()).map { m ->
                        val msg = messagesJson.getJSONObject(m)
                        ChatMessage(
                            fromUser = msg.optBoolean("fromUser", true),
                            text = msg.optString("text", ""),
                            tsMs = msg.optLong("tsMs", 0L),
                        )
                    },
                )
            }.sortedByDescending { it.messages.lastOrNull()?.tsMs ?: it.createdMs }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun createChat(): Chat = synchronized(lock) {
        val now = System.currentTimeMillis()
        val chat = Chat(
            id = "chat-$now",
            title = "Nayi chat",
            createdMs = now,
            messages = emptyList(),
        )
        saveLocked(loadChatsLocked() + chat)
        chat
    }

    fun appendMessage(chatId: String, message: ChatMessage): Chat? = synchronized(lock) {
        val chats = loadChatsLocked()
        val target = chats.firstOrNull { it.id == chatId } ?: return null
        val title = if (target.messages.none { it.fromUser } && message.fromUser) {
            message.text.trim().take(TITLE_MAX_CHARS).ifBlank { target.title }
        } else {
            target.title
        }
        val updated = target.copy(title = title, messages = target.messages + message)
        saveLocked(chats.map { if (it.id == chatId) updated else it })
        updated
    }

    fun deleteChat(chatId: String) = synchronized(lock) {
        saveLocked(loadChatsLocked().filterNot { it.id == chatId })
    }

    private fun loadChatsLocked(): List<Chat> {
        // loadChats() re-enters the same monitor; synchronized is reentrant.
        return loadChats()
    }

    private fun saveLocked(chats: List<Chat>) {
        val array = JSONArray()
        chats.forEach { chat ->
            val messages = JSONArray()
            chat.messages.forEach { message ->
                messages.put(
                    JSONObject()
                        .put("fromUser", message.fromUser)
                        .put("text", message.text)
                        .put("tsMs", message.tsMs),
                )
            }
            array.put(
                JSONObject()
                    .put("id", chat.id)
                    .put("title", chat.title)
                    .put("createdMs", chat.createdMs)
                    .put("messages", messages),
            )
        }
        try {
            file.writeText(array.toString())
        } catch (e: Exception) {
            // A failed save must not crash the chat; next save retries.
        }
    }

    private companion object {
        const val TITLE_MAX_CHARS = 40
    }
}
