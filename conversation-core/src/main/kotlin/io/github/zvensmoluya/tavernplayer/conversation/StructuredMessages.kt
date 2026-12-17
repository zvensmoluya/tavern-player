package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection

/**
 * Bind after resolving prompt order, conditions and depth, before any merging or trimming.
 * One unit owns its parallel calls and all their replies. No added tool-role chat turns.
 */
internal fun List<BudgetMessage>.bindStructuredMessages(
    diagnostics: MutableList<CompilationDiagnostic>,
    trace: MutableList<CompilationTraceEntry>,
): List<BudgetMessage> {
    if (none { it.full.injection != null }) return this
    val seen = mutableSetOf<String>()
    val output = mutableListOf<BudgetMessage>()
    var index = 0
    while (index < size) {
        val candidate = get(index++)
        val message = candidate.full
        val injection = message.injection
        if (injection == null) {
            output += candidate
            continue
        }

        val sources = message.origin.sourceIds.toMutableList()
        fun reject(reason: String): List<BudgetMessage> {
            diagnostics += CompilationDiagnostic(
                DiagnosticSeverity.ERROR, "SPRESET_MESSAGE_PAIR_INVALID",
                "预设结构化消息$reason，请检查条目开关、顺序和调用 ID", sources.firstOrNull(),
            )
            return emptyList()
        }
        if (message.required) return reject("与必选提示冲突")
        val calls = injection.toolCalls.associateBy { it.id }
        if (calls.size != injection.toolCalls.size || calls.keys.any { !seen.add(it) }) return reject("含重复的工具调用 ID")
        val results = injection.toolResults.toMutableList()
        // A separate results-only prompt is valid only immediately after its call.
        while (results.size < calls.size && index < size) {
            val next = get(index).full
            val companion = next.injection ?: break
            if (next.required || next.content.isNotBlank() || !companion.onlyResults()) break
            results += companion.toolResults
            sources += next.origin.sourceIds
            index++
        }
        if (results.size != calls.size || results.map { it.toolCallId }.toSet() != calls.keys) {
            return reject("中的调用和结果没有一一对应")
        }
        val paired = results.map { result ->
            val name = calls.getValue(result.toolCallId).name
            if (result.name.isNotEmpty() && name != result.name) return reject("中的工具名称不匹配")
            result.copy(name = name)
        }
        val bound = message.copy(
            role = if (calls.isNotEmpty()) MessageRole.ASSISTANT else message.role,
            injection = injection.copy(toolResults = paired),
            origin = message.origin.copy(sourceIds = sources),
        )
        output += BudgetMessage(bound, candidate.optionalWorldIds)
        trace += CompilationTraceEntry("spreset-message-injection", sources,
            "calls=${calls.size} results=${paired.size} reasoning=${injection.reasoning.isNotEmpty()}", bound.role)
    }
    return output
}

private fun SPresetMessageInjection.onlyResults() =
    toolResults.isNotEmpty() && toolCalls.isEmpty() && reasoning.isEmpty() && signature.isEmpty()
