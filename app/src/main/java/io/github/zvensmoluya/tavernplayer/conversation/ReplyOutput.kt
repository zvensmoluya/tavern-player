package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ReplyOutputMode
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetToolCall
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import io.github.zvensmoluya.tavernplayer.content.PresetToolResult
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import kotlinx.serialization.json.*

private const val OUTPUT_STAGE = "reply-output"

/** Applied only to the main reply, after preset processing and before provider budget validation. */
internal fun GenerationPlan.withReplyOutput(connection: StoredConnection, outputPreprocessing: Boolean): GenerationPlan {
    val mode = connection.replyOutputMode
    if (mode == ReplyOutputMode.STANDARD || connection.protocol != ModelProtocol.OPENAI_RESPONSES) return this
    val conflict = when {
        replyTextFunction != null -> "预设面板已接管正文输出"
        outputPreprocessing -> "预设已开启输出处理"
        nativeToolsEnabled || tools.isNotEmpty() || toolChoice != null -> "本轮已有工具配置"
        messages.any { it.injection != null } -> "本轮包含结构化示范"
        assistantPrefill.isNotEmpty() -> "预设已设置回复开头"
        else -> null
    }
    if (conflict != null) return copy(diagnostics = diagnostics + CompilationDiagnostic(
        DiagnosticSeverity.WARNING, "REPLY_OUTPUT_SKIPPED", "${conflict}，本轮跳过连接的「${mode.label}」"))

    val read = mode == ReplyOutputMode.READ_WRITE
    return copy(
        messages = if (read) wrapContext(messages) else messages,
        tools = if (read) listOf(readContext, submitResponse) else listOf(submitResponse),
        toolChoice = submitResponse.name,
        replyTextFunction = submitResponse.name,
        trace = trace + CompilationTraceEntry(OUTPUT_STAGE, emptyList(), "正文输出 · ${mode.label}"),
    )
}

private val submitResponse = PresetToolDefinition("submit_response",
    "Submit the entire assistant reply once. Put all text, including required formatting and tags, in content.",
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("content") { put("type", "string") } }
        putJsonArray("required") { add("content") }
        put("additionalProperties", false)
    })

private val readContext = PresetToolDefinition("read_context",
    "Return the conversation in chronological order, with each message's role and content.",
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    })

private fun wrapContext(messages: List<PreparedMessage>): List<PreparedMessage> {
    // Keep player-owned state and its reply contract at the Responses instructions level.
    val (instructions, dialogue) = messages.partition { it.isPlayerInstruction() }
    val origin = PromptOrigin(OUTPUT_STAGE, emptyList())
    val callId = "call_player_context"
    val payload = buildJsonObject { put("messages", SPresetMessages.encode(dialogue)) }
    return instructions + listOf(
        PreparedMessage(MessageRole.USER,
            "Continue the conversation returned by read_context. Respect message roles and the requested language " +
                "and format. Submit the next assistant reply using submit_response.", origin),
        PreparedMessage(MessageRole.ASSISTANT, "", origin, injection = SPresetMessageInjection(
            toolCalls = listOf(PresetToolCall(callId, readContext.name, buildJsonObject {})),
            toolResults = listOf(PresetToolResult(callId, readContext.name, payload)),
        )),
    )
}

internal val PreparedMessage.isClientContextCall: Boolean
    get() = (origin.stage == OUTPUT_STAGE || origin.stage == FloorInterceptor.STAGE) &&
        injection?.toolCalls?.size == 1

/** Keep the actual tool payload searchable in the normal context reader, without parsing model output. */
internal fun PreparedMessage.readContextPassages(): List<ContextPassage> {
    if (origin.stage != OUTPUT_STAGE) return emptyList()
    val result = injection?.toolResults?.singleOrNull() ?: return emptyList()
    val payload = result.content as? JsonObject ?: return emptyList()
    return (payload["messages"] as? JsonArray).orEmpty().map { row ->
        val title = when (row.jsonObject.getValue("role").jsonPrimitive.content) {
            "system" -> "系统指令"
            "assistant" -> "角色消息"
            else -> "用户消息"
        }
        ContextPassage("工具读取 · $title", row.jsonObject.getValue("content").jsonPrimitive.content)
    }
}

internal fun PreparedMessage.isPlayerInstruction() = role == MessageRole.SYSTEM &&
    (origin.stage == "conversation-state" || origin.stage == "assistant-state-contract")
