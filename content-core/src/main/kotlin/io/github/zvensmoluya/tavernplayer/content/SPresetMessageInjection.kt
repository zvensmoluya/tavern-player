package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class SPresetMessageInjection(
    val reasoning: String = "",
    val signature: String = "",
    val toolCalls: List<PresetToolCall> = emptyList(),
    val toolResults: List<PresetToolResult> = emptyList(),
)

@Serializable
data class PresetToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val signature: String = "",
)

@Serializable
data class PresetToolResult(
    val toolCallId: String,
    val name: String = "",
    val content: JsonElement,
    val isError: Boolean = false,
)

@Serializable
data class PresetToolDefinition(val name: String, val description: String, val parameters: JsonObject)

/** Validate one binding atomically. Call/result pairing depends on the active order at generation time. */
internal fun parseSPresetInjection(config: JsonObject): SPresetMessageInjection {
    val ids = mutableSetOf<String>()
    val calls = requireNotNull(config["toolCalls"] as? JsonArray).map { entry ->
        val call = requireNotNull(entry as? JsonObject)
        val fn = call["function"] as? JsonObject
        val id = call.text("id").trim()
        val name = call.text("name").ifEmpty { fn.text("name") }.trim()
        require(id.isNotEmpty() && ids.add(id) && name.isNotEmpty())
        val args = call["arguments"]?.takeUnless { it is JsonNull } ?: fn?.get("arguments")
        val obj = when (args) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> args
            is JsonPrimitive -> {
                require(args.isString)
                requireNotNull(Json.parseToJsonElement(args.content.ifEmpty { "{}" }) as? JsonObject)
            }
            else -> throw IllegalArgumentException()
        }
        PresetToolCall(id, name, obj, call.text("signature"))
    }
    val results = requireNotNull(config["toolResults"] as? JsonArray).map { entry ->
        val result = requireNotNull(entry as? JsonObject)
        val id = result.text("toolCallId").ifEmpty { result.text("tool_call_id") }.trim()
        require(id.isNotEmpty())
        PresetToolResult(
            toolCallId = id,
            name = result.text("name").trim(),
            content = result["content"] ?: JsonPrimitive(""),
            isError = ((result["isError"] ?: result["is_error"]) as? JsonPrimitive)?.booleanOrNull == true,
        )
    }
    return SPresetMessageInjection(config.text("reasoning"), config.text("signature"), calls, results)
}

private fun JsonObject?.text(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
