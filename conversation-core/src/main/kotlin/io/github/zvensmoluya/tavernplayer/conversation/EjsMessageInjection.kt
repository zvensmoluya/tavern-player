package io.github.zvensmoluya.tavernplayer.conversation

import java.util.regex.Pattern

private sealed interface Anchor {
    data class Position(val value: Int) : Anchor
    data class Target(val role: MessageRole, val index: Int) : Anchor
    data class Search(val expression: String) : Anchor
}

private data class Insertion(
    val hook: EjsWorldHook,
    val anchor: Anchor,
    val after: Boolean,
    val role: MessageRole,
    val order: Int,
)

// Match one complete argument at a time. Quoted regexes may contain spaces, commas and '='.
private val argument = Regex("""([a-z]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s,"']+))""")

private fun EjsWorldHook.parseInsertion(): Insertion? {
    if (!entry.comment.startsWith("@INJECT")) return null
    val text = entry.comment.removePrefix("@INJECT").trim().removeSurrounding("[", "]")
    val args = mutableMapOf<String, String>()
    var cursor = 0
    while (cursor < text.length) {
        if (text[cursor].isWhitespace() || text[cursor] == ',') {
            cursor++
            continue
        }
        val token = argument.matchAt(text, cursor) ?: return null
        val key = token.groupValues[1]
        val value = token.groupValues.drop(2).firstOrNull { it.isNotEmpty() } ?: return null
        if (args.put(key, value) != null) return null
        cursor = token.range.last + 1
        if (cursor < text.length && !text[cursor].isWhitespace() && text[cursor] != ',') return null
    }
    fun parseRole(value: String) = MessageRole.entries.find { it.name.lowercase() == value }
    val role = parseRole(args.remove("role") ?: "system") ?: return null
    val order = args.remove("order")?.let { it.toIntOrNull() ?: return null } ?: entry.insertionOrder
    val after = when (args.remove("at")) {
        null, "before" -> false
        "after" -> true
        else -> return null
    }
    val anchor = when {
        "pos" in args -> {
            if (after) return null
            Anchor.Position(args.remove("pos")?.toIntOrNull() ?: return null)
        }
        "target" in args -> {
            val target = parseRole(args.remove("target")!!) ?: return null
            val index = args.remove("index")?.let { it.toIntOrNull() ?: return null } ?: 1
            Anchor.Target(target, if (index == 0) 1 else index)
        }
        "regex" in args -> Anchor.Search(args.remove("regex")!!)
        else -> return null
    }
    if (args.isNotEmpty()) return null
    return Insertion(this, anchor, after, role, order)
}

/** Preserve the user + turn guidance and tool call + result as indivisible units. */
private fun PreparedMessage.isCompanion(): Boolean =
    origin.stage == TURN_GUIDANCE_STAGE ||
        (injection != null && injection.toolCalls.isEmpty() && injection.toolResults.isNotEmpty())

/** See ST-Prompt-Template docs/features_cn.md. Positions and roles refer to the original array.
 * Regex selectors can see those insertions but never the results of other regex selectors. */
internal fun injectEjsMessages(
    messages: List<PreparedMessage>,
    hooks: List<EjsWorldHook>,
    diagnostics: MutableList<CompilationDiagnostic>,
    trace: MutableList<CompilationTraceEntry>,
    prepare: (PreparedMessage) -> PreparedMessage = { it },
    render: (EjsWorldHook) -> String,
): List<PreparedMessage> {
    if (hooks.isEmpty()) return messages
    fun reject(hook: EjsWorldHook, code: String, reason: String) {
        diagnostics += if (hook.required)
            CompilationDiagnostic(DiagnosticSeverity.ERROR, "FORCED_WORLD_BOOK_EMPTY",
                "始终注入的 @INJECT 条目无法加入消息，$reason", hook.entry.id)
        else CompilationDiagnostic(DiagnosticSeverity.WARNING, code, "已跳过 @INJECT 条目，$reason", hook.entry.id)
    }
    val (searches, placements) = hooks.mapNotNull { hook ->
        hook.parseInsertion().also {
            if (it == null) reject(hook, "EJS_INVALID_INJECTION", "位置、角色或参数无效")
        }
    }.partition { it.anchor is Anchor.Search }

    fun insert(source: List<PreparedMessage>, instructions: List<Insertion>): List<PreparedMessage> {
        if (instructions.isEmpty()) return source
        val starts = source.indices.filterNot { source[it].isCompanion() }
        val byRole = starts.indices.groupBy { source[starts[it]].role }
        val slots = mutableMapOf<Int, MutableList<Pair<Insertion, PreparedMessage>>>()
        for (instruction in instructions) {
            val hook = instruction.hook
            val matched = when (val anchor = instruction.anchor) {
                is Anchor.Position -> if (anchor.value < 0) (starts.size + anchor.value).coerceAtLeast(0)
                    else (anchor.value - 1).coerceIn(0, starts.size)
                is Anchor.Target -> {
                    val candidates = byRole[anchor.role].orEmpty()
                    candidates.getOrNull(if (anchor.index < 0) candidates.size + anchor.index else anchor.index - 1)
                }
                is Anchor.Search -> {
                    val result = FutureRegexExecutionStrategy.execute(CharacterRegexEngine.DEFAULT_RULE_TIMEOUT_MILLIS) {
                        require(anchor.expression.length <= 64 * 1024)
                        val pattern = compiledPatterns.compile(anchor.expression, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
                        starts.indexOfFirst { index ->
                            val message = source[index]
                            message.injection == null && message.toolReplay == null &&
                                pattern.matcher(InterruptibleCharSequence(message.content)).find()
                        }
                    }
                    if (result !is RegexExecutionResult.Success) {
                        reject(hook, "EJS_INJECTION_REGEX_FAILED", "正则无效、超时或执行器繁忙")
                        continue
                    }
                    result.value.takeIf { it >= 0 }
                }
            }
            if (matched == null) {
                reject(hook, "EJS_INJECTION_TARGET_MISSING", "未找到目标消息")
                continue
            }
            val text = render(hook)
            if (text.isBlank()) {
                reject(hook, "EJS_INJECTION_EMPTY", "正文为空")
                continue
            }
            val slot = starts.getOrNull(if (instruction.after) matched + 1 else matched) ?: source.size
            val ids = listOf(hook.entry.id)
            val message = PreparedMessage(instruction.role, text, PromptOrigin("world-book", ids), required = hook.required)
            slots.getOrPut(slot) { mutableListOf() } += instruction to message
            trace += CompilationTraceEntry("ejs-inject", ids, "insert at $slot", instruction.role)
        }
        if (slots.isEmpty()) return source
        return buildList {
            for (slot in 0..source.size) {
                slots[slot]?.sortedWith(compareBy({ it.first.order }, { it.first.anchor !is Anchor.Position }))
                    ?.forEach { add(it.second) }
                if (slot < source.size) add(source[slot])
            }
        }
    }
    val placed = insert(insert(messages, placements), searches)
    if (placed === messages) return messages
    // Resolve newly rendered entries only, after search anchors have matched the original text.
    val originals = java.util.IdentityHashMap<PreparedMessage, Unit>()
    messages.forEach { originals[it] = Unit }
    return placed.map { if (it in originals) it else prepare(it) }
}
