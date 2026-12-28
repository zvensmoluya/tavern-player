package io.github.zvensmoluya.tavernplayer.conversation

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Only the decoded story is journaled, even if the Responses stream ends mid-string. */
internal fun Flow<GenerationEvent>.restoreToolReply(function: String): Flow<GenerationEvent> = flow {
    val reader = ContentReader()
    val plain = StringBuilder()
    val preview = StringBuilder()
    var complete: String? = null
    var receivedCall = false

    suspend fun appendStory(text: String) {
        if (text.isEmpty()) return
        val separator = if (preview.isEmpty() && plain.isNotEmpty() && !plain.endsWith('\n')) "\n" else ""
        preview.append(text)
        emit(GenerationEvent.TextDelta(separator + text))
    }

    collect { event ->
        when (event) {
            is GenerationEvent.TextDelta -> if (preview.isEmpty()) {
                if (event.replace) plain.clear()
                plain.append(event.text)
                emit(event)
            }
            is GenerationEvent.ToolArgumentDelta -> appendStory(reader.feed(event.delta))
            is GenerationEvent.ToolCalls -> {
                // Only a normal end may commit the authoritative, validated snapshot.
                val call = event.calls.singleOrNull()
                complete = if (!receivedCall && call?.name == function) {
                    val args = try { Json.parseToJsonElement(call.arguments) as? JsonObject }
                        catch (_: IllegalArgumentException) { null }
                    (args?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
                } else null
                receivedCall = true
            }
            is GenerationEvent.Finished -> {
                val toolEnd = event.reason?.lowercase() in TOOL_FINISH_REASONS
                val text = complete
                when {
                    !toolEnd && replyIssue(event.reason) != null -> emit(event)
                    !text.isNullOrEmpty() -> {
                        val delivery = if (preview.isEmpty()) "结束时提取完整正文" else "已从参数增量预览正文"
                        emit(GenerationEvent.Diagnostic("封装输出 · $delivery"))
                        // A provider may correct its argument prefix in the final snapshot.
                        if (text.startsWith(preview)) appendStory(text.substring(preview.length))
                        else {
                            val separator = if (plain.isNotEmpty() && !plain.endsWith('\n')) "\n" else ""
                            emit(GenerationEvent.TextDelta(plain.toString() + separator + text, replace = true))
                        }
                        emit(if (toolEnd) GenerationEvent.Finished("stop") else event)
                    }
                    receivedCall || preview.isNotEmpty() || toolEnd -> {
                        emit(GenerationEvent.Diagnostic("输出工具未返回完整正文，已保留收到的文字"))
                        emit(GenerationEvent.Finished("tool_calls"))
                    }
                    else -> {
                        if (plain.isNotEmpty()) emit(GenerationEvent.Diagnostic("模型直接返回正文，未使用封装输出"))
                        emit(event)
                    }
                }
            }
            else -> emit(event)
        }
    }
}

/** The output schema has exactly one string field. A different shape waits for the
 * validated snapshot. Keep only decoder state between fragments, never reparse the prefix. */
private class ContentReader {
    private val header = listOf("{", "\"content\"", ":", "\"")
    private var token = 0
    private var offset = 0
    private var ended = false
    private var escaped = false
    private var digits = 0
    private var code = 0
    private var high: Char? = null

    fun feed(fragment: String): String = buildString {
        for (ch in fragment) {
            if (ended) break
            if (token < header.size) {
                if (offset == 0 && ch.isWhitespace()) continue
                if (ch != header[token][offset++]) ended = true
                if (offset == header[token].length) { token++; offset = 0 }
                continue
            }
            val decoded = when {
                digits > 0 -> {
                    val digit = ch.digitToIntOrNull(16)
                    if (digit == null) { ended = true; break }
                    code = code * 16 + digit
                    if (--digits > 0) continue
                    code.toChar()
                }
                escaped -> {
                    escaped = false
                    when (ch) {
                        '"', '\\', '/' -> ch
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'u' -> { digits = 4; code = 0; continue }
                        else -> { ended = true; break }
                    }
                }
                ch == '\\' -> { escaped = true; continue }
                ch == '"' || ch < ' ' -> { ended = true; break }
                else -> ch
            }
            val pending = high
            when {
                pending != null && decoded.isLowSurrogate() -> { append(pending); append(decoded); high = null }
                pending != null || decoded.isLowSurrogate() -> { ended = true; break }
                decoded.isHighSurrogate() -> high = decoded
                else -> append(decoded)
            }
        }
    }
}
