package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

data class SPresetSettings(
    val macroNest: Boolean = false,
    val chatSquash: ChatSquashSettings = ChatSquashSettings(),
) {
    // The stop list belongs to request settings, independently of whether the tag matched this turn.
    val stopStrings: List<String> by lazy {
        with(chatSquash) {
            if (!enabled || !enableStopString || stopString.isEmpty()) return@lazy emptyList()
            val stop = parseJson(stopString)
            if (stop is JsonArray) {
                stop.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
            } else {
                listOf((stop as? JsonPrimitive)?.takeIf { it.isString }?.content ?: stopString)
            }.filter { it.isNotEmpty() }.distinct()
        }
    }
}

@Serializable
data class ChatSquashSettings(
    val enabled: Boolean = false,
    val conditionalEnabled: Boolean = false,
    val conditionalTag: String = "",
    val separateChatHistory: Boolean = false,
    val parseClewd: Boolean = true,
    val userRoleSystem: Boolean = false,
    val role: String = "assistant",
    val enableStopString: Boolean = false,
    val stopString: String = "User:",
    val userPrefix: String = "\n\nUser:",
    val userSuffix: String = "",
    val charPrefix: String = "\n\nAssistant:",
    val charSuffix: String = "",
    val prefixSystem: String = "",
    val suffixSystem: String = "",
    val enableSquashedSeparator: Boolean = false,
    val squashedSeparatorRegex: Boolean = false,
    val squashedSeparatorString: String = "",
    val squashedPostScriptEnable: Boolean = false,
    val squashedPostScript: String = "",
    val reSplit: Boolean = false,
)

private const val LEGACY_SETTINGS = "SPresetSettings"
private const val LEGACY_REGEX = "regexes-bindings"

private fun MutableList<CompatibilityDiagnostic>.warning(code: String, message: String, source: String? = null) {
    add(CompatibilityDiagnostic(CompatibilitySeverity.WARNING, code, message, source))
}

@OptIn(ExperimentalSerializationApi::class)
private val settingsJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

