package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.serialization.json.*

/** Scripts can inspect the call pair, but cannot forge tool rows, signatures or host metadata. */
object SPresetMessages {
    fun encode(messages: List<PreparedMessage>): JsonArray = buildJsonArray {
        for (message in messages) {
            val extra = message.injection
            addJsonObject {
                put("role", message.role.name.lowercase())
                put("content", message.content)
                message.authorName?.let { put("name", it) }
                extra?.reasoning?.takeIf { it.isNotEmpty() }?.let { put("reasoning", it) }
                if (extra != null && extra.toolCalls.isNotEmpty()) putJsonArray("tool_calls") {
                    for (call in extra.toolCalls) addJsonObject {
                        put("id", call.id)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", call.name)
                            put("arguments", call.arguments.toString())
                        }
                    }
                }
            }
            for (result in extra?.toolResults.orEmpty()) addJsonObject {
                put("role", "tool")
                put("tool_call_id", result.toolCallId)
                val value = result.content
                put("content", if (value is JsonPrimitive && value.isString) value.content else value.toString())
            }
        }
    }

    fun decode(value: JsonElement, originals: List<PreparedMessage>, stage: String): List<PreparedMessage> {
        require(value is JsonArray && value.size in 1..4096)
        val wire = encode(originals)
        if (value == wire) return originals

        // Match only the first row of each group. A tool reply can never stand on its own.
        val indexes = mutableMapOf<JsonElement, ArrayDeque<Int>>()
        val starts = IntArray(originals.size + 1)
        originals.forEachIndexed { index, message ->
            indexes.getOrPut(wire[starts[index]]) { ArrayDeque() }.addLast(index)
            starts[index + 1] = starts[index] + 1 + message.injection?.toolResults.orEmpty().size
        }
        val preserved = mutableListOf<Int>()
        val required = originals.indices.filter { originals[it].mustPreserve }
        var remaining = 1024 * 1024
        var index = 0
        val output = mutableListOf<PreparedMessage>()
        while (index < value.size) {
            val item = value[index]
            require(item is JsonObject)
            val content = item.getValue("content").jsonPrimitive.also { require(it.isString) }.content
            remaining -= content.length
            require(remaining >= 0)
            val sourceIndex = indexes[item]?.removeFirstOrNull()
            if (sourceIndex != null) {
                val start = starts[sourceIndex]
                val size = starts[sourceIndex + 1] - start
                require(index + size <= value.size)
                for (offset in 1 until size) require(value[index + offset] == wire[start + offset])
                if (originals[sourceIndex].mustPreserve) preserved += sourceIndex
                output += originals[sourceIndex]
                index += size
            } else {
                require(item.keys == setOf("role", "content"))
                val role = requireNotNull(MessageRole.entries.find { it.name.lowercase() == item.getValue("role").jsonPrimitive.content })
                val source = originals.getOrNull(output.size)?.takeIf { wire.size == value.size && !it.mustPreserve }
                output += PreparedMessage(role, content, source?.origin ?: PromptOrigin(stage, emptyList()),
                    sources = source?.sources?.take(1).orEmpty())
                index++
            }
        }
        require(preserved == required && output.any { it.content.isNotBlank() || it.reasoning.isNotEmpty() || it.injection != null })
        return output
    }

    private val PreparedMessage.mustPreserve: Boolean
        get() = isSPresetProtected || authorName != null || reasoning.isNotEmpty()
}
