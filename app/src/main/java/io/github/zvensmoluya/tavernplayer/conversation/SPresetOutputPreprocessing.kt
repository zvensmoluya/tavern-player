package io.github.zvensmoluya.tavernplayer.conversation

import com.dokar.quickjs.QuickJs
import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_TEXT = SPresetJs.MAX_INPUT

/** Process only the assistant's text. Reasoning, signatures and other provider events never enter JS. */
internal fun Flow<GenerationEvent>.preprocessSPresetOutput(
    settings: SPresetScriptSettings,
): Flow<GenerationEvent> {
    if (!settings.enabled) return this
    return flow {
        val session = OutputSession(settings.script)
        val raw = StringBuilder()
        var failed = false
        var finished = false

        suspend fun push(chunk: String, final: Boolean) {
            val overflow = chunk.length > MAX_TEXT - raw.length
            if (!overflow) raw.append(chunk)
            val delta = if (overflow) null else try {
                session.push(chunk, final)
            } catch (cancelled: CancellationException) {
                if (cancelled !is TimeoutCancellationException) throw cancelled
                currentCoroutineContext().ensureActive()
                null
            } catch (_: Exception) {
                // Script errors may contain private text. Only emit a stable diagnostic.
                null
            }
            if (delta == null) {
                failed = true
                emit(GenerationEvent.TextDelta(raw.toString(), replace = true))
                if (overflow) emit(GenerationEvent.TextDelta(chunk))
                emit(GenerationEvent.Diagnostic("SPreset 输出预处理失败或超过限制，已恢复模型原文"))
            } else if (delta.isNotEmpty()) {
                emit(GenerationEvent.TextDelta(delta))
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
                    failed || finished -> emit(event)
                    event is GenerationEvent.TextDelta -> {
                        if (event.text.isNotEmpty()) push(event.text, final = false)
                    }
                    else -> {
                        if (event is GenerationEvent.Finished) {
                            finished = true
                            push("", final = true)
                        }
                        emit(event)
                    }
                }
            }
            if (!failed && !finished) push("", final = true)
        } finally {
            session.close()
        }
    }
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
