package io.github.zvensmoluya.tavernplayer.conversation

import com.dokar.quickjs.QuickJs
import io.github.zvensmoluya.tavernplayer.content.PresetExporter
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A fresh, bridge-free VM for each condition. Only the Boolean result crosses back into the host. */
internal class QuickJsSPresetConditions(private val timeoutMillis: Long = 250) {
    suspend fun evaluate(
        input: NormalGenerationInput,
        source: String,
        type: String = input.runtimeState.lastGenerationType,
    ): SPresetEntryDecisions {
        val conditions = input.preset.prompts.filter { it.spresetConditionEnabled }
        if (conditions.isEmpty()) return SPresetEntryDecisions()

        val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "spreset-conditions") }.asCoroutineDispatcher()
        try {
            return withContext(dispatcher) {
                val decisions = mutableMapOf<String, Boolean>()
                val diagnostics = mutableListOf<CompilationDiagnostic>()
                val snapshot = snapshot(input, source.lowercase().ifEmpty { "openai" }, type.ifEmpty { "normal" })
                val start = System.nanoTime()
                for (entry in conditions) {
                    ensureActive()
                    // A hostile preset cannot multiply the full interrupt budget by its prompt count.
                    val remaining = 2_000L - (System.nanoTime() - start) / 1_000_000
                    val result = if (snapshot == null || remaining <= 0) null else try {
                        test(dispatcher, entry, snapshot, minOf(remaining, timeoutMillis))
                    } catch (cancelled: CancellationException) {
                        if (cancelled !is TimeoutCancellationException) throw cancelled
                        ensureActive()
                        null
                    } catch (_: Exception) {
                        // JS exceptions can include arbitrary user data and script source.
                        null
                    }
                    if (result == null) {
                        diagnostics += CompilationDiagnostic(
                            DiagnosticSeverity.WARNING, "SPRESET_CONDITION_FAILED",
                            "预设条目条件求值失败、未返回布尔值或超出资源限制，本轮跳过该条目",
                            entry.identifier,
                        )
                    }
                    decisions[entry.identifier] = result ?: false
                }
                SPresetEntryDecisions(decisions, diagnostics)
            }
        } finally {
            dispatcher.close()
        }
    }

    private suspend fun test(
        dispatcher: CoroutineDispatcher,
        entry: PromptDefinition,
        snapshot: String,
        timeout: Long,
    ): Boolean {
        require(entry.spresetConditionScript.isNotBlank() && entry.spresetConditionScript.length <= MAX_INPUT)
        val wire = PresetExporter.exportPrompt(entry).toString()
        require(wire.length + snapshot.length <= MAX_INPUT)
        val js = QuickJs.create(dispatcher)
        try {
            js.memoryLimit = 32L * 1024 * 1024
            js.maxStackSize = 1024L * 1024
            js.evaluationTimeoutMillis = timeout
            return withTimeout(timeout) {
                js.evaluate<Boolean>(
                    """
                    await (async () => {
                        const context = JSON.parse(${JsonPrimitive(snapshot)});
                        context.entry = JSON.parse(${JsonPrimitive(wire)});
                        const code = context.entry.spreset_condition_script.trim().replace(/;+\s*$/, '');
                        const noop = () => {};
                        const logger = {log: noop, debug: noop, info: noop, warn: noop, error: noop};
                        const condition = Function('console', '"use strict"; return (\n' + code + '\n);')(logger);
                        if (typeof condition !== 'function') throw new TypeError();
                        const result = await condition(context);
                        if (typeof result !== 'boolean') throw new TypeError();
                        return result;
                    })()
                    """.trimIndent(),
                    filename = "spreset-condition.js",
                )
            }
        } finally {
            js.close()
        }
    }

    private fun snapshot(input: NormalGenerationInput, source: String, type: String): String? {
        if (input.history.sumOf { it.content.length.toLong() + it.authorName.length + 50 } > MAX_INPUT) return null
        val (adapter, label) = when (source) {
            "makersuite", "vertexai" -> "gemini" to "Gemini 原生"
            "claude" -> "claude" to "Claude 原生"
            "openrouter" -> "openrouter" to "OpenRouter"
            "deepseek" -> "deepseek" to "DeepSeek"
            else -> "openai" to source
        }
        return buildJsonObject {
            put("source", source)
            put("model", input.modelId)
            put("type", type)
            putJsonObject("provider") {
                put("source", source)
                put("model", input.modelId)
                put("adapter", adapter)
                put("label", if (input.modelId.isEmpty()) label else "$label · ${input.modelId}")
            }
            putJsonArray("chat") {
                input.history.forEach { message ->
                    addJsonObject {
                        put("name", message.authorName)
                        put("mes", message.content)
                        put("is_user", message.role == MessageRole.USER)
                        put("is_system", message.role == MessageRole.SYSTEM)
                    }
                }
            }
        }.toString().takeIf { it.length <= MAX_INPUT }
    }

    private companion object {
        const val MAX_INPUT = 2 * 1024 * 1024
    }
}
