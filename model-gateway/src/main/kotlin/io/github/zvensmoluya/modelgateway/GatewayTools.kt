package io.github.zvensmoluya.modelgateway

import kotlinx.serialization.json.*

/** Static wire data only. No callback or executable code crosses into the gateway. */
data class GatewayTool(val name: String, val description: String, val parameters: JsonObject)
data class GatewayToolCall(
    val id: String, val name: String, val arguments: JsonObject, val signature: String = "",
)
data class GatewayToolResult(
    val id: String, val name: String, val content: JsonElement, val isError: Boolean = false,
) {
    internal val text: String get() = (content as? JsonPrimitive)?.takeIf { it.isString }?.content ?: content.toString()
}

data class GatewayStructure(
    val calls: List<GatewayToolCall> = emptyList(),
    val results: List<GatewayToolResult> = emptyList(),
    val reasoning: String = "",
    val signature: String = "",
    val openRouter: Boolean = false,
    val replay: JsonArray? = null,
)

internal fun JsonObjectBuilder.putToolOptions(protocol: ModelProtocol, tools: List<GatewayTool>, choice: String?) {
    if (tools.isEmpty()) return
    val definitions = JsonArray(tools.map { tool ->
        val schema = buildJsonObject {
            if (protocol == ModelProtocol.OPENAI_RESPONSES || protocol == ModelProtocol.GEMINI_INTERACTIONS)
                put("type", "function")
            put("name", tool.name)
            put("description", tool.description)
            put(when (protocol) {
                ModelProtocol.ANTHROPIC_MESSAGES -> "input_schema"
                ModelProtocol.GEMINI_GENERATE_CONTENT -> "parametersJsonSchema"
                else -> "parameters"
            }, tool.parameters)
        }
        if (protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS) buildJsonObject {
            put("type", "function")
            put("function", schema)
        } else schema
    })
    if (protocol == ModelProtocol.GEMINI_GENERATE_CONTENT) {
        put("tools", buildJsonArray { addJsonObject { put("functionDeclarations", definitions) } })
    } else put("tools", definitions)

    if (choice == null) return
    val named = choice !in setOf("auto", "required", "none")
    when (protocol) {
        ModelProtocol.OPENAI_RESPONSES, ModelProtocol.OPENAI_CHAT_COMPLETIONS ->
            if (!named) put("tool_choice", choice) else putJsonObject("tool_choice") {
                put("type", "function")
                if (protocol == ModelProtocol.OPENAI_RESPONSES) put("name", choice)
                else putJsonObject("function") { put("name", choice) }
            }
        ModelProtocol.ANTHROPIC_MESSAGES -> putJsonObject("tool_choice") {
            put("type", when { named -> "tool"; choice == "required" -> "any"; else -> choice })
            if (named) put("name", choice)
        }
        ModelProtocol.GEMINI_GENERATE_CONTENT -> putJsonObject("toolConfig") {
            putJsonObject("functionCallingConfig") {
                put("mode", if (named || choice == "required") "ANY" else choice.uppercase())
                if (named) putJsonArray("allowedFunctionNames") { add(choice) }
            }
        }
        ModelProtocol.GEMINI_INTERACTIONS -> Unit // Nested under generation_config.
    }
}

internal fun JsonObjectBuilder.putInteractionChoice(choice: String) {
    when (choice) {
        "none", "auto" -> put("tool_choice", choice)
        "required" -> put("tool_choice", "any")
        else -> putJsonObject("tool_choice") {
            putJsonObject("allowed_tools") {
                put("mode", "any")
                putJsonArray("tools") { add(choice) }
            }
        }
    }
}
