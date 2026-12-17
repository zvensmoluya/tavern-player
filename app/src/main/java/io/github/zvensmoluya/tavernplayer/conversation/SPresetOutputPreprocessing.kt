package io.github.zvensmoluya.tavernplayer.conversation

import com.dokar.quickjs.QuickJs
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

private const val MAX_TEXT = SPresetJs.MAX_INPUT
internal val TOOL_FINISH_REASONS = setOf("tool_calls", "function_call", "tool_use", "requires_action")

/** Only complete calls supplied by the gateway may enter the formatter. No tool is executed. */
internal fun Flow<GenerationEvent>.preprocessSPresetOutput(
    settings: SPresetScriptSettings,
    source: String = "",
    model: String = "",
): Flow<GenerationEvent> {
    if (!settings.enabled) return this
    return flow {
        val session = if (settings.consumeToolCalls && settings.script.isBlank()) null else OutputSession(settings.script)
        val raw = StringBuilder()
        val calls = mutableListOf<GeneratedToolCall>()
        var callSize = 0L
        var invalidCalls = false
        var failed = false
        var finished = false

        suspend fun transform(chunk: String, final: Boolean) = session?.push(chunk, final) ?: chunk

        suspend fun push(chunk: String, final: Boolean) {
            val overflow = chunk.length > MAX_TEXT - raw.length
            if (!overflow) raw.append(chunk)
            val delta = if (overflow) null else tryOutput { transform(chunk, final) }
            if (delta == null) {
                failed = true
                emit(GenerationEvent.TextDelta(raw.toString(), replace = true))
                if (overflow) emit(GenerationEvent.TextDelta(chunk))
                emit(GenerationEvent.Diagnostic("SPreset 输出预处理失败或超过限制，已恢复模型原文"))
            } else if (delta.isNotEmpty()) {
                emit(GenerationEvent.TextDelta(delta))
            }
        }

        suspend fun finishTools(end: GenerationEvent.Finished?) {
            val toolEnd = end?.reason?.lowercase() in TOOL_FINISH_REASONS
            val normalEnd = replyIssue(end?.reason) == null
            val converted = if (failed || invalidCalls || calls.isEmpty() || !settings.consumeToolCalls ||
                (!toolEnd && !normalEnd)
            ) null else tryOutput {
                val text = formatCalls(calls, settings.toolCallFormatter, source, model)
                require(text.isNotEmpty())
                val addition = if (raw.isEmpty() || raw.endsWith('\n')) text else "\n$text"
                require(addition.length <= MAX_TEXT - raw.length)
                // Commit only after final succeeds. On failure neither raw arguments nor a half
                // processed tool chunk may be exposed to the journal.
                transform(addition, false) + transform("", true)
            }
            if (converted != null) {
                if (converted.isNotEmpty()) emit(GenerationEvent.TextDelta(converted))
                emit(if (toolEnd) GenerationEvent.Finished("stop") else checkNotNull(end))
            } else {
                if (!failed && raw.isNotEmpty()) emit(GenerationEvent.TextDelta(raw.toString(), replace = true))
                emit(GenerationEvent.Diagnostic("工具调用未能完整转为正文，已保留模型原文，未执行工具"))
                if (end != null) emit(if (normalEnd) GenerationEvent.Finished("tool_calls") else end)
            }
        }

        try {
            this@preprocessSPresetOutput.catch { error ->
                // A broken transport may leave text in hold. Recover raw without swallowing the error.
                // Cancellation instead keeps only text that was already published.
                if (error !is CancellationException && !failed && !finished && raw.isNotEmpty()) {
                    failed = true
                    emit(GenerationEvent.TextDelta(raw.toString(), replace = true))
                }
                throw error
            }.collect { event ->
                when {
                    event is GenerationEvent.ToolCalls -> {
                        if (event.calls.isEmpty()) invalidCalls = true
                        for (call in event.calls) {
                            callSize += call.arguments.length.toLong() + call.id.length + call.name.length + call.signature.length
                            if (callSize > MAX_TEXT || calls.size >= 4096 || call.name.isBlank() || call.id.isBlank()) {
                                invalidCalls = true
                                break
                            }
                            calls += call
                        }
                    }
                    finished -> if (event !is GenerationEvent.Finished) emit(event)
                    event is GenerationEvent.Finished -> {
                        finished = true
                        if (calls.isNotEmpty() || invalidCalls || event.reason?.lowercase() in TOOL_FINISH_REASONS) {
                            finishTools(event)
                        } else {
                            if (!failed) push("", final = true)
                            emit(event)
                        }
                    }
                    failed -> emit(event)
                    event is GenerationEvent.TextDelta -> {
                        if (event.text.isNotEmpty()) push(event.text, final = false)
                    }
                    else -> emit(event)
                }
            }
            if (!finished) {
                if (calls.isNotEmpty() || invalidCalls) finishTools(null)
                else if (!failed) push("", final = true)
            }
        } finally {
            session?.close()
        }
    }
}

