package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.JsonObject

const val WORLD_INFO_BEFORE_MARKER = "worldInfoBefore"
const val WORLD_INFO_AFTER_MARKER = "worldInfoAfter"
const val CHAR_DESCRIPTION_MARKER = "charDescription"
const val CHAR_PERSONALITY_MARKER = "charPersonality"
const val SCENARIO_MARKER = "scenario"

// These order entries alone can locate or explicitly disable a field supplied by the card.
val CHARACTER_FIELD_MARKERS = listOf(CHAR_DESCRIPTION_MARKER, CHAR_PERSONALITY_MARKER, SCENARIO_MARKER)
val CHARACTER_SETTING_MARKERS = CHARACTER_FIELD_MARKERS + listOf(WORLD_INFO_BEFORE_MARKER, WORLD_INFO_AFTER_MARKER)

object BuiltInPresets {
    const val DEFAULT_ID: String = "builtin-default"

    val default: PresetAsset by lazy {
        create(DEFAULT_ID, "默认", defaultPromptDefinitions(), maxOutputTokens = 32_768)
    }

    val playmate: PresetAsset by lazy {
        val main = """
            你是{{char}}，正在和{{user}}一起看一场角色扮演游戏。
            结合共同读到的剧情和你们之前聊过的事，回应朋友眼下最关心的那一点。分清剧情里已经发生的事和自己的猜测。
        """.trimIndent()
        create("builtin-playmate", "默认玩伴", defaultPromptDefinitions().map {
            if (it.identifier == "main") it.copy(name = "陪玩方式", content = main, forbidOverrides = true) else it
        }, maxOutputTokens = 4_096)
    }

    private fun create(
        id: String,
        name: String,
        prompts: List<PresetPromptDefinition>,
        maxOutputTokens: Int,
    ): PresetAsset {
        val draft = PresetAsset(
            id = id,
            sourceSha256 = "",
            contentSha256 = "",
            name = name,
            prompts = prompts,
            promptOrder = defaultPromptOrder(),
            generationSettings = PresetGenerationSettings(
                maxContextTokens = null,
                maxOutputTokens = maxOutputTokens,
                temperature = 1.0,
                topP = 1.0,
                topK = 0,
                topA = 0.0,
                minP = 0.0,
                repetitionPenalty = 1.0,
                frequencyPenalty = 0.0,
                presencePenalty = 0.0,
                seed = null,
                disabledParameters = PresetGenerationParameter.entries
                    .filterNotTo(mutableSetOf()) { it == PresetGenerationParameter.OUTPUT_LIMIT },
            ),
            controlSettings = PresetControlSettings(),
            source = JsonObject(emptyMap()),
            builtIn = true,
        )
        val source = PresetExporter.exportToJson(draft)
        val fingerprint = PresetExporter.fingerprint(source)
        val finalized = draft.copy(
            sourceSha256 = fingerprint,
            contentSha256 = fingerprint,
            source = source,
        )
        return finalized.copy(initialState = PresetInitialState(source))
    }
}

internal fun defaultPromptDefinitions(): List<PresetPromptDefinition> = listOf(
    PresetPromptDefinition(
        identifier = "main",
        name = "Main Prompt",
        content = "Write {{char}}'s next reply in a fictional chat between {{char}} and {{user}}.",
        systemPrompt = true,
    ),
    PresetPromptDefinition(
        identifier = "nsfw",
        name = "Auxiliary Prompt",
        content = "",
        systemPrompt = true,
    ),
    marker("dialogueExamples", "Chat Examples"),
    PresetPromptDefinition(
        identifier = "jailbreak",
        name = "Post-History Instructions",
        content = "",
        systemPrompt = true,
    ),
    marker("chatHistory", "Chat History"),
    marker(WORLD_INFO_AFTER_MARKER, "World Info (after)"),
    marker(WORLD_INFO_BEFORE_MARKER, "World Info (before)"),
    PresetPromptDefinition(
        identifier = "enhanceDefinitions",
        name = "Enhance Definitions",
        content = "If you have more knowledge of {{char}}, add to the character's lore and personality " +
            "to enhance them but keep the Character Sheet's definitions absolute.",
        systemPrompt = true,
    ),
    marker(CHAR_DESCRIPTION_MARKER, "Char Description"),
    marker(CHAR_PERSONALITY_MARKER, "Char Personality"),
    marker(SCENARIO_MARKER, "Scenario"),
    marker("personaDescription", "Persona Description"),
)

internal fun defaultPromptOrder(): List<PresetPromptOrderEntry> = listOf(
    "main",
    WORLD_INFO_BEFORE_MARKER,
    "personaDescription",
    CHAR_DESCRIPTION_MARKER,
    CHAR_PERSONALITY_MARKER,
    SCENARIO_MARKER,
    "enhanceDefinitions",
    "nsfw",
    WORLD_INFO_AFTER_MARKER,
    "dialogueExamples",
    "chatHistory",
    "jailbreak",
).map { identifier ->
    PresetPromptOrderEntry(
        identifier = identifier,
        enabled = identifier != "enhanceDefinitions",
    )
}

private fun marker(identifier: String, name: String) = PresetPromptDefinition(
    identifier = identifier,
    name = name,
    marker = true,
    systemPrompt = true,
)
