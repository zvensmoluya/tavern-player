package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.WORLD_INFO_AFTER_MARKER
import io.github.zvensmoluya.tavernplayer.content.WORLD_INFO_BEFORE_MARKER
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import kotlinx.serialization.Serializable

/** UTF-16 offsets into the captured message, including any surrounding preset formatting. */
@Serializable
data class ContextSource(val offset: Int, val title: String)

@Serializable
data class ContextPassage(val title: String, val text: String)

fun PreparedMessage.contextPassages(): List<ContextPassage> {
    if (sources.isEmpty()) return listOf(ContextPassage(contextTitle(), content))
    return sources.mapIndexed { index, source ->
        ContextPassage(source.title, content.substring(source.offset, sources.getOrNull(index + 1)?.offset ?: content.length))
    }
}

internal fun PreparedMessage.contextTitle(promptName: String? = null): String {
    val id = origin.sourceIds.singleOrNull()
    return when (origin.stage) {
        "prompt", "relative", "depth-injection" -> when (id) {
            "charDescription" -> "角色卡 · 角色描述"
            "charPersonality" -> "角色卡 · 性格"
            "scenario" -> "角色卡 · 场景"
            "personaDescription" -> "我的身份"
            "characterDepthPrompt" -> "角色卡 · 深度提示"
            else -> promptName?.let { "预设 · $it" } ?: "提示词"
        }
        "world-book" -> "世界书"
        PLAYMATE_STORY_STAGE -> "共同阅读 · 剧情"
        "playmate" -> when (id) {
            "persona" -> "玩伴 · 内置玩伴人设"
            "chat-instructions" -> "玩伴 · 聊天要求"
            "shared" -> "共同阅读 · 玩家分享的设定"
            "conversation" -> "玩伴 · 阅读位置与聊天分隔"
            else -> "玩伴 · 场外聊天说明"
        }
        TURN_GUIDANCE_STAGE -> if (id == "rewrite") "改写回复" else "本轮提示"
        "system-squash" -> "系统指令"
        "chat-history" -> when (role) {
            MessageRole.USER -> "聊天历史 · 玩家"
            MessageRole.ASSISTANT -> "聊天历史 · 角色"
            MessageRole.SYSTEM -> "聊天历史 · 系统"
        }
        "dialogue-example" -> "角色卡 · 示例对话"
        "control" -> "预设 · 对话指令"
        "conversation-state", "mvu-state" -> "对话状态"
        "assistant-state-contract", "assistant-state-reminder" -> "状态更新指令"
        else -> when (role) {
            MessageRole.USER -> "用户消息"
            MessageRole.ASSISTANT -> "角色消息"
            MessageRole.SYSTEM -> "系统指令"
        }
    }
}

