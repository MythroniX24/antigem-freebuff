package ai.antigem.data.agent.freebuff

import android.content.Context
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The Freebuff chats as AntiGem's own history (the sidebar, reopening a chat,
 * deleting it). The Freebuff runtime keeps the model-facing run state; this file
 * keeps what the user sees, so a chat reads the same after the app restarts.
 */
@Serializable
private data class FreebuffChat(
    val conversation: Conversation,
    val messages: List<ChatMessage>
)

@Serializable
private data class FreebuffChats(val chats: List<FreebuffChat> = emptyList())

class FreebuffChatStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "freebuff_chats.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private var loaded: FreebuffChats? = null

    private fun load(): FreebuffChats {
        loaded?.let { return it }
        val parsed = runCatching {
            if (file.exists()) json.decodeFromString(FreebuffChats.serializer(), file.readText()) else FreebuffChats()
        }.getOrElse { FreebuffChats() }
        loaded = parsed
        return parsed
    }

    fun conversations(): List<Conversation> =
        load().chats.map { it.conversation }.sortedByDescending { it.updatedAt }

    fun messages(conversationId: String): List<ChatMessage> =
        load().chats.firstOrNull { it.conversation.id == conversationId }?.messages ?: emptyList()

    fun save(conversation: Conversation, messages: List<ChatMessage>) {
        val current = load()
        val others = current.chats.filterNot { it.conversation.id == conversation.id }
        val next = FreebuffChats(others + FreebuffChat(conversation, messages.takeLast(MAX_MESSAGES)))
        loaded = next
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(FreebuffChats.serializer(), next))
            tmp.renameTo(file)
        }
    }

    fun delete(conversationId: String) {
        val next = FreebuffChats(load().chats.filterNot { it.conversation.id == conversationId })
        loaded = next
        runCatching { file.writeText(json.encodeToString(FreebuffChats.serializer(), next)) }
    }

    private companion object {
        /** A very long chat is still readable from its recent turns only. */
        const val MAX_MESSAGES = 400
    }
}
