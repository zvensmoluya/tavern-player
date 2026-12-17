package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.*

/** Plain text only. Never expose provider signatures or import host metadata from a script. */
object SPresetMessages {
    fun encode(messages: List<PreparedMessage>): JsonArray = JsonArray(messages.map { message ->
        buildJsonObject {
            put("role", message.role.name.lowercase())
            put("content", message.content)
            message.authorName?.let { put("name", it) }
        }
    })

    fun decode(value: JsonElement, originals: List<PreparedMessage>, stage: String): List<PreparedMessage> {
        require(value is JsonArray && value.size in 1..4096)
        val wire = encode(originals)
        if (value == wire) return originals

        // Restore unchanged rows, including duplicate texts, with their original source offsets.
        val indexes = mutableMapOf<JsonElement, ArrayDeque<Int>>()
        wire.forEachIndexed { index, row -> indexes.getOrPut(row) { ArrayDeque() }.addLast(index) }
        val preserved = mutableListOf<Int>()
        val required = originals.indices.filter { originals[it].mustPreserve }
        var remaining = 1024 * 1024
        val output = value.mapIndexed { index, item ->
            require(item is JsonObject && item.values.all { it is JsonPrimitive && it.isString })
            val content = requireNotNull(item["content"]).jsonPrimitive.content
            remaining -= content.length
            require(remaining >= 0)
            val sourceIndex = indexes[item]?.removeFirstOrNull()
            if (sourceIndex != null) {
                if (originals[sourceIndex].mustPreserve) preserved += sourceIndex
                originals[sourceIndex]
            } else {
                require(item.keys == setOf("role", "content"))
                val role = requireNotNull(MessageRole.entries.find { it.name.lowercase() == item.getValue("role").jsonPrimitive.content })
                val source = originals.getOrNull(index)?.takeIf { originals.size == value.size && !it.mustPreserve }
                PreparedMessage(role, content, source?.origin ?: PromptOrigin(stage, emptyList()),
                    sources = source?.sources?.take(1).orEmpty())
            }
        }
        require(preserved == required && output.any { it.content.isNotBlank() || it.reasoning.isNotEmpty() })
        return output
    }

    private val PreparedMessage.mustPreserve: Boolean
        get() = isSPresetProtected || authorName != null || reasoning.isNotEmpty()
}
