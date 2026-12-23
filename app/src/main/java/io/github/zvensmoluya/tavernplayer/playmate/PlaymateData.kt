package io.github.zvensmoluya.tavernplayer.playmate

import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.conversation.ChatUiState
import io.github.zvensmoluya.tavernplayer.conversation.ConversationMessage
import io.github.zvensmoluya.tavernplayer.conversation.ConversationRuntimeState
import io.github.zvensmoluya.tavernplayer.conversation.Persona
import io.github.zvensmoluya.tavernplayer.conversation.PlaymateDefaults
import io.github.zvensmoluya.tavernplayer.storage.AtomicFileStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PlaymateSettings(
    val enabled: Boolean = false,
    val characterId: String? = null,
    val persona: Persona? = null,
    val connectionId: String? = null,
    val modelId: String? = null,
    val recent: Int? = null,
    val shareShortcut: String = "你看这个！",
    val adviceShortcut: String = "帮我想想怎么回",
    val whiteName: String = PlaymateDefaults.NAME,
    val whitePersona: String = PlaymateDefaults.persona,
    val chatInstructions: String = PlaymateDefaults.chatInstructions,
) {
    fun connection(chat: ChatUiState): StoredConnection? {
        if (connectionId == null) return chat.selectedConnection
        // A deleted selection must never silently send the story to a different service.
        val connection = chat.readyConnections.find { it.id == connectionId } ?: return null
        val model = modelId?.takeIf { it in connection.commonModels } ?: return null
        return connection.copy(selectedModel = model)
    }
}

internal data class PlaymateOption(val id: String, val name: String, val avatarPath: String? = null)
internal data class PlaymateEntry(val id: String, val title: String, val text: String)
internal data class PlaymateLine(val user: Boolean, val text: String)

internal data class PlaymateKey(val conversationId: String, val characterId: String?) {
    // Opaque key: never use paths supplied by an imported card.
    val id = UUID.nameUUIDFromBytes("playmate:$conversationId\u0000${characterId.orEmpty()}".toByteArray()).toString()
}

@Serializable
internal data class PlaymateRecord(
    val shared: Set<String> = emptySet(),
    val messages: List<ConversationMessage> = emptyList(),
    val runtime: ConversationRuntimeState = ConversationRuntimeState(),
    val position: ReadingPosition? = null,
)

internal class PlaymateStore(filesDir: File) {
    private val root = File(filesDir, "tavern/playmates")
    private val preferences = File(root, "settings.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun settings(): PlaymateSettings = withContext(Dispatchers.IO) {
        if (preferences.exists()) json.decodeFromString<PlaymateSettings>(preferences.readText()) else PlaymateSettings()
    }

    suspend fun save(value: PlaymateSettings) = withContext(Dispatchers.IO) {
        AtomicFileStore.writeUtf8(preferences, json.encodeToString(value))
    }

    suspend fun read(key: PlaymateKey): PlaymateRecord = withContext(Dispatchers.IO) {
        val file = File(root, "${key.id}.json")
        if (file.exists()) json.decodeFromString<PlaymateRecord>(file.readText()) else PlaymateRecord()
    }

    suspend fun save(key: PlaymateKey, record: PlaymateRecord) = withContext(Dispatchers.IO) {
        AtomicFileStore.writeUtf8(File(root, "${key.id}.json"), json.encodeToString(record))
    }
}
