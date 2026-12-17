package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.ChatSquashSettings
import java.util.regex.Pattern
import kotlinx.serialization.json.Json

/** Projects the already selected messages. Never rewrites stored chat or provider metadata. */
internal object SPresetChatSquash {
    private const val MAX_CHARS = 1024 * 1024
    private const val MAX_PATTERN = 64 * 1024
    private const val NO_TRANS = "<|no-trans|>"
    private val roles = listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.SYSTEM)

    fun matches(messages: List<PreparedMessage>, settings: ChatSquashSettings): Boolean =
        settings.enabled && messages.isNotEmpty() && (!settings.conditionalEnabled ||
            (settings.conditionalTag.isNotEmpty() && messages.any { !it.isSPresetProtected && settings.conditionalTag in it.content }))

    fun apply(
        messages: List<PreparedMessage>,
        settings: ChatSquashSettings,
        diagnostics: MutableList<CompilationDiagnostic>,
        postScript: SPresetPostScript? = null,
        expand: (String) -> String,
    ): List<PreparedMessage> {
        val post = if (settings.squashedPostScriptEnable) SPresetPostProcessor(postScript, diagnostics) else null
        if (!settings.enabled) return post?.messages(messages) ?: messages
        if (!matches(messages, settings)) return messages
        val tag = settings.conditionalTag.takeIf { settings.conditionalEnabled }
        if (settings.separateChatHistory && messages.none { it.history && !it.isSPresetProtected }) {
            if (tag == null) return messages
            return messages.map { if (it.isSPresetProtected) it else it.withContent(it.content.replace(tag, "")) }
                .takeIf { result -> result.any { it.content.isNotBlank() || it.reasoning.isNotEmpty() } } ?: messages
        }

        // Resolve macros on the generation thread. Only immutable values cross the timeout boundary.
        val affixes = mapOf(
            MessageRole.USER to Affix(expand(settings.userPrefix), expand(settings.userSuffix)),
            MessageRole.ASSISTANT to Affix(expand(settings.charPrefix), expand(settings.charSuffix)),
            MessageRole.SYSTEM to Affix(expand(settings.prefixSystem), expand(settings.suffixSystem)),
        )
        val merged = bounded(diagnostics) {
            transform(messages, settings, tag, affixes)
        } ?: return messages
        // Keep script evaluation out of regex workers. Upstream processes a single string
        // after Clewd substitutions and before optional re-splitting, once per group.
        val processed = if (post == null) merged else merged.map { message ->
            if (message.origin.stage == MERGED) message.withContent(post.text(message.content)) else message
        }
        if (!settings.reSplit) return processed
        return bounded(diagnostics) {
            processed.flatMap { if (it.origin.stage == MERGED) split(it, affixes) else listOf(it) }
        } ?: messages
    }

    private const val MERGED = "spreset-chat-squash"

    private fun bounded(
        diagnostics: MutableList<CompilationDiagnostic>,
        transform: () -> List<PreparedMessage>,
    ): List<PreparedMessage>? {
        val result = FutureRegexExecutionStrategy.execute(CharacterRegexEngine.DEFAULT_RULE_TIMEOUT_MILLIS, transform)
        val reason = when (result) {
            is RegexExecutionResult.Success -> return result.value
            RegexExecutionResult.TimedOut -> "处理超时"
            RegexExecutionResult.Rejected -> "执行器繁忙"
            is RegexExecutionResult.Failed -> (result.error.cause ?: result.error).message?.take(128) ?: "配置无效"
        }
        diagnostics += CompilationDiagnostic(
            DiagnosticSeverity.WARNING, "SPRESET_CHAT_SQUASH_SKIPPED", "聊天合并失败，沿用原消息（$reason）",
        )
        return null
    }

    private data class Affix(val prefix: String, val suffix: String)

    private val PreparedMessage.history: Boolean
        get() = origin.stage == "chat-history" || origin.stage == "depth-injection" ||
            (origin.stage == "control" && "newChatPrompt" in origin.sourceIds)

    private fun PreparedMessage.withContent(text: String): PreparedMessage = when {
        text == content -> this
        // Edited text may no longer have the old UTF-16 offsets.
        else -> copy(content = text, sources = sources.take(1))
    }

    private fun transform(
        messages: List<PreparedMessage>,
        settings: ChatSquashSettings,
        tag: String?,
        affixes: Map<MessageRole, Affix>,
    ): List<PreparedMessage> {
        val separator = settings.squashedSeparatorString.takeIf { settings.enableSquashedSeparator && it.isNotEmpty() }
        val pattern = separator?.takeIf { settings.squashedSeparatorRegex }?.let {
            require(it.length <= MAX_PATTERN) { "分隔正则过长" }
            compiledPatterns.compile(it)
        }
        val fixedRole = roles.find { it.name.equals(settings.role, ignoreCase = true) }
        var follow = messages.first().role
        val output = mutableListOf<PreparedMessage>()
        val parts = mutableListOf<PreparedMessage>()
        var remaining = MAX_CHARS
        fun flush() {
            if (parts.isEmpty()) return
            val merged = merge(parts, fixedRole ?: follow, affixes, settings.parseClewd, remaining)
            remaining -= merged.content.length
            output += merged
            parts.clear()
        }
        var inHistory = false
        for (source in messages) {
            if (source.isSPresetProtected) {
                flush()
                output += source
                continue
            }
            val message = if (tag == null) source else source.withContent(source.content.replace(tag, ""))
            if (settings.separateChatHistory) {
                if (!message.history) {
                    flush()
                    inHistory = false
                    output += message
                    continue
                }
                if (!inHistory) follow = message.role
                inHistory = true
            }
            val nativePayload = message.authorName != null || message.reasoning.isNotEmpty()
            var text = message.content
            var separate = nativePayload
            if (separator != null) {
                val match = pattern?.matcher(InterruptibleCharSequence(text))
                if (match != null && match.find()) {
                    text = text.removeRange(match.start(), match.end())
                    separate = true
                } else if (pattern == null && separator in text) {
                    text = text.replaceFirst(separator, "")
                    separate = true
                }
            }
            if (settings.parseClewd && (!separate || nativePayload) && NO_TRANS in text) {
                text = text.replaceFirst(NO_TRANS, "")
                separate = true
            }
            val role = if (!nativePayload && settings.userRoleSystem && message.role == MessageRole.SYSTEM)
                MessageRole.USER else message.role
            if (separate) {
                flush()
                follow = role
                output += message.withContent(text).copy(role = role)
            } else if (text.isNotEmpty()) {
                parts += if (role == message.role) message else message.copy(role = role)
            }
        }
        flush()
        require(output.any { it.content.isNotBlank() || it.reasoning.isNotEmpty() }) { "结果为空" }
        return output
    }

    private fun merge(
        parts: List<PreparedMessage>,
        role: MessageRole,
        affixes: Map<MessageRole, Affix>,
        parseClewd: Boolean,
        limit: Int,
    ): PreparedMessage {
        val sources = mutableListOf<ContextSource>()
        val text = buildString {
            var previous: MessageRole? = null
            for (part in parts) {
                if (previous != null && previous != part.role) append(affixes.getValue(previous).suffix)
                val start = length
                if (previous == part.role) append('\n') else append(affixes.getValue(part.role).prefix)
                require(length + part.content.length <= limit) { "合并文本超出限制" }
                sources += ContextSource(start, part.sources.firstOrNull()?.title ?: part.contextTitle())
                for (source in part.sources.drop(1)) sources += source.copy(offset = length + source.offset)
                append(part.content)
                previous = part.role
            }
            append(affixes.getValue(parts.last().role).suffix)
        }
        require(text.length <= limit) { "合并文本超出限制" }
        val result = if (parseClewd) clewd(text) else text
        require(result.isNotBlank() && result.length <= limit) { "合并结果为空或超出限制" }
        return PreparedMessage(
            role, result, PromptOrigin(MERGED, parts.flatMap { it.origin.sourceIds }),
            sources = if (result == text) sources else listOf(ContextSource(0, "预设 · 合并消息")),
        )
    }

    private fun split(message: PreparedMessage, affixes: Map<MessageRole, Affix>): List<PreparedMessage> {
        val text = message.content
        val candidates = roles.filter { affixes.getValue(it).prefix.isNotEmpty() }
        val result = mutableListOf<PreparedMessage>()
        var start = 0
        while (start < text.length) {
            val role = candidates.firstOrNull { text.startsWith(affixes.getValue(it).prefix, start) }
            requireNotNull(role) { "重新分段时找不到角色前缀" }
            start += affixes.getValue(role).prefix.length
            var end = start
            while (end < text.length && candidates.none { text.startsWith(affixes.getValue(it).prefix, end) }) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                end++
            }
            val body = text.substring(start, end).removeSuffix(affixes.getValue(role).suffix).trim()
            if (body.isNotEmpty()) {
                require(result.size < 4096) { "重新分段过多" }
                result += message.copy(role = role, content = body, sources = emptyList())
            }
            start = end
        }
        require(result.isNotEmpty()) { "重新分段结果为空" }
        return result
    }

    private val rule = Regex("""<regex(?: +order *= *([1-3]))?> *"(.+?)" *: *"(.*?)" *</regex>""")
    private val ruleTag = Regex("""<regex(?: +order *= *\d)?>.*?</regex>""")
    private val directive = Regex("""\s*<\|(.*?)\|>\s*""")
    private val initialLabel = Regex("^.+:")
    private val extraNewlines = Regex("\n{3,}")
    private val replacementToken = Regex("""\$(\$|&|[0-9]{1,2}|<\w+>)""")

    // Unlike a preset RegexDefinition these are inline JS-style substitutions, with no second macro pass.
    private fun clewd(raw: String): String {
        var text = raw
        if ("<regex" in text) {
            for (order in 1..3) {
                for (match in rule.findAll(InterruptibleCharSequence(text))) {
                    if ((match.groupValues[1].toIntOrNull() ?: 2) != order) continue
                    val replacement = Json.decodeFromString<String>("\"" + match.groupValues[3] + "\"")
                    text = replaceInline(text, match.groupValues[2], replacement)
                }
            }
            text = ruleTag.replace(InterruptibleCharSequence(text), "")
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        if ("<|" in text) {
            text = directive.replace(InterruptibleCharSequence(text)) { match ->
                when (val command = match.groupValues[1]) {
                    "curtail" -> "\n"
                    "join" -> ""
                    "space" -> " "
                    else -> if (command.startsWith('\\')) Json.decodeFromString<String>("\"$command\"") else "\n\n"
                }
            }
        }
        text = text.trim()
        if (initialLabel.containsMatchIn(InterruptibleCharSequence(text))) text = "\n\n$text"
        return extraNewlines.replace(InterruptibleCharSequence(text), "\n\n")
    }

    private fun replaceInline(text: String, expression: String, replacement: String): String {
        require(expression.length <= MAX_PATTERN && replacement.length <= MAX_PATTERN) { "内联正则过长" }
        val end = if (expression.startsWith('/')) expression.lastIndexOf('/') else -1
        val pattern = if (end > 0) expression.substring(1, end) else expression
        val flags = if (end > 0) expression.substring(end + 1) else ""
        require(flags.all { it in "gimsu" } && flags.toSet().size == flags.length) { "内联正则标记无效" }
        var options = 0
        if ('i' in flags) options = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        if ('s' in flags) options = options or Pattern.DOTALL
        if ('m' in flags) options = options or Pattern.MULTILINE
        val matcher = compiledPatterns.compile(pattern, options).matcher(InterruptibleCharSequence(text))
        return buildString {
            var start = 0
            while (matcher.find()) {
                append(text, start, matcher.start())
                var cursor = 0
                for (token in replacementToken.findAll(InterruptibleCharSequence(replacement))) {
                    append(replacement, cursor, token.range.first)
                    val key = token.groupValues[1]
                    val group = key.toIntOrNull()
                    append(when {
                        key == "$" -> "$"
                        key == "&" -> matcher.group()
                        key.startsWith('<') -> matcher.group(key.drop(1).dropLast(1)).orEmpty()
                        group != null && group in 1..matcher.groupCount() -> matcher.group(group).orEmpty()
                        else -> token.value
                    })
                    require(length <= MAX_CHARS) { "内联正则输出过长" }
                    cursor = token.range.last + 1
                }
                append(replacement, cursor, replacement.length)
                require(length <= MAX_CHARS) { "内联正则输出过长" }
                start = matcher.end()
                if ('g' !in flags) break
            }
            append(text, start, text.length)
            require(length <= MAX_CHARS) { "内联正则输出过长" }
        }
    }
}
