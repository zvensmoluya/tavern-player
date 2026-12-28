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

/** Use the mapped request order. Attach a compiled label only when the complete sequence aligns. */
internal fun ProviderRequestPreview.captureText(plan: GenerationPlan): List<ContextPassage> {
    val mapped = buildList {
        systemInstruction?.let { add(ProviderPreviewMessage("system", it)) }
        addAll(messages)
    }
    val sources = orderedSources ?: plan.messages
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
            } else return mapped.plainPassages()
            if (offset == block.content.length) break
            if (!block.content.startsWith("\n\n", offset)) return mapped.plainPassages()
            offset += 2
        } while (true)
    }
    val text = if (sourceIndex == sources.size) passages else mapped.plainPassages()
    val nested = structuredMessages.lastOrNull()?.readContextPassages().orEmpty()
    return if (nested.isEmpty()) text else text + nested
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
