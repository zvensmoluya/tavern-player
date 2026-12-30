package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.NativeWorldBookReference
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.parseEjsWorldDirectives
import kotlinx.serialization.json.JsonObject

/** One history projection per captured generation and resolved history range. */
internal class ProjectedHistory(
    val messages: List<PreparedMessage>,
    val transaction: MacroTransaction,
    val diagnostics: List<CompilationDiagnostic>,
    val trace: List<CompilationTraceEntry>,
    snapshot: EjsVariableSnapshot?,
) {
    val scanHistory = messages.map { message ->
        ConversationMessage(
            id = message.origin.sourceIds.first(),
            role = message.role,
            content = message.content,
            authorName = message.authorName.orEmpty(),
        )
    }
    val ejsHistory by lazy {
        messages.map { message ->
            val state = snapshot?.messages?.get(message.origin.sourceIds.first())
            EjsHistoryMessage(message.role.name.lowercase(), message.content, state?.variables, state?.swipeId ?: 0)
        }
    }
}

/** One set of read-only inputs per compilation pass. The app caches identical requests across passes. */
internal class GenerationEjs(
    private val input: NormalGenerationInput,
    private val history: () -> List<EjsHistoryMessage>,
    books: List<WorldBookDefinition>,
    activation: WorldBookActivationOverrides,
    activeTemplates: List<NativeWorldBookReference>,
    private val diagnostics: MutableList<CompilationDiagnostic>,
    private val trace: MutableList<CompilationTraceEntry>,
) {
    private val snapshot = input.ejsSnapshot
    private val variables = snapshot?.variables ?: input.runtimeState.mvuState?.data ?: input.runtimeState.browserChatVariables
    private val local = snapshot?.localVariables ?: input.runtimeState.browserChatVariables
    var initialVariables = JsonObject(emptyMap())
    private val prefix = "\uE000inject-${input.literalNonce}-"
    private var defines = JsonObject(emptyMap())
    private var injections = emptyList<EjsInjection>()
    private val entries by lazy {
        val verified = activeTemplates.map { it.bookId to it.entryId }.toSet()
        buildList {
            for (book in books) {
                if (!activation.isBookEnabled(book.id)) continue
                val overrides = input.worldBookState.playerOverrides[book.id].orEmpty()
                for ((index, entry) in book.entries.withIndex()) {
                    if (overrides[entry.id]?.mode == WorldBookEntryMode.DISABLED) continue
                    val header = entry.content.parseEjsWorldDirectives()
                    if (header.isSpecial(entry.comment)) continue
                    add(EjsWorldInfo(
                        book.name.ifBlank { book.id }, entry.comment.ifBlank { entry.name },
                        BrowserWorldBook.uid(entry, index),
                        "<%" in header.body && (book.id to entry.id) in verified, header.body,
                    ))
                }
            }
        }
    }

    fun render(source: String, template: String, buffer: String = "", allowInjection: Boolean = false): String {
        val output = input.ejsRenderer(EjsTemplateRequest(
            source, template, variables, history(),
            localVariables = if (local === variables) JsonObject(emptyMap()) else local,
            localEqualsVariables = local === variables,
            generateType = snapshot?.generateType ?: input.runtimeState.lastGenerationType,
            characterName = input.character.promptName,
            userName = input.persona.name,
            modelId = input.modelId,
            generateBuffer = buffer,
            initialVariables = initialVariables,
            defines = defines,
            injections = if (allowInjection) injections else emptyList(),
            outletPrefix = if (allowInjection) prefix else "",
            worldInfo = entries,
        ))
        if (output.defines.isNotEmpty()) defines = JsonObject(defines + output.defines)
        if (output.injections.isNotEmpty()) {
            // Last write to a UID wins. Without an explicit UID, upstream deduplicates by key + text.
            injections = (injections + output.injections).associateBy {
                Triple(it.key, it.uid, if (it.uid.isEmpty()) it.prompt else "")
            }.values.toList()
        }
        trace += CompilationTraceEntry("ejs", listOf(source), "rendered (${output.text.length} chars)")
        return output.text
    }

    /** Only an original template can start a program. Macro and Regex values never supply code. */
    fun evaluate(source: String, original: String, expanded: String, buffer: String = "", allowInjection: Boolean = true): String {
        if ("<%" !in original) return expanded
        if (!sameEjsCode(original, expanded)) {
            diagnostics += CompilationDiagnostic(DiagnosticSeverity.ERROR, "EJS_CODE_TRANSFORMED",
                "模板代码不完整，或已被 Regex、Macro 改写，无法执行", source)
            return ""
        }
        return render(source, expanded, buffer, allowInjection)
    }

    /** Resolve lore outlets in activation order, before later entries can change them. */
    fun worldEntry(source: String, original: String, expanded: String, literal: (String) -> String): WorldBookPreparedText {
        val output = resolve(evaluate(source, original, expanded))
        return WorldBookPreparedText(output, literal(output), recursionText = expanded)
    }

    /** Resolve forward references only inside this generation. Bound both nesting and expansion. */
    fun resolve(text: String): String {
        if (prefix !in text) return text
        val values = injections.groupBy { it.key }.mapValues { (_, group) ->
            group.sortedBy { it.order }.joinToString("\n") { it.prompt }
        }
        var current = text
        repeat(8) {
            val result = StringBuilder()
            var from = 0
            while (true) {
                val start = current.indexOf(prefix, from)
                if (start < 0) break
                val end = current.indexOf('\uE001', start + prefix.length)
                if (end < 0) return invalidOutlet()
                val value = values[current.substring(start + prefix.length, end)].orEmpty()
                if (result.length + (start - from) + value.length > 1_048_576) return invalidOutlet()
                result.append(current, from, start).append(value)
                from = end + 1
            }
            if (result.length + (current.length - from) > 1_048_576) return invalidOutlet()
            current = result.append(current, from, current.length).toString()
            if (prefix !in current) return current
        }
        return invalidOutlet()
    }

    private fun invalidOutlet(): String {
        diagnostics += CompilationDiagnostic(DiagnosticSeverity.ERROR, "EJS_INVALID_OUTLET",
            "提示词引用有循环、内容损坏或展开超出限制")
        return ""
    }
}
