package io.github.zvensmoluya.tavernplayer.conversation.ejs

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import io.github.zvensmoluya.tavernplayer.conversation.*
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** Each template gets a fresh engine with generation inputs and a read-only title lookup. */
class QuickJsEjsRuntime(
    private val loadBundle: suspend () -> String = { error("此构建未提供 EJS 运行资源") },
    private val timeoutMillis: Long = 2_000,
) {
    suspend fun render(request: EjsTemplateRequest): String = evaluate(request).text

    private suspend fun evaluate(request: EjsTemplateRequest): EjsResult {
        val wire = Json.encodeToString(request)
        if (wire.length > MAX_INPUT) throw InputLimit(wire.length.toLong())
        val bundle = withContext(Dispatchers.IO) { loadBundle() }
        require(bundle.length <= 2 * 1024 * 1024)
        val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "ejs-quickjs") }.asCoroutineDispatcher()
        var engine: QuickJs? = null
        try {
            return withContext(dispatcher) {
                val js = QuickJs.create(dispatcher).also { engine = it }
                js.memoryLimit = 32L * 1024 * 1024
                js.maxStackSize = 1024L * 1024
                js.evaluationTimeoutMillis = timeoutMillis
                var used = wire.length.toLong()
                var overflow: InputLimit? = null
                fun read(value: String): String {
                    used += value.length
                    if (used > MAX_INPUT) throw InputLimit(used).also { overflow = it }
                    return value
                }
                js.function<Int, String>("playerReadMessageVariables") { index ->
                    read(request.history.getOrNull(index)?.variables?.toString() ?: "null")
                }
                js.function<Int, String>("playerReadEntry") { index ->
                    if (index == -1) read(Json.encodeToString(request.worldInfo))
                    else request.worldInfo[index].let { entry ->
                        require(entry.template || "<%" !in entry.content) { "getwi 模板来源未经核对" }
                        read(entry.content)
                    }
                }
                try {
                    withTimeout(timeoutMillis) {
                        js.evaluate<Any?>(bundle, filename = "ejs-runtime.js")
                        val result = js.evaluate<String>(
                            "await PlayerEjs.renderWithEffects(JSON.parse(${JsonPrimitive(wire)}), undefined, playerReadMessageVariables, playerReadEntry)",
                            filename = "ejs-template.js",
                        )
                        overflow?.let { throw it }
                        if (result.length > 2 * 1024 * 1024) throw OutputLimit()
                        Json.decodeFromString<EjsResult>(result).also { if (it.text.length > 262_144) throw OutputLimit() }
                    }
                } catch (error: Exception) {
                    // The JS bridge can wrap a host read error. Do not expose exception text or swallow cancellation.
                    if (error is CancellationException) throw error
                    throw overflow ?: error
                }
            }
        } finally {
            withContext(NonCancellable + dispatcher) { engine?.let { if (!it.isClosed) it.close() } }
            dispatcher.close()
        }
    }

    /** Share template results across evaluation passes within a single generation. */
    suspend fun compile(
        compiler: GenerationPlanner,
        input: NormalGenerationInput,
        cache: MutableMap<EjsTemplateRequest, EjsResult>,
    ): CompilationResult {
        val resume = compiler.prepare(input.copy(ejsRenderer = { cache[it] ?: throw EjsRenderRequired(it) }))
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return resume()
            } catch (needed: EjsRenderRequired) {
                val id = needed.request.sourceId
                if (cache.size >= 128) return failure(id, "EJS_EVALUATION_LIMIT", "本轮 EJS 模板求值已达 128 次上限")
                try {
                    cache[needed.request] = evaluate(needed.request)
                } catch (cancelled: CancellationException) {
                    if (cancelled !is TimeoutCancellationException) throw cancelled
                    currentCoroutineContext().ensureActive()
                    return failure(id, "EJS_TIMEOUT", "EJS 执行超时")
                } catch (_: QuickJsInterruptedException) {
                    currentCoroutineContext().ensureActive()
                    return failure(id, "EJS_TIMEOUT", "EJS 执行超时")
                } catch (limit: InputLimit) {
                    return failure(id, "EJS_INPUT_LIMIT",
                        "本地 EJS 模板输入超过限制（${limit.size} / $MAX_INPUT 个 UTF-16 代码单元），包括历史、模板及读取的变量和世界书。")
                } catch (error: Exception) {
                    if (error is OutputLimit || error.message?.contains("EJS output exceeds limit") == true) {
                        return failure(id, "EJS_OUTPUT_LIMIT", "本地 EJS 模板输出超过限制")
                    }
                    // Engine errors may contain card source or state; show only its stable source ID.
                    return failure(id, "EJS_EVALUATION_FAILED", "EJS 模板执行失败，请检查语法、宿主接口或资源限制")
                }
            }
        }
    }

    private class InputLimit(val size: Long) : RuntimeException()
    private class OutputLimit : RuntimeException()

    private fun failure(sourceId: String, code: String, message: String) = CompilationResult.Failure(
        listOf(CompilationDiagnostic(DiagnosticSeverity.ERROR, code, message, sourceId)), emptyList(),
    )

    private companion object {
        const val MAX_INPUT = 2 * 1024 * 1024
    }
}