private suspend fun tryOutput(operation: suspend () -> String): String? = try {
    operation()
} catch (cancelled: CancellationException) {
    if (cancelled !is TimeoutCancellationException) throw cancelled
    currentCoroutineContext().ensureActive()
    null
} catch (_: Exception) {
    // Script errors may contain private text. Only emit a stable diagnostic.
    null
}

private suspend fun formatCalls(
    calls: List<GeneratedToolCall>,
    formatter: SPresetScriptSettings?,
    source: String,
    model: String,
): String {
    require(calls.map { it.id }.toSet().size == calls.size)
    val input = buildJsonObject {
        putJsonArray("calls") {
            for (call in calls) addJsonObject {
                put("id", call.id)
                put("name", call.name)
                put("arguments", call.arguments)
                put("signature", call.signature)
            }
        }
        put("provider", spresetProvider(source, model))
        put("stream", true)
        put("final", true)
        put("channel", "main")
    }
    val script = formatter?.takeIf { it.enabled }?.script ?: "({defaultText}) => defaultText"
    return SPresetJs.run(script, input, """
        const fields = new Set(['content', 'text', 'output', 'answer', 'message', 'response']);
        input.defaultText = input.calls.map(call => {
            const arg = JSON.parse(call.arguments);
            if (!arg || typeof arg !== 'object' || Array.isArray(arg)) throw new TypeError();
            call.arguments = arg;
            const keys = Object.keys(arg);
            const key = keys[0];
            if (keys.length === 1 && typeof arg[key] === 'string') return arg[key];
            return JSON.stringify(keys.length === 1 && fields.has(key) ? arg[key] : arg);
        }).join('\n');
        const formatted = await fn(input);
        if (typeof formatted === 'string') return formatted;
        if (!formatted || typeof formatted !== 'object' || Array.isArray(formatted)) throw new TypeError();
        const key = ['output', 'text', 'content'].find(k => Object.prototype.hasOwnProperty.call(formatted, k));
        if (!key || formatted[key] === undefined) throw new TypeError();
        return String(formatted[key] ?? '');
    """.trimIndent()).jsonPrimitive.content
}

/** Keep closures and state in one isolated engine. Cross the JNI boundary only with deltas. */
private class OutputSession(private val script: String) {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "spreset-output") }.asCoroutineDispatcher()
    private var engine: QuickJs? = null
    private var elapsedNanos = 0L

    suspend fun push(chunk: String, final: Boolean): String = withContext(dispatcher) {
        // Charge only active processing, never the time spent waiting for a provider.
        check(elapsedNanos < 10_000_000_000L)
        val start = System.nanoTime()
        val js = engine ?: SPresetJs.create(dispatcher).also {
            engine = it
            withTimeout(SPresetJs.TIMEOUT) {
                it.evaluate<Any?>(outputSessionSource(script), filename = "spreset-output.js")
            }
        }
        val delta = withTimeout(SPresetJs.TIMEOUT) {
            js.evaluate<String>("await pushOutput(${JsonPrimitive(chunk)}, $final)", filename = "spreset-chunk.js")
        }
        elapsedNanos += System.nanoTime() - start
        delta
    }

    suspend fun close() {
        try {
            withContext(NonCancellable + dispatcher) { engine?.close() }
        } finally {
            dispatcher.close()
        }
    }
}

private fun outputSessionSource(script: String) = """
    Object.defineProperty(globalThis, 'pushOutput', { value: (() => {
        const process = ${SPresetJs.functionExpression(script)};
        let raw = '', output = '', hold = '', state = {};
        return async (chunk, final) => {
            raw += chunk;
            const result = await process({
                buffer: hold + chunk, chunk, hold, output, raw, final, stream: true, state, channel: 'main'
            });
            let next;
            if (typeof result === 'string') {
                next = result;
                hold = '';
            } else {
                if (!result || typeof result !== 'object' || Array.isArray(result)) throw new TypeError();
                const key = ['output', 'emit', 'text', 'content'].find(k =>
                    Object.prototype.hasOwnProperty.call(result, k));
                if (!key) throw new TypeError();
                next = String(result[key] ?? '');
                hold = String(result.hold ?? '');
                if (result.state !== undefined) state = result.state;
            }
            if (final) next += hold;
            if (output.length + next.length > $MAX_TEXT || hold.length > $MAX_TEXT) throw new RangeError();
            output += next;
            return next;
        };
    })() });
    void 0;
""".trimIndent()