private fun parseJson(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (_: IllegalArgumentException) {
    null
}

private fun List<PresetPromptDefinition>.payload(id: String): String? =
    firstOrNull { it.identifier == id }?.content?.takeIf { it.isNotBlank() }

internal class SPresetImport(val settings: SPresetSettings, val raw: JsonObject?)

internal fun readSPreset(
    source: JsonObject,
    prompts: List<PresetPromptDefinition>,
    diagnostics: MutableList<CompatibilityDiagnostic>? = null,
): SPresetImport {
    fun invalid(path: String) {
        diagnostics?.warning("INVALID_SPRESET_SETTING", "SPreset 配置无效，已使用默认值", path)
    }
    val extension = (source["extensions"] as? JsonObject)?.get("SPreset")
    val config = if (extension != null) {
        (extension as? JsonObject).also { if (it == null) invalid("extensions.SPreset") }
    } else {
        prompts.payload(LEGACY_SETTINGS)?.let { text ->
            (parseJson(text) as? JsonObject).also { if (it == null) invalid(LEGACY_SETTINGS) }
        }
    } ?: return SPresetImport(SPresetSettings(), null)

    val macroNest = config["MacroNest"]?.let { value ->
        (value as? JsonPrimitive)?.booleanOrNull ?: false.also { invalid("SPreset.MacroNest") }
    } ?: false
    val squash = config["ChatSquash"]?.let {
        try {
            val settings = settingsJson.decodeFromJsonElement(ChatSquashSettings.serializer(), it)
            if (settings.role in setOf("system", "user", "assistant", "follow")) settings else {
                invalid("SPreset.ChatSquash.role")
                settings.copy(role = "assistant")
            }
        } catch (_: IllegalArgumentException) {
            invalid("SPreset.ChatSquash")
            null
        }
    } ?: ChatSquashSettings()

    if (diagnostics != null) {
        fun warn(path: String) = diagnostics.warning(
            "UNSUPPORTED_SPRESET_FEATURE", "预设启用了 SPreset 的 $path，已保留配置但不会执行", "SPreset.$path",
        )
        fun JsonElement?.enabled() = ((this as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
        for (name in listOf("OutputPreprocessing", "FinalRequestProcessing", "ForcedPostProcessing")) {
            if (config[name].enabled()) warn(name)
        }
        if (squash.squashedPostScriptEnable) warn("ChatSquash.squashed_post_script")
        if ((config["ToolBindings"] as? JsonObject)?.values?.any { it.enabled() } == true) warn("ToolBindings")
        if ((config["MessageInjections"] as? JsonObject)?.isNotEmpty() == true) warn("MessageInjections")
    }
    return SPresetImport(SPresetSettings(macroNest, squash), config)
}

internal fun JsonObject.nativeRegexes(): JsonElement? =
    (this["extensions"] as? JsonObject)?.get("regex_scripts") ?: this["regex_scripts"]

/** ST 1.13.5+ wins when populated. Old xiaobai scripts only augment the fallback by missing id. */
internal fun resolvePresetRegexes(
    source: JsonObject,
    prompts: List<PresetPromptDefinition>,
    config: JsonObject?,
    diagnostics: MutableList<CompatibilityDiagnostic>,
): JsonElement? {
    val native = source.nativeRegexes()
    if (native is JsonArray && native.isNotEmpty()) return native
    val bound = (config?.get("RegexBinding") as? JsonObject)?.get("regexes")
    if (bound != null && bound !is JsonArray) {
        diagnostics.warning("INVALID_SPRESET_REGEX", "SPreset.RegexBinding.regexes 应为数组")
    }
    val base = (bound as? JsonArray)?.takeIf { it.isNotEmpty() } ?: prompts.payload(LEGACY_REGEX)?.let {
        (parseJson(it) as? JsonArray).also { values ->
            if (values == null) diagnostics.warning("INVALID_SPRESET_REGEX", "旧版绑定正则内容无效", LEGACY_REGEX)
        }
    }
    val bucket = (source["prompt_order"] as? JsonArray)?.getOrNull(1) as? JsonObject
    val legacy = (bucket?.get("xiaobai_ext") as? JsonObject)?.get("regexBindings") as? JsonObject
    val extra = legacy?.get("scripts") as? JsonArray
    if (base.isNullOrEmpty() && extra.isNullOrEmpty()) return native

    val seen = mutableSetOf<String>()
    val rules = (base.orEmpty() + extra.orEmpty()).filter { rule ->
        val id = ((rule as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
        id.isNullOrBlank() || seen.add(id)
    }
    return JsonArray(rules)
}

/** Only clear populated fallback lists on deletion. Keep unrelated fields and opaque payloads intact. */
internal fun clearLegacyRegexes(
    root: MutableMap<String, JsonElement>,
    prompts: List<PresetPromptDefinition>,
): List<PresetPromptDefinition> {
    if (root["regex_scripts"] !is JsonArray &&
        (root["extensions"] as? JsonObject)?.get("regex_scripts") !is JsonArray
    ) return prompts

    fun JsonObject.clearList(vararg path: String): JsonObject {
        val key = path.first()
        val value = this[key] ?: return this
        val replacement = if (path.size > 1 && value is JsonObject) {
            value.clearList(*path.drop(1).toTypedArray())
        } else if (path.size == 1 && value is JsonArray && value.any { it is JsonObject }) {
            JsonArray(emptyList())
        } else return this
        return if (replacement === value) this else JsonObject(this + (key to replacement))
    }
    if (root["regex_scripts"] is JsonArray) root["regex_scripts"] = JsonArray(emptyList())
    (root["extensions"] as? JsonObject)?.let {
        root["extensions"] = it.clearList("SPreset", "RegexBinding", "regexes")
    }
    (root["prompt_order"] as? JsonArray)?.let { buckets ->
        val old = buckets.getOrNull(1) as? JsonObject ?: return@let
        val updated = old.clearList("xiaobai_ext", "regexBindings", "scripts")
        if (updated !== old) root["prompt_order"] = JsonArray(buckets.toMutableList().apply { set(1, updated) })
    }
    return prompts.map { prompt ->
        when (prompt.identifier) {
            LEGACY_SETTINGS -> {
                val old = parseJson(prompt.content) as? JsonObject ?: return@map prompt
                val updated = old.clearList("RegexBinding", "regexes")
                if (updated === old) prompt else prompt.copy(content = updated.toString())
            }
            LEGACY_REGEX -> if ((parseJson(prompt.content) as? JsonArray)?.any { it is JsonObject } == true) {
                prompt.copy(content = "[]")
            } else prompt
            else -> prompt
        }
    }
}
