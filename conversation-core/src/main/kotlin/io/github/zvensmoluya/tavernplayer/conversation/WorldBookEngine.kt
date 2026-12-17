package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.ContentRole
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import io.github.zvensmoluya.tavernplayer.content.WorldBookSecondaryLogic
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** A prepared entry is budgeted by its final text; promptText can defer literal insertion. */
data class WorldBookPreparedText(
    val content: String,
    val promptText: String = content,
    val recursionText: String = content,
    val onAccepted: (() -> Unit)? = null,
)

data class WorldBookCharacterScan(
    val description: String = "",
    val personality: String = "",
    val depthPrompt: String = "",
    val scenario: String = "",
    val creatorNotes: String = "",
) {
    fun forEntry(entry: WorldBookEntryDefinition): List<String> = buildList {
        if (entry.matchCharacterDescription) add(description)
        if (entry.matchCharacterPersonality) add(personality)
        if (entry.matchCharacterDepthPrompt) add(depthPrompt)
        if (entry.matchScenario) add(scenario)
        if (entry.matchCreatorNotes) add(creatorNotes)
    }
}

data class WorldBookInjection(
    val position: WorldBookPosition,
    val depth: Int,
    val role: MessageRole,
    val outletName: String = "",
    val content: String,
    val entryIds: List<String>,
    val literal: Boolean = false,
    val required: Boolean = false,
)

data class WorldBookEntryText(val bookId: String, val entryId: String, val content: String)

data class WorldBookActivationResult(
    val injections: List<WorldBookInjection>,
    val activatedEntryIds: List<String>,
    val runtimeState: Map<String, WorldBookEntryRuntimeState>,
    val diagnostics: List<CompilationDiagnostic>,
    val trace: List<CompilationTraceEntry>,
    val usedBudgetTokens: Int,
    val budgetTokens: Int?,
    val entryTexts: List<WorldBookEntryText> = emptyList(),
)

