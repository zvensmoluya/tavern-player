package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.SUPPORTED_SPRESET_POST_MODES

/** Keep player-owned text in its original message, role and request slot. */
val PreparedMessage.isSPresetProtected: Boolean
    get() = required || injection != null || origin.stage == PLAYMATE_STORY_STAGE ||
        origin.stage == TURN_GUIDANCE_STAGE || origin.stage == "conversation-state" ||
        origin.stage == "mvu-state" || origin.stage == "assistant-state-contract" || origin.stage == "assistant-state-reminder"

/** ST postProcessPrompt operates on the request before routing to a provider, including custom URLs.
 * The text-only PreparedMessage model has no tool role, so *_tools has identical semantics here.
 */
object SPresetPostProcessing {
    fun apply(
        messages: List<PreparedMessage>,
        mode: String?,
        characterName: String,
        userName: String,
    ): List<PreparedMessage> {
        if (mode.isNullOrEmpty() || mode !in SUPPORTED_SPRESET_POST_MODES) return messages
        if (messages.isEmpty()) return listOf(placeholder())

        val single = mode == "single"
        val normalized = messages.map { message ->
            if (message.boundary) return@map message
            val author = when {
                message.role != MessageRole.SYSTEM -> message.authorName
                message.authorName == "example_assistant" -> characterName
                message.authorName == "example_user" -> userName
                else -> null
            }
            var text = message.content.prefixedBy(author)
            if (single) {
                text = when (message.role) {
                    MessageRole.USER -> text.prefixedBy(userName)
                    MessageRole.ASSISTANT -> text.prefixedBy(characterName)
                    MessageRole.SYSTEM -> text
                }
            }
            val prefixLength = text.length - message.content.length
            message.copy(
                role = if (single) MessageRole.USER else message.role,
                content = text,
                authorName = null,
                sources = if (prefixLength == 0) message.sources else message.sources.mapIndexed { index, source ->
                    if (index == 0) source else source.copy(offset = source.offset + prefixLength)
                },
            )
        }

        val merged = mergeRuns(normalized)
        val strict = mode == "strict" || mode == "strict_tools"
        if (!strict && mode != "semi" && mode != "semi_tools") return merged

        // ST merges the leading system block before converting subsequent system messages to user.
        // Multiple protected system messages can keep the leading block split in Player.
        val firstTurn = merged.indexOfFirst { it.role != MessageRole.SYSTEM }.let { if (it < 0) merged.size else it }
        val converted = merged.mapIndexedTo(mutableListOf()) { index, message ->
            if (index >= firstTurn && message.role == MessageRole.SYSTEM && !message.boundary) {
                message.copy(role = MessageRole.USER)
            } else message
        }
        if (strict && converted.getOrNull(firstTurn)?.role != MessageRole.USER) {
            converted.add(firstTurn, placeholder())
        }
        return mergeRuns(converted)
    }

    private val PreparedMessage.boundary: Boolean get() = isSPresetProtected || reasoning.isNotEmpty()

    private fun String.prefixedBy(name: String?): String =
        if (name.isNullOrEmpty() || startsWith("$name: ")) this else "$name: $this"

    private fun placeholder() = PreparedMessage(
        MessageRole.USER, "[Start a new chat]", PromptOrigin("spreset-placeholder", emptyList()),
    )

    private fun mergeRuns(messages: List<PreparedMessage>): List<PreparedMessage> = buildList {
        var start = 0
        while (start < messages.size) {
            val first = messages[start]
            var end = start + 1
            if (!first.boundary) {
                while (end < messages.size) {
                    val next = messages[end]
                    if (next.boundary || next.role != first.role || next.content.isEmpty()) break
                    end++
                }
            }
            add(if (end == start + 1) first else merge(messages.subList(start, end)))
            start = end
        }
    }

    private fun merge(parts: List<PreparedMessage>): PreparedMessage {
        val sources = mutableListOf<ContextSource>()
        val text = buildString {
            for ((index, message) in parts.withIndex()) {
                val start = length
                if (index != 0) append("\n\n")
                sources += ContextSource(start, message.sources.firstOrNull()?.title ?: message.contextTitle())
                for (source in message.sources.drop(1)) sources += source.copy(offset = length + source.offset)
                append(message.content)
            }
        }
        return parts.first().copy(
            content = text,
            sources = sources,
            origin = PromptOrigin("spreset-post-processing", parts.flatMap { it.origin.sourceIds }),
        )
    }
}
