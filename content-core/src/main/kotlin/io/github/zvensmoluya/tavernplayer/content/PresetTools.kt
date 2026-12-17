package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.*

/** Declarative output only. Neither the built-in services of a provider nor a bound action is a function schema. */
data class PresetTools(val definitions: List<PresetToolDefinition> = emptyList(), val choice: String? = null) {
    fun toWire(): JsonObject = buildJsonObject {
        if (definitions.isNotEmpty()) putJsonArray("tools") {
            definitions.forEach { tool ->
                addJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", tool.parameters)
                    }
                }
            }
        }
        choice?.let { mode ->
            if (mode in modes) put("tool_choice", mode)
            else putJsonObject("tool_choice") {
                put("type", "function")
                putJsonObject("function") { put("name", mode) }
            }
        }
    }

    companion object {
        private val modes = setOf("auto", "required", "none")
        private val namePattern = Regex("[a-zA-Z0-9_-]{1,64}")

        /** Accept only ST / Chat Completions function declarations. The final request script uses the same parser. */
        fun parse(body: JsonObject): PresetTools {
            val array = body["tools"]?.jsonArray ?: JsonArray(emptyList())
            require(array.size <= 128 && array.toString().length <= 256 * 1024)
            val names = mutableSetOf<String>()
            val definitions = array.map {
                val function = it.jsonObject.function()
                require(function.keys.all { key -> key in setOf("name", "description", "parameters") })
                val name = function.getValue("name").string()
                require(namePattern.matches(name) && names.add(name))
                val schema = function["parameters"]?.jsonObject ?: buildJsonObject { put("type", "object") }
                require(schema["type"]?.let { type -> type.string() == "object" } != false)
                PresetToolDefinition(name, function["description"]?.string().orEmpty(), schema)
            }
            val choice = when (val value = body["tool_choice"]) {
                null -> null
                is JsonObject -> {
                    val function = value.function()
                    require(function.keys == setOf("name"))
                    function.getValue("name").string().also { require(it !in modes && it in names) }
                }
                else -> value.string().also { require(it in modes) }
            }
            require(definitions.isNotEmpty() || choice == null || choice == "none" || choice == "auto")
            return PresetTools(definitions, choice.takeIf { definitions.isNotEmpty() })
        }

        private fun JsonElement.string() = jsonPrimitive.also { require(it.isString) }.content

        private fun JsonObject.function(): JsonObject {
            require(keys == setOf("type", "function") && getValue("type").string() == "function")
            return getValue("function").jsonObject
        }
    }
}

val SPresetSettings.consumesToolCalls: Boolean
    get() = outputPreprocessing.enabled && outputPreprocessing.consumeToolCalls

internal fun readPresetTools(
    source: JsonObject,
    settings: SPresetSettings,
    diagnostics: MutableList<CompatibilityDiagnostic>? = null,
): PresetTools {
    fun meaningful(value: JsonElement?) = when (value) {
        null, JsonNull -> false
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
        is JsonPrimitive -> value.content.isNotBlank()
    }
    if (!meaningful(source["tools"]) && !meaningful(source["tool_choice"])) return PresetTools()
    if (!settings.consumesToolCalls) {
        diagnostics?.add(CompatibilityDiagnostic(CompatibilitySeverity.WARNING, "UNSUPPORTED_TOOLS_PRESERVED",
            "预设未启用工具调用转正文，已保留工具声明，本轮不发送"))
        return PresetTools()
    }
    return try {
        PresetTools.parse(source)
    } catch (_: Exception) {
        diagnostics?.add(CompatibilityDiagnostic(CompatibilitySeverity.WARNING, "INVALID_TOOL_DECLARATIONS",
            "工具声明或选择无效，已保留原配置，不发送该组声明"))
        PresetTools()
    }
}
