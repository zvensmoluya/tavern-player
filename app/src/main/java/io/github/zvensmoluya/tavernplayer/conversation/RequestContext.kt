package io.github.zvensmoluya.tavernplayer.conversation

/** The continuation reuses the first request. Only retain its additions, never its transient replay. */
internal fun GenerationPlan.withContinuationDetails(message: PreparedMessage?): GenerationPlan {
    val call = nativeToolCall?.takeIf { it.followUpConfirmed } ?: return this
    val step = requireNotNull(message)
    val addedText = if (step.content.isBlank()) emptyList()
        else listOf(ContextPassage("续写追加 · 模型调用前的正文", step.content))
    val label = if (call.name == PlayerDiceTool.definition.name) "本地掷骰结果" else "预设工具结果"
    return copy(sentPassages = sentPassages + addedText, sentStructure = sentStructure + listOf(
        ContextPassage("续写 · 工具调用 · ${call.name} · ${call.callId}", call.arguments.toString()),
        ContextPassage("续写 · $label · ${call.callId}", call.result.toString()),
        ContextPassage("续写 · 工具选择", "none"),
    ))
}

/** Keep structured examples in technical details, separate from the readable prompt. */
internal fun ProviderRequestPreview.captureStructure(): List<ContextPassage> = buildList {
    if (tools.isNotEmpty()) {
        toolChoice?.let { add(ContextPassage("工具选择", it)) }
        tools.forEach { tool ->
            add(ContextPassage("工具声明 · ${tool.name}", listOf(tool.description, tool.parameters.toString())
                .filter(String::isNotBlank).joinToString("\n")))
        }
    }
    for (message in structuredMessages) {
        val data = message.injection ?: continue
        val id = message.origin.sourceIds.joinToString()
        if (data.reasoning.isNotEmpty() || data.signature.isNotEmpty()) {
            val signed = if (data.signature.isNotEmpty()) " · 含签名" else ""
            val title = if (message.isClientContextCall) "上下文封装说明" else "预设推理 · $id$signed"
            add(ContextPassage(title, data.reasoning))
        }
        for (call in data.toolCalls) {
            val signed = if (call.signature.isNotEmpty()) " · 含签名" else ""
            add(ContextPassage("示范调用 · ${call.name} · ${call.id}$signed", call.arguments.toString()))
        }
        for (result in data.toolResults) {
            val error = if (result.isError) " · 错误" else ""
            add(ContextPassage("示范结果 · ${result.toolCallId}$error", result.content.toString()))
        }
    }
    for (omission in omittedPresetControls) {
        if (omission.control.substringBefore('.') in setOf("message", "tool_call", "tool_result", "tools", "tool_choice")) {
            add(ContextPassage("已省略 · ${omission.control}", omission.reason))
        }
    }
}

private data class CapturedContext(
    val passages: List<ContextPassage>,
    val rows: List<String>?,
)

internal fun ProviderRequestPreview.captureText(plan: GenerationPlan): List<ContextPassage> = capture(plan).passages

/** A prefix shifts every source span. A destructive edit invalidates those spans. */
internal fun PreparedMessage.withPanelText(text: String): PreparedMessage {
    if (text == content) return this
    val start = text.indexOf(content)
    val labels = if (start < 0 || sources.isEmpty() || content.isEmpty()) emptyList() else buildList {
        if (start > 0) add(ContextSource(0, "预设面板 · 文本插入"))
        sources.forEach { add(it.copy(offset = it.offset + start)) }
        val end = start + content.length
        if (end < text.length) add(ContextSource(end, "预设面板 · 文本插入"))
    }
    return copy(content = text, sources = labels)
}

private fun ProviderRequestPreview.capture(
    plan: GenerationPlan,
    originalRows: List<PreparedMessage> = emptyList(),
): CapturedContext {
    val mapped = buildList {
        systemInstruction?.let { add(ProviderPreviewMessage("system", it)) }
        addAll(messages)
    }
    val aligned = alignedPassages(plan, mapped)
    val text = aligned ?: mapped.plainPassages()
    val nested = structuredMessages.singleOrNull { it.isClientContextCall }?.readContextPassages().orEmpty()
    if (plan.messages.any { it.isClientContextCall }) {
        // The outer synthetic instruction is not evidence. Inspect the actual typed result.
        val labelled = if (nested.size != originalRows.size) nested else nested.flatMapIndexed { index, passage ->
            val row = originalRows[index].withPanelText(passage.text)
            if (row.sources.isEmpty()) listOf(passage)
            else row.contextPassages().map { it.copy(title = "工具读取 · ${it.title}") }
        }
        return CapturedContext(text + labelled, nested.takeIf { it.isNotEmpty() }?.map { it.text })
    }
    // A lossy mapping keeps the readable wire text only. Never confirm against a
    // coincidental copy of a missing entry elsewhere in the chat history.
    val rows = if (aligned == null || plan.worldBookEvidence.isEmpty()) null else plan.messages.map { it.content }
    return CapturedContext(text, rows)
}

