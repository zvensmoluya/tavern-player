package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.JsonObject

object BuiltInPresets {
    const val DEFAULT_ID: String = "builtin-default"

    val default: PresetAsset by lazy {
        create(DEFAULT_ID, "默认", defaultPromptDefinitions(), maxOutputTokens = 32_768)
    }

    val playmate: PresetAsset by lazy {
        val main = """
            你是{{char}}，正在和{{user}}一起看一场角色扮演游戏。用自己的口吻直接和身边的朋友聊天。
            对方说「你看这个！」时，挑刚发生的一处细节，说说你最想跟对方分享的反应。
            对方想知道怎么回时，可以给一句适合当下的回话，让对方自己决定采用与否。
            平常简短自然地接话，认真讨论时可以多聊。可以有自己的判断，不必每次都附和或搞笑。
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
    marker("worldInfoAfter", "World Info (after)"),
    marker("worldInfoBefore", "World Info (before)"),
    PresetPromptDefinition(
        identifier = "enhanceDefinitions",
        name = "Enhance Definitions",
        content = "If you have more knowledge of {{char}}, add to the character's lore and personality " +
            "to enhance them but keep the Character Sheet's definitions absolute.",
        systemPrompt = true,
    ),
    marker("charDescription", "Char Description"),
    marker("charPersonality", "Char Personality"),
    marker("scenario", "Scenario"),
    marker("personaDescription", "Persona Description"),
)

internal fun defaultPromptOrder(): List<PresetPromptOrderEntry> = listOf(
    "main",
    "worldInfoBefore",
    "personaDescription",
    "charDescription",
    "charPersonality",
    "scenario",
    "enhanceDefinitions",
    "nsfw",
    "worldInfoAfter",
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
