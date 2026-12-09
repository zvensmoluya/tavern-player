package io.github.zvensmoluya.tavernplayer.conversation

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
    return if (sourceIndex == sources.size) passages else mapped.plainPassages()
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