/** Captures names from this generation. An ambiguous or transformed entry keeps its enclosing source. */
internal class ContextSources(
    private val input: NormalGenerationInput, activation: WorldBookActivationResult, trace: List<CompilationTraceEntry>,
    restore: (String) -> String,
) {
    private val prompts = input.preset.prompts.associateBy { it.identifier }
    private val overrides = trace.filter { it.stage == "character-override" }.flatMap { it.sourceIds }.toSet()
    private val books = input.character.worldBooks.associateBy { it.id }
    private val titles = books.flatMap { (bookId, book) -> book.entries.mapIndexed { index, entry ->
        (bookId to entry.id) to listOf("世界书", book.name, entry.comment.ifBlank { entry.name }.ifBlank { "条目 ${index + 1}" })
            .filter { it.isNotBlank() }.joinToString(" · ")
    } }.toMap()
    private val entryTexts = activation.entryTexts.groupBy { it.entryId }.mapValues { (_, entries) ->
        entries.mapNotNull { entry -> titles[entry.bookId to entry.entryId]?.let { it to restore(entry.content) } }
    }

    fun annotate(message: PreparedMessage): PreparedMessage {
        if (message.sources.isNotEmpty()) return message
        // Forced outlet entries append their IDs after the enclosing prompt's identifier.
        val id = if (message.origin.stage == "prompt") message.origin.sourceIds.firstOrNull() else message.origin.sourceIds.singleOrNull()
        val title = if (message.origin.stage == "prompt" && id in overrides)
            if (id == "main") "角色卡 · 系统提示" else "角色卡 · 历史后指令"
        else message.contextTitle(prompts[id]?.let(::promptTitle))
        val sources = mutableListOf(ContextSource(0, title))
        val loreIds = when (message.origin.stage) {
            "world-book" -> message.origin.sourceIds
            "prompt" -> message.origin.sourceIds.drop(1)
            else -> emptyList()
        }
        if (loreIds.isNotEmpty()) {
            val ranges = loreIds.distinct().mapNotNull { entryId ->
                val (label, text) = entryTexts[entryId]?.singleOrNull() ?: return@mapNotNull null
                val start = message.content.indexOf(text)
                if (text.isEmpty() || start < 0 || message.content.indexOf(text, start + 1) >= 0) null
                else Triple(start, start + text.length, label)
            }.sortedBy { it.first }
            if (ranges.zipWithNext().all { (a, b) -> a.second <= b.first }) {
                for ((start, end, label) in ranges) {
                    if (sources.last().offset == start) sources.removeAt(sources.lastIndex)
                    sources += ContextSource(start, label)
                    if (end < message.content.length) sources += ContextSource(end, title)
                }
            }
        }
        return message.copy(sources = sources)
    }

    fun notes(
        statuses: Map<String, Map<String, WorldBookInjectionStatus>>,
        activation: WorldBookActivationResult,
        effective: WorldBookActivationOverrides,
        trace: List<CompilationTraceEntry>,
        enabledIds: Set<String>,
        diagnostics: List<CompilationDiagnostic>,
    ): List<ContextPassage> = buildList {
        val evaluated = activation.entryTexts.map { it.bookId to it.entryId }.toSet()
        val activated = activation.activatedEntryIds.toSet()
        val uniqueIds = input.character.worldBooks.flatMap { it.entries }.groupingBy { it.id }.eachCount()
        val skipped = trace.filter { it.stage == "world-book" || it.stage == "world-book-group" }.mapNotNull { event ->
            val id = event.sourceIds.singleOrNull() ?: return@mapNotNull null
            val reason = when {
                event.decision.startsWith("dropped") && "budget" in event.decision -> "超出世界书预算"
                event.decision.startsWith("failed probability") -> "本轮概率判定未通过"
                event.decision.startsWith("cooldown=") -> "条目冷却中"
                event.decision.startsWith("delay:") -> "未达到条目要求的消息数"
                event.decision.endsWith("lost inclusion group") -> "同组的其他条目已入选"
                else -> return@mapNotNull null
            }
            id to reason
        }.toMap()
        val clipped = trace.filter { it.stage == "context-budget" }.flatMap { it.sourceIds }.toSet()
        val skippedPrompts = trace.filter {
            it.stage == "prompt-order" && it.decision != "included" && it.decision != "SPreset metadata skipped"
        }.associate { event ->
            val id = event.sourceIds.single()
            val reason = when {
                event.decision == "unsupported marker skipped" -> "播放器尚未支持此位置"
                id in enabledIds -> "不适用于本轮生成类型"
                prompts[id]?.spresetConditionEnabled == true -> "本轮预设条件未通过"
                else -> "已关闭"
            }
            id to reason
        }
        fun slotIssue(id: String): String? {
            skippedPrompts[id]?.let { return "预设插槽 $id $it" }
            if (id !in prompts || id !in enabledIds) return "预设缺少 $id 插槽"
            return null
        }
        val historyIssue = slotIssue("chatHistory")
        val examplesIssue = slotIssue("dialogueExamples")
        fun worldInfoIssue(id: String): String? {
            skippedPrompts[id]?.let { return "预设插槽 $id $it" }
            if (id in enabledIds && prompts[id]?.injectionPosition == InjectionPosition.ABSOLUTE && historyIssue != null)
                return "$id 需要按深度插入，但$historyIssue"
            return diagnostics.firstOrNull {
                it.sourceId == id && it.code.startsWith("WORLD_INFO_FORMAT_")
            }?.message
        }
        val beforeIssue = worldInfoIssue(WORLD_INFO_BEFORE_MARKER)
        val afterIssue = worldInfoIssue(WORLD_INFO_AFTER_MARKER)
        for ((bookId, book) in books) for (entry in book.entries) {
            val status = statuses[bookId]?.get(entry.id)
            if (status == WorldBookInjectionStatus.INCLUDED) continue
            val key = bookId to entry.id
            val issue = when (entry.position) {
                WorldBookPosition.BEFORE_CHARACTER -> beforeIssue
                WorldBookPosition.AFTER_CHARACTER -> afterIssue
                WorldBookPosition.EXAMPLES_TOP, WorldBookPosition.EXAMPLES_BOTTOM -> examplesIssue
                WorldBookPosition.AT_DEPTH, WorldBookPosition.AUTHOR_NOTE_TOP, WorldBookPosition.AUTHOR_NOTE_BOTTOM -> historyIssue
                WorldBookPosition.OUTLET -> null
            }
            val reason = when {
                !effective.isEntryEnabled(bookId, entry.id, entry.enabled) -> "已停用"
                entry.id !in activated && uniqueIds[entry.id] == 1 && entry.id in skipped -> skipped.getValue(entry.id)
                key in evaluated && uniqueIds[entry.id] == 1 && entry.id in clipped -> "超出上下文预算"
                key in evaluated && issue != null -> "已触发，$issue"
                status == WorldBookInjectionStatus.UNCONFIRMED -> "无法确认是否加入"
                key in evaluated -> "已触发，最终消息中未找到对应内容"
                entry.id in activated && uniqueIds[entry.id] == 1 -> "已触发，条目处理后正文为空"
                entry.id !in activated -> "本轮未触发"
                else -> "未加入，原因无法确认"
            }
            add(ContextPassage(titles.getValue(key), reason))
        }
        skippedPrompts.forEach { (id, reason) ->
            val prompt = prompts[id] ?: return@forEach
            add(ContextPassage("预设 · ${promptTitle(prompt)}", reason))
        }
    }

    private fun promptTitle(prompt: PromptDefinition): String = when (prompt.name) {
        "Main Prompt" -> "主提示词"
        "Post-History Instructions" -> "历史后指令"
        "Auxiliary Prompt" -> "辅助提示词"
        "Enhance Definitions" -> "补充角色设定"
        else -> prompt.name.takeIf { it.isNotBlank() } ?: "提示词"
    }
}