class WorldBookEngine(
    private val macroEngine: MacroEngine = MacroEngine(),
    private val regexEngine: CharacterRegexEngine = CharacterRegexEngine(macroEngine),
    private val tokenAccounting: DefaultTokenAccounting = DefaultTokenAccounting(),
    private val keyRegexExecutionStrategy: RegexExecutionStrategy = KEY_REGEX_EXECUTION,
) {
    fun activate(
        books: List<WorldBookDefinition>,
        characterScan: WorldBookCharacterScan = WorldBookCharacterScan(),
        additionalScanText: String = "",
        projectedHistory: List<ConversationMessage>,
        regexRules: List<io.github.zvensmoluya.tavernplayer.content.RegexDefinition>,
        macroContext: MacroContext,
        transaction: MacroTransaction,
        previousState: Map<String, WorldBookEntryRuntimeState>,
        activationOverrides: WorldBookActivationOverrides = WorldBookActivationOverrides(),
        forcedBooks: Set<String> = emptySet(),
        forcedEntries: Map<String, Set<String>> = emptyMap(),
        turnIndex: Int,
        inputBudgetTokens: Int?,
        messageCount: Int = projectedHistory.size,
        literalEntryIds: Set<String> = emptySet(),
        prepareEntry: (String, WorldBookEntryDefinition, MacroTransaction) -> WorldBookPreparedText? = { _, _, _ -> null },
    ): WorldBookActivationResult {
        if (books.isEmpty()) {
            return WorldBookActivationResult(emptyList(), emptyList(), previousState, emptyList(), emptyList(), 0, 0)
        }
        val diagnostics = mutableListOf<CompilationDiagnostic>()
        val trace = mutableListOf<CompilationTraceEntry>()
        val states = previousState.mapValues { (_, state) -> state.advance() }.toMutableMap()
        val globalBudget = inputBudgetTokens?.let { (it.toLong() * DEFAULT_BUDGET_PERCENT / 100).coerceAtLeast(0).toInt() }
        // Unknown context has no percentage-derived cap; explicit book budgets still apply.
        val accountingBudget = globalBudget ?: Int.MAX_VALUE
        var remainingGlobal = accountingBudget
        val activated = mutableListOf<WorldBookEntryDefinition>()

        val preparedContent = java.util.IdentityHashMap<WorldBookEntryDefinition, String>()
        val sourceBooks = java.util.IdentityHashMap<WorldBookEntryDefinition, String>()
        books.forEach { book ->
            activationOverrides.books[book.id]?.let { enabled ->
                trace += CompilationTraceEntry(
                    stage = "world-book-activation-override",
                    sourceIds = listOf(book.id),
                    decision = "book ${if (enabled) "enabled" else "disabled"} by conversation override",
                )
            }
            if (!activationOverrides.isBookEnabled(book.id) && forcedEntries[book.id].isNullOrEmpty()) {
                return@forEach
            }
            val bookBudget = (book.tokenBudget ?: remainingGlobal).coerceAtMost(remainingGlobal).coerceAtLeast(0)
            var remainingBook = bookBudget
            var budgetOverflowed = false
            activateBook(
                book,
                characterScan,
                additionalScanText,
                projectedHistory,
                states,
                messageCount,
                transaction,
                diagnostics,
                trace,
                activationOverrides,
                forcedBooks,
                forcedEntries[book.id].orEmpty(),
                hasBudgetOverflowed = { budgetOverflowed },
            ) { originalEntry ->
                val preparationTransaction = transaction.fork()
                val prepared = prepareEntry(book.id, originalEntry, preparationTransaction)
                val content = prepared?.content ?: if (originalEntry.id in literalEntryIds) originalEntry.content else {
                    macroEngine.evaluate(originalEntry.content, macroContext, preparationTransaction).also {
                        diagnostics += it.diagnostics
                    }.text
                }
                val entry = originalEntry.copy(content = content)
                sourceBooks[entry] = book.id
                val cost = estimateTokens(entry.content, macroContext.modelId)
                val required = entry.id in forcedEntries[book.id].orEmpty()
                if (required || entry.ignoreBudget || cost <= remainingBook) {
                    prepared?.onAccepted?.invoke()
                    transaction.commitFrom(preparationTransaction)
                    if (prepared != null) {
                        preparedContent[entry] = prepared.promptText
                    }
                    activated += entry
                    remainingBook -= cost
                    remainingGlobal -= cost
                    val stateKey = runtimeStateKey(book.id, entry.id)
                    val old = states[stateKey] ?: WorldBookEntryRuntimeState()
                    states[stateKey] = if (old.stickyRemaining > 0) {
                        old.copy(lastActivatedTurn = turnIndex)
                    } else {
                        old.copy(
                            stickyRemaining = if (entry.sticky > 0) entry.sticky + 1 else 0,
                            cooldownRemaining = entry.cooldown + if (entry.sticky > 0 || entry.cooldown == 0) 0 else 1,
                            lastActivatedTurn = turnIndex,
                        )
                    }
                    trace += CompilationTraceEntry(
                        stage = "world-book",
                        sourceIds = listOf(entry.id),
                        decision = "activated cost=$cost remaining=$remainingGlobal" +
                            if (entry.ignoreBudget) "; world-book budget bypassed by source entry" else "",
                    )
                    prepared?.recursionText ?: content
                } else {
                    budgetOverflowed = true
                    trace += CompilationTraceEntry(
                        stage = "world-book",
                        sourceIds = listOf(entry.id),
                        decision = "dropped by world-book budget cost=$cost remaining=$remainingBook",
                    )
                    null
                }
            }
        }

        val evaluated = activated.mapNotNull { entry ->
            if (entry in preparedContent) return@mapNotNull preparedContent.getValue(entry).takeIf(String::isNotBlank)?.let { entry to it }
            if (entry.id in literalEntryIds) return@mapNotNull entry to entry.content
            val regexed = regexEngine.apply(
                text = entry.content,
                rules = regexRules,
                placement = RegexPlacement.WORLD_INFO,
                projection = RegexProjection.PROMPT,
                depth = entry.depth,
                context = macroContext,
                transaction = transaction,
            )
            diagnostics += regexed.diagnostics
            regexed.text.takeIf(String::isNotBlank)?.let { entry to it }
        }
        fun required(entry: WorldBookEntryDefinition): Boolean = entry.id in forcedEntries[sourceBooks[entry]].orEmpty()
        activated.filter(::required).filter { target -> evaluated.none { it.first === target && it.second.isNotBlank() } }.forEach { entry ->
            diagnostics += CompilationDiagnostic(DiagnosticSeverity.ERROR, "FORCED_WORLD_BOOK_EMPTY",
                "“${entry.comment.ifBlank { entry.name }.ifBlank { "世界书内容" }}”设为始终注入，但处理后没有正文；请恢复内容或修改使用方式", entry.id)
        }
        val injections = evaluated
            .groupBy { (entry, _) -> InjectionKey(entry.position, entry.depth, entry.role, entry.outletName, entry.id in literalEntryIds, required(entry)) }
            .map { (key, values) ->
                WorldBookInjection(
                    position = key.position,
                    depth = key.depth,
                    role = key.role.toMessageRole(),
                    outletName = key.outletName,
                    content = values.sortedBy { it.first.insertionOrder }.joinToString("\n") { it.second },
                    entryIds = values.map { it.first.id },
                    literal = key.literal,
                    required = key.required,
                )
            }

        return WorldBookActivationResult(
            injections = injections,
            activatedEntryIds = activated.map { it.id },
            runtimeState = states,
            diagnostics = diagnostics.distinctBy { it.code to it.sourceId },
            trace = trace,
            usedBudgetTokens = accountingBudget - remainingGlobal,
            budgetTokens = globalBudget,
            entryTexts = evaluated.map { (entry, text) -> WorldBookEntryText(sourceBooks.getValue(entry), entry.id, text) },
        )
    }

    private fun activateBook(
        book: WorldBookDefinition,
        characterScan: WorldBookCharacterScan,
        additionalScanText: String,
        projectedHistory: List<ConversationMessage>,
        states: Map<String, WorldBookEntryRuntimeState>,
        messageCount: Int,
        transaction: MacroTransaction,
        diagnostics: MutableList<CompilationDiagnostic>,
        trace: MutableList<CompilationTraceEntry>,
        activationOverrides: WorldBookActivationOverrides,
        forcedBooks: Set<String>,
        forcedEntries: Set<String>,
        hasBudgetOverflowed: () -> Boolean,
        acceptEntry: (WorldBookEntryDefinition) -> String?,
    ) {
        val result = linkedMapOf<String, WorldBookEntryDefinition>()
        val failedProbability = mutableSetOf<String>()
        // Sticky membership is captured before this generation installs new timed effects.
        val stickyIds = book.entries.filter { (states[runtimeStateKey(book.id, it.id)]?.stickyRemaining ?: 0) > 0 }
            .mapTo(mutableSetOf()) { it.id }
        val scores = mutableMapOf<String, Int>()
        var recursiveScan = ""
        var recursion = 0
        while (true) {
            val newlyActivated = book.entries.filter { entry ->
                if (entry.id in result || entry.id in failedProbability) return@filter false
                val entryOverride = activationOverrides.entries[book.id]?.get(entry.id)
                if (recursion == 0 && entryOverride != null) {
                    trace += CompilationTraceEntry(
                        stage = "world-book-activation-override",
                        sourceIds = listOf(book.id, entry.id),
                        decision = "entry ${if (entryOverride) "enabled" else "disabled"} by conversation override",
                    )
                }
                // 手动“始终注入”本身就启用这项内容，作者默认停用也不能拦截。
                if (entry.id in forcedEntries) return@filter true
                if (!activationOverrides.isEntryEnabled(book.id, entry.id, entry.enabled)) {
                    if (recursion == 0 && entryOverride == null) {
                        trace += CompilationTraceEntry(
                            stage = "world-book",
                            sourceIds = listOf(book.id, entry.id),
                            decision = "entry disabled by character snapshot",
                        )
                    }
                    return@filter false
                }
                val stateKey = runtimeStateKey(book.id, entry.id)
                val state = states[stateKey] ?: WorldBookEntryRuntimeState()
                if (messageCount < entry.delay) {
                    trace += trace(entry, "delay: message count=$messageCount required=${entry.delay}")
                    return@filter false
                }
                if (entry.id in stickyIds) return@filter true
                if (state.cooldownRemaining > 0) {
                    trace += trace(entry, "cooldown=${state.cooldownRemaining}")
                    return@filter false
                }
                if (entry.delayUntilRecursion && recursion == 0) return@filter false
                if (entry.excludeRecursion && recursion > 0) return@filter false
                val scanDepth = (entry.scanDepth ?: book.scanDepth ?: DEFAULT_SCAN_DEPTH).coerceAtLeast(0)
                val historyText = projectedHistory.takeLast(scanDepth).joinToString("\n") { it.content }
                val scan = (if (scanDepth == 0) emptyList() else characterScan.forEntry(entry) +
                    listOf(historyText, additionalScanText, recursiveScan))
                    .filter(String::isNotBlank)
                    .joinToString("\n")
                // 「必定生效」：该书已启用条目按常开处理。除关键字与概率外的规则照常应用。
                val forced = book.id in forcedBooks
                val matched = entry.constant || forced || matches(entry, scan, diagnostics)
                if (!matched) return@filter false
                scores[entry.id] = matchScore(entry, scan, diagnostics)
                true
            }
            val ordered = newlyActivated.sortedWith(
                compareByDescending<WorldBookEntryDefinition> { it.id in stickyIds }
                    .thenByDescending { it.priority ?: it.insertionOrder },
            )
            val required = ordered.filter { it.id in forcedEntries }
            val requiredGroups = required.flatMap { it.group.split(GROUP_SEPARATOR).map(String::trim).filter(String::isNotEmpty) }.toSet()
            val automatic = ordered.filter { entry ->
                entry.id !in forcedEntries && entry.group.split(GROUP_SEPARATOR).map(String::trim).none { it in requiredGroups }
            }
            val grouped = required + selectGroups(BookActivationCandidates(automatic, scores), stickyIds, result.values, transaction, trace)
            val recursiveTexts = mutableListOf<String>()
            grouped.forEach { entry ->
                if (hasBudgetOverflowed() && !entry.ignoreBudget && entry.id !in forcedEntries) {
                    trace += trace(entry, "dropped after world-book budget overflow")
                    return@forEach
                }
                // 「必定生效」跳过概率；其余条目照常判定。
                if (entry.id !in forcedEntries && entry.id !in stickyIds && book.id !in forcedBooks && entry.useProbability && entry.probability < 100 &&
                    transaction.nextInt(100) >= entry.probability) {
                    failedProbability += entry.id
                    trace += trace(entry, "failed probability=${entry.probability}; not rerolled in this generation")
                    return@forEach
                }
                val recursiveText = acceptEntry(entry) ?: return@forEach
                result[entry.id] = entry
                if (!entry.preventRecursion) recursiveTexts += recursiveText
            }
            if (hasBudgetOverflowed() || book.recursiveScanning != true) break
            val recursiveContent = recursiveTexts.joinToString("\n")
            if (recursiveContent.isBlank()) break
            recursiveScan += "\n$recursiveContent"
            recursion++
            if (recursion >= book.entries.size.coerceAtLeast(1)) {
                diagnostics += warning("WORLD_BOOK_RECURSION_LIMIT", "World Book“${book.name}”递归达到条目数量上限", book.id)
                break
            }
        }
    }

    private fun matches(
        entry: WorldBookEntryDefinition,
        scan: String,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): Boolean {
        if (entry.keys.isEmpty()) return false
        val primary = entry.keys.map { key -> keyMatches(key, scan, entry, diagnostics) }
        if (primary.none { it }) return false
        if (!entry.selective || entry.secondaryKeys.isEmpty()) return true
        val secondary = entry.secondaryKeys.map { key -> keyMatches(key, scan, entry, diagnostics) }
        return when (entry.effectiveSecondaryLogic) {
            WorldBookSecondaryLogic.AND_ANY -> secondary.any { it }
            WorldBookSecondaryLogic.AND_ALL -> secondary.all { it }
            WorldBookSecondaryLogic.NOT_ANY -> secondary.none { it }
            WorldBookSecondaryLogic.NOT_ALL -> !secondary.all { it }
        }
    }

    private fun matchScore(
        entry: WorldBookEntryDefinition,
        scan: String,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): Int {
        if (entry.keys.isEmpty()) return 0
        val primary = entry.keys.count { key -> keyMatches(key, scan, entry, diagnostics) }
        if (entry.secondaryKeys.isEmpty()) return primary
        val secondary = entry.secondaryKeys.count { key -> keyMatches(key, scan, entry, diagnostics) }
        return when (entry.effectiveSecondaryLogic) {
            WorldBookSecondaryLogic.AND_ANY -> primary + secondary
            WorldBookSecondaryLogic.AND_ALL -> if (secondary == entry.secondaryKeys.size) primary + secondary else primary
            WorldBookSecondaryLogic.NOT_ANY,
            WorldBookSecondaryLogic.NOT_ALL,
            -> primary
        }
    }

    private fun keyMatches(
        key: String,
        scan: String,
        entry: WorldBookEntryDefinition,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): Boolean {
        if (key.isEmpty()) return false
        val literal = key.parseJavascriptRegexLiteral()
        if (entry.useRegex || literal != null) {
            return try {
                val unsupported = literal?.flags.orEmpty().filterNot { it in "gimsu" }
                if (unsupported.isNotEmpty()) {
                    diagnostics += warning(
                        "UNSUPPORTED_WORLD_BOOK_REGEX_FLAGS",
                        "World Book key Regex flags“$unsupported”无法等价执行，已跳过",
                        entry.id,
                    )
                    return false
                }
                if (literal?.flags?.toSet()?.size != literal?.flags?.length) {
                    diagnostics += warning(
                        "INVALID_WORLD_BOOK_REGEX_FLAGS",
                        "World Book key Regex flags 含重复值，已跳过",
                        entry.id,
                    )
                    return false
                }
                var flags = 0
                if (literal != null) {
                    if ('i' in literal.flags) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                    if ('m' in literal.flags) flags = flags or Pattern.MULTILINE
                    if ('s' in literal.flags) flags = flags or Pattern.DOTALL
                    // Do not map JS /u to UNICODE_CHARACTER_CLASS: JS keeps \w and \d ASCII-only.
                } else if (entry.caseSensitive != true) {
                    flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                }
                matchesPatternWithinBudget(compiledPatterns.compile(literal?.source ?: key, flags), scan, entry, diagnostics)
            } catch (error: PatternSyntaxException) {
                diagnostics += warning("INVALID_WORLD_BOOK_REGEX", "World Book key Regex 无法编译：${error.description}", entry.id)
                false
            }
        }
        val ignoreCase = entry.caseSensitive != true
        if (entry.matchWholeWords == true) {
            val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
            return compiledPatterns.compile("(?<![\\p{L}\\p{N}_])${Pattern.quote(key)}(?![\\p{L}\\p{N}_])", flags)
                .matcher(scan)
                .find()
        }
        return scan.contains(key, ignoreCase = ignoreCase)
    }

    private fun selectGroups(
        candidates: BookActivationCandidates,
        stickyIds: Set<String>,
        activated: Collection<WorldBookEntryDefinition>,
        transaction: MacroTransaction,
        trace: MutableList<CompilationTraceEntry>,
    ): List<WorldBookEntryDefinition> {
        val entries = candidates.entries
        val grouped = linkedMapOf<String, MutableList<WorldBookEntryDefinition>>()
        entries.filter { it.group.isNotBlank() }.forEach { entry ->
            entry.group.split(GROUP_SEPARATOR).map(String::trim).filter(String::isNotEmpty).forEach { group ->
                grouped.getOrPut(group) { mutableListOf() } += entry
            }
        }
        val remaining = entries.toMutableSet()
        grouped.forEach { (groupName, original) ->
            var group = original.filter { it in remaining }
            val sticky = group.filter { it.id in stickyIds }
            if (sticky.isNotEmpty()) {
                group.filterNot { it in sticky }.forEach { loser ->
                    remaining -= loser
                    trace += groupTrace(loser, groupName, "lost to sticky entry")
                }
                return@forEach
            }
            if (activated.any { groupName in it.group.split(GROUP_SEPARATOR).map(String::trim) }) {
                group.forEach { loser ->
                    remaining -= loser
                    trace += groupTrace(loser, groupName, "group already activated in an earlier scan")
                }
                return@forEach
            }
            if (group.size <= 1) return@forEach
            if (group.any(WorldBookEntryDefinition::useGroupScoring)) {
                val maxScore = group.maxOf { candidates.scores[it.id] ?: 0 }
                group.filter { it.useGroupScoring && (candidates.scores[it.id] ?: 0) < maxScore }.forEach { loser ->
                    remaining -= loser
                    trace += groupTrace(loser, groupName, "lost group score=${candidates.scores[loser.id] ?: 0} max=$maxScore")
                }
                group = group.filter { it in remaining }
                if (group.size <= 1) return@forEach
            }
            val overrideWinner = group.filter(WorldBookEntryDefinition::groupOverride)
                .maxByOrNull { it.priority ?: it.insertionOrder }
            val winner = overrideWinner ?: run {
                val total = group.sumOf { it.groupWeight.coerceAtLeast(0) }
                if (total <= 0) group.firstOrNull() else {
                    var ticket = transaction.nextInt(total)
                    group.firstOrNull { entry ->
                        ticket -= entry.groupWeight.coerceAtLeast(0)
                        ticket < 0
                    }
                }
            }
            group.filterNot { it == winner }.forEach { loser ->
                remaining -= loser
                trace += groupTrace(loser, groupName, "lost inclusion group")
            }
            winner?.let { trace += groupTrace(it, groupName, if (overrideWinner != null) "won group override" else "won weighted group") }
        }
        return entries.filter { it in remaining }
    }

    private fun groupTrace(entry: WorldBookEntryDefinition, group: String, decision: String) = CompilationTraceEntry(
        stage = "world-book-group",
        sourceIds = listOf(entry.id),
        decision = "group=$group $decision",
    )

    private fun WorldBookEntryRuntimeState.advance(): WorldBookEntryRuntimeState = when {
        stickyRemaining > 0 -> copy(stickyRemaining = stickyRemaining - 1)
        cooldownRemaining > 0 -> copy(cooldownRemaining = cooldownRemaining - 1)
        else -> this
    }

    private fun estimateTokens(text: String, modelId: String): Int = tokenAccounting.countText(text, modelId).tokens

    private fun matchesPatternWithinBudget(
        pattern: Pattern,
        scan: String,
        entry: WorldBookEntryDefinition,
        diagnostics: MutableList<CompilationDiagnostic>,
    ): Boolean {
        return when (val result = keyRegexExecutionStrategy.execute(REGEX_TIMEOUT_MILLIS) {
            pattern.matcher(InterruptibleCharSequence(scan)).find()
        }) {
            is RegexExecutionResult.Success -> result.value
            RegexExecutionResult.Rejected -> {
                diagnostics += warning("WORLD_BOOK_REGEX_EXECUTOR_SATURATED", "World Book Regex 执行器繁忙，已跳过", entry.id)
                false
            }
            RegexExecutionResult.TimedOut -> {
                diagnostics += warning("WORLD_BOOK_REGEX_TIMEOUT", "World Book key Regex 超时，已跳过", entry.id)
                false
            }
            is RegexExecutionResult.Failed -> {
                diagnostics += warning("WORLD_BOOK_REGEX_EXECUTION_FAILED",
                    "World Book key Regex 执行失败：${result.error.cause?.message ?: result.error.message}", entry.id)
                false
            }
        }
    }

    private fun runtimeStateKey(bookId: String, entryId: String): String = "$bookId:$entryId"

    private fun trace(entry: WorldBookEntryDefinition, decision: String) = CompilationTraceEntry(
        stage = "world-book",
        sourceIds = listOf(entry.id),
        decision = decision,
    )

    private fun warning(code: String, message: String, sourceId: String? = null) = CompilationDiagnostic(
        DiagnosticSeverity.WARNING,
        code,
        message,
        sourceId,
    )

    companion object {
        private const val DEFAULT_SCAN_DEPTH = 2
        private const val DEFAULT_BUDGET_PERCENT = 25
        private const val REGEX_TIMEOUT_MILLIS = 250L
        private val REGEX_THREAD_COUNTER = AtomicInteger()
        private val REGEX_EXECUTOR = ThreadPoolExecutor(
            0,
            2,
            30,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadFactory { runnable ->
                Thread(runnable, "tavern-world-regex-${REGEX_THREAD_COUNTER.incrementAndGet()}").apply { isDaemon = true }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
        private val GROUP_SEPARATOR = Regex(",\\s*")
        private val KEY_REGEX_EXECUTION = object : RegexExecutionStrategy {
            override fun <T> execute(timeoutMillis: Long, block: () -> T): RegexExecutionResult<T> {
                val future = try {
                    REGEX_EXECUTOR.submit<T>(block)
                } catch (_: Exception) {
                    return RegexExecutionResult.Rejected
                }
                return try {
                    RegexExecutionResult.Success(future.get(timeoutMillis, TimeUnit.MILLISECONDS))
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    RegexExecutionResult.TimedOut
                } catch (error: Exception) {
                    RegexExecutionResult.Failed(error)
                }
            }
        }
    }

    private data class InjectionKey(
        val position: WorldBookPosition,
        val depth: Int,
        val role: ContentRole,
        val outletName: String,
        val literal: Boolean,
        val required: Boolean,
    )

    private data class BookActivationCandidates(
        val entries: List<WorldBookEntryDefinition>,
        val scores: Map<String, Int>,
    )

}

private data class JavascriptRegexLiteral(val source: String, val flags: String)

private fun String.parseJavascriptRegexLiteral(): JavascriptRegexLiteral? {
    if (!startsWith('/')) return null
    var closing = -1
    for (index in lastIndex downTo 1) {
        if (this[index] != '/') continue
        var escapes = 0
        var cursor = index - 1
        while (cursor >= 0 && this[cursor] == '\\') {
            escapes++
            cursor--
        }
        if (escapes % 2 == 0) {
            closing = index
            break
        }
    }
    return closing.takeIf { it > 0 }?.let { JavascriptRegexLiteral(substring(1, it), substring(it + 1)) }
}