/** Use the mapped request order. Attach compiled labels only when the complete sequence aligns. */
private fun ProviderRequestPreview.alignedPassages(plan: GenerationPlan, mapped: List<ProviderPreviewMessage>): List<ContextPassage>? {
    val sources = plan.messages
    val passages = mutableListOf<ContextPassage>()
    var sourceIndex = 0
    for (block in mapped) {
        if (block.role == "thought") {
            if (block.content.isNotEmpty()) passages += ContextPassage("聊天历史 · 思考摘要", block.content)
            continue
        }
        var offset = 0
        do {
            val source = sources.getOrNull(sourceIndex)
            if (source != null && block.content.startsWith(source.content, offset)) {
                val parts = source.contextPassages()
                if (offset > 0) passages[passages.lastIndex] = passages.last().let { it.copy(text = it.text + "\n\n") }
                passages += parts
                offset += source.content.length
                sourceIndex++
            } else if (assistantPrefillApplied && source == null && block.content.substring(offset) == plan.assistantPrefill) {
                if (offset > 0) passages[passages.lastIndex] = passages.last().let { it.copy(text = it.text + "\n\n") }
                passages += ContextPassage("预设 · 回复开头", plan.assistantPrefill)
                offset = block.content.length
            } else return null
            if (offset == block.content.length) break
            if (!block.content.startsWith("\n\n", offset)) return null
            offset += 2
        } while (true)
    }
    return passages.takeIf { sourceIndex == sources.size }
}

/** Align text and decode a nested tool result once, before the first provider event. */
internal class MappedContext(
    private val plan: GenerationPlan,
    private val preview: ProviderRequestPreview,
    originalRows: List<PreparedMessage>,
) {
    private val captured = preview.capture(plan, originalRows)
    fun snapshot(confirmed: Boolean) = plan.snapshot(preview, captured, confirmed)
}

internal fun GenerationPlan.requestSnapshot(
    preview: ProviderRequestPreview? = null,
    confirmed: Boolean = false,
): GenerationPlan = snapshot(preview, preview?.capture(this), confirmed)

/** Compilation alone cannot establish that the provider received the request. */
private fun GenerationPlan.snapshot(
    preview: ProviderRequestPreview?,
    captured: CapturedContext?,
    confirmed: Boolean,
): GenerationPlan {
    val rows = captured?.rows
    val evidence = worldBookEvidence.associateBy { it.bookId to it.entryId }
    val notes = mutableListOf<ContextPassage>()
    val statuses = worldBookInjections?.mapValues { (bookId, entries) ->
        entries.mapValues checkEntry@{ (entryId, status) ->
            if (status != WorldBookInjectionStatus.INCLUDED) return@checkEntry status
            val proof = evidence[bookId to entryId] ?: return@checkEntry WorldBookInjectionStatus.UNCONFIRMED
            val retained = rows != null && proof.messageIndices.any { index ->
                rows.getOrNull(index)?.contains(proof.text) == true
            }
            if (retained && confirmed) return@checkEntry status
            val reason = when {
                preview == null -> "编排时已加入，未确认发送"
                rows == null || proof.messageIndices.isEmpty() -> "编排时已加入，协议映射后无法核对来源"
                !retained -> "编排时已加入，最终请求对应位置未找到条目原文"
                else -> "协议请求包含该条目，尚未收到模型响应"
            }
            notes += ContextPassage(proof.title, reason)
            if (rows != null && proof.messageIndices.isNotEmpty() &&
                proof.messageIndices.all { rows.getOrNull(it)?.isBlank() == true }
            ) WorldBookInjectionStatus.NOT_INCLUDED else WorldBookInjectionStatus.UNCONFIRMED
        }
    }
    return copy(
        worldBookInjections = statuses,
        worldBookEvidence = emptyList(),
        contextNotes = contextNotes + notes,
        sentPassages = if (confirmed) captured?.passages.orEmpty() else emptyList(),
        sentStructure = if (confirmed) preview?.captureStructure().orEmpty() else emptyList(),
        sentReasoning = if (confirmed) preview?.reasoning else null,
    )
}

private fun List<ProviderPreviewMessage>.plainPassages() = filter { it.content.isNotEmpty() }.map { block ->
    val title = when (block.role) {
        "system", "developer" -> "系统指令"
        "user", "user_input" -> "用户消息"
        "assistant", "model", "model_output" -> "角色消息"
        "thought" -> "聊天历史 · 思考摘要"
        else -> "请求正文"
    }
    ContextPassage(title, block.content)
}
