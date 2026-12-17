package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.*
import java.util.regex.Pattern

internal data class EjsWorldHook(val bookId: String, val entry: WorldBookEntryDefinition, val required: Boolean)

internal class EjsWorld(
    val books: List<WorldBookDefinition>,
    val before: List<EjsWorldHook> = emptyList(),
    val after: List<EjsWorldHook> = emptyList(),
    val inject: List<EjsWorldHook> = emptyList(),
    private val rendered: Set<Pair<String, String>> = emptySet(),
) {
    fun preprocessed(bookId: String, entryId: String): Boolean = bookId to entryId in rendered
}

// Use EJS's token order so <%% and %%> stay literal even next to another tag.
private val ejsDelimiter = Pattern.compile("<%%|%%>|<%[=_#-]?|[-_]?%>")

/** Text may change during Regex/Macro projection, but neither the tags nor their programs may change. */
internal fun sameEjsCode(original: String, expanded: String): Boolean {
    val source = ejsDelimiter.matcher(original)
    val result = ejsDelimiter.matcher(expanded)
    var codeStart = -1
    var expandedStart = -1
    while (source.find()) {
        val token = source.group()
        if (!result.find() || token != result.group()) return false
        if (codeStart >= 0) {
            if (token != "%>" && token != "-%>" && token != "_%>") return false
            val length = source.start() - codeStart
            if (result.start() - expandedStart != length ||
                !original.regionMatches(codeStart, expanded, expandedStart, length)) return false
            codeStart = -1
        } else if (token.startsWith("<%") && token != "<%%") {
            codeStart = source.end()
            expandedStart = result.end()
        }
    }
    return codeStart < 0 && !result.find()
}

/** Project the current generation only. Ordinary templates still run after keyword and group selection. */
internal fun prepareEjsWorld(
    books: List<WorldBookDefinition>,
    activationOverrides: WorldBookActivationOverrides,
    forcedEntries: Map<String, Set<String>>,
    activeTemplates: Collection<NativeWorldBookReference>,
    diagnostics: MutableList<CompilationDiagnostic>,
    trace: MutableList<CompilationTraceEntry>,
    browser: Boolean,
    generationId: String = "",
    expand: (WorldBookEntryDefinition) -> String = { it.content },
    render: (String, String) -> String,
): EjsWorld {
    if (!browser) return EjsWorld(books)
    val registered = activeTemplates.associate { (it.bookId to it.entryId) to it.sourceContentSha256 }
    val rendered = mutableSetOf<Pair<String, String>>()
    val before = mutableListOf<EjsWorldHook>()
    val after = mutableListOf<EjsWorldHook>()
    val inject = mutableListOf<EjsWorldHook>()

    fun project(bookId: String, entry: WorldBookEntryDefinition): WorldBookEntryDefinition? {
        val required = entry.id in forcedEntries[bookId].orEmpty()
        if (!required && !activationOverrides.isEntryEnabled(bookId, entry.id, entry.enabled)) return entry

        fun skip(code: String, message: String): WorldBookEntryDefinition? {
            diagnostics += if (required) {
                CompilationDiagnostic(DiagnosticSeverity.ERROR, "FORCED_WORLD_BOOK_EMPTY",
                    "始终注入的条目无法生成正文，$message", entry.id)
            } else CompilationDiagnostic(DiagnosticSeverity.WARNING, code, message, entry.id)
            return null
        }

        val header = entry.content.parseEjsWorldDirectives()
        val args = header.arguments
        if (header.isInitializer(entry.comment)) {
            if (required) return skip("FORCED_WORLD_BOOK_EMPTY", "初始变量条目不能作为提示词注入")
            return null
        }
        val special = header.isSpecial(entry.comment)
        val prepend = args["@@generate_before"] == "" || entry.comment.startsWith("[GENERATE:BEFORE]")
        val append = args["@@generate_after"] == "" || entry.comment.startsWith("[GENERATE:AFTER]")
        val injection = entry.comment.startsWith("@INJECT")
        if (special && ((!prepend && !append && !injection) || (injection && (prepend || append)) ||
                "[InitialVariables]" in entry.comment || "[RENDER:" in entry.comment ||
                "@@only_preload" in args || "@@render_before" in args || "@@render_after" in args)) {
            return skip("EJS_UNSUPPORTED_WORLD_HOOK", "该条目需要尚未支持的专用执行阶段，已跳过")
        }
        val hash = entry.ejsSourceSha256()
        if (hash != null && registered[bookId to entry.id] != hash) {
            return skip("EJS_UNREGISTERED_SOURCE", "该条目的模板或条件与登记来源不符，已跳过")
        }

        val sourceId = "$bookId:" + entry.id
        fun record(decision: String) {
            trace += CompilationTraceEntry("ejs-world", listOf(bookId, entry.id), decision)
        }
        if (!required && "@@dont_activate" in args) {
            record("suppressed by @@dont_activate")
            return null
        }
        // Hooks bypass the ordinary world scan. Draw once per generation independently of re-clipping.
        if (special && !required && entry.useProbability && entry.probability < 100 &&
            MacroTransaction(seed = "$generationId\u0000$bookId\u0000" + entry.id).nextInt(100) >= entry.probability) {
            record("skipped by hook probability")
            return null
        }
        val condition = args["@@if"]
        if (!required && condition != null) {
            if (condition.isBlank() || "%>" in condition || "<%" in condition) {
                return skip("EJS_INVALID_CONDITION", "世界书条件必须是单行 JavaScript 表达式，已跳过")
            }
            when (render("$sourceId:if", "<%- !!($condition) %>")) {
                "false" -> {
                    record("excluded by @@if")
                    return null
                }
                "true" -> record("accepted by @@if")
                else -> return skip("EJS_INVALID_CONDITION", "世界书条件未返回布尔值，已跳过")
            }
        }
        // Each template already runs in its own isolated engine, including @@private entries.
        val clean = if (entry.content == header.body && "@@activate" !in args) entry else entry.copy(
            content = header.body, constant = entry.constant || "@@activate" in args,
        )
        if (special) {
            val hook = EjsWorldHook(bookId, clean, required)
            if (prepend) before += hook
            if (append) after += hook
            if (injection) inject += hook
            return null
        }
        if ("@@preprocessing" !in args && "[Preprocessing]" !in entry.comment) return clean

        val expanded = expand(clean)
        if (!sameEjsCode(clean.content, expanded)) {
            diagnostics += CompilationDiagnostic(DiagnosticSeverity.ERROR, "EJS_CODE_TRANSFORMED",
                "Regex 或 Macro 改变了 EJS 代码，不能执行动态拼接的模板", entry.id)
            return null
        }
        fun evaluate(field: String, text: String): String =
            if ("<%" in text) render("$sourceId:$field", text) else text

        // The projected text participates in keyword recursion. Never parse it again as a template.
        rendered += bookId to entry.id
        record("preprocessed before world book scan")
        return clean.copy(
            content = evaluate("body", expanded),
            keys = clean.keys.mapIndexed { index, key -> evaluate("key:$index", key) },
            secondaryKeys = clean.secondaryKeys.mapIndexed { index, key -> evaluate("secondary:$index", key) },
        )
    }
    val projected = books.map { book ->
        if (!activationOverrides.isBookEnabled(book.id) && forcedEntries[book.id].isNullOrEmpty()) book
        else book.copy(entries = book.entries.mapNotNull { project(book.id, it) })
    }
    return EjsWorld(projected, before.sortedBy { it.entry.insertionOrder }, after.sortedBy { it.entry.insertionOrder },
        inject, rendered)
}
