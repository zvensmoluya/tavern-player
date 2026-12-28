package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetToolCall
import io.github.zvensmoluya.tavernplayer.content.PresetToolResult
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private const val MAX_REPLAY_CHARS = 1024 * 1024
private const val ROLL_TIMEOUT_MS = 1_000L
private const val MAX_ARGUMENT_CHARS = 16 * 1024
private const val MAX_RESULT_CHARS = 32 * 1024

internal data class BoundToolOutput(
    val result: JsonElement,
    val displayName: String = "",
    val formattedMessage: String = "",
    val stealth: Boolean = false,
)

/** One immutable prompt, at most one execution and one follow-up. Only the terminal reply
 * finishes the SPreset output session, the journal and the assistant candidate. */
internal fun ConversationGenerator.streamMainReply(
    connection: StoredConnection,
    plan: GenerationPlan,
    generationId: String,
    dispatcher: CoroutineDispatcher,
    executeBoundTool: (suspend (String, JsonObject) -> BoundToolOutput)? = null,
    checkpoint: suspend (NativeToolCallRecord, PreparedMessage?) -> Unit,
): Flow<GenerationEvent> {
    if (plan.nativeToolCall != null || plan.messages.lastOrNull()?.origin?.stage == "native-tool-result") {
        return flow { invalid("已执行的工具请求不能重放") }
    }
    if (!plan.nativeToolsEnabled) return stream(connection, plan)
    val started = AtomicBoolean()
    return flow {
        if (!started.compareAndSet(false, true)) invalid("已执行的工具请求不能重放")
        val first = FirstResponse()
        var call: GeneratedToolCall? = null
        var end: GenerationEvent.Finished? = null
        stream(connection, plan).collect { event ->
            when (event) {
                is GenerationEvent.ToolCalls -> {
                    if (call != null || end != null || event.calls.size != 1) invalid("每轮只能请求一次工具，已停止生成")
                    call = event.calls.single()
                }
                is GenerationEvent.Finished -> {
                    // Anthropic can emit a reason on message_delta and a null end on message_stop.
                    if (end?.reason != null && event.reason != null && end?.reason != event.reason) {
                        invalid("模型返回了冲突的结束原因，已停止生成")
                    }
                    if (end?.reason == null) end = event
                }
                is GenerationEvent.Usage -> {
                    first.usage = first.usage.updated(event.value)
                    emit(GenerationEvent.Usage(first.usage))
                }
                else -> {
                    first.capture(event)
                    emit(event)
                }
            }
        }
        // A late transport failure or cancellation must not execute even a fully parsed call.
        currentCoroutineContext().ensureActive()
        val requested = call
        if (requested == null) {
            end?.let { emit(it) }
            return@flow
        }
        if (replyIssue(end?.reason) != null && end?.reason?.lowercase() !in TOOL_FINISH_REASONS) {
            invalid("模型未正常结束工具请求，未执行")
        }
        suspend fun execute() = withContext(dispatcher) {
            first.execute(plan, generationId, requested, executeBoundTool)
        }
        val execution = if (requested.name == PlayerDiceTool.definition.name) {
            withTimeoutOrNull(ROLL_TIMEOUT_MS) { execute() } ?: invalid("掷骰超时，已停止生成")
        } else execute()
        // A stealth action ends this turn locally. Never journal or forward its payload.
        if (execution == null) {
            emit(GenerationEvent.Finished("stop"))
            return@flow
        }
        checkpoint(execution, null)
        currentCoroutineContext().ensureActive()
        val next = withContext(dispatcher) {
            first.continuation(this@streamMainReply, connection, plan, requested, execution)
        }
        val attempt = execution.copy(followUpStarted = true, followUpInputTokens = next.tokenAccounting?.inputTokens,
            followUpMaxOutputTokens = next.maxOutputTokens)
        checkpoint(attempt, null)
        currentCoroutineContext().ensureActive()
        var confirmed = false
        var hasContinuationText = false
        var usage = GenerationUsage()
        var followUpReasoning: ReasoningRequest? = null
        stream(connection, next).collect { event ->
            if (event is GenerationEvent.RequestPrepared) {
                followUpReasoning = event.preview.reasoning
                return@collect
            }
            if (!confirmed && event !is GenerationEvent.Diagnostic) {
                confirmed = true
                checkpoint(attempt.copy(followUpConfirmed = true, followUpReasoning = followUpReasoning), next.messages.last())
                currentCoroutineContext().ensureActive()
            }
            when (event) {
                is GenerationEvent.ToolCalls -> invalid("续写再次请求了工具，未重复执行")
                is GenerationEvent.TextDelta -> {
                    if (event.text.isNotBlank()) hasContinuationText = true
                    emit(event)
                }
                is GenerationEvent.Finished -> {
                    // A sentence before the call cannot complete a reply that needs the result.
                    if (!hasContinuationText && replyIssue(event.reason) == null) {
                        invalid("工具执行后模型未返回续写正文")
                    }
                    emit(event)
                }
                is GenerationEvent.Usage -> {
                    usage = usage.updated(event.value)
                    emit(GenerationEvent.Usage(first.usage.plusRequest(usage)))
                }
                else -> emit(event)
            }
        }
    }
}

private class FirstResponse {
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val signature = StringBuilder()
    private var overflow = false
    var usage = GenerationUsage()

    fun capture(event: GenerationEvent) {
        if (overflow) return
        fun StringBuilder.appendBounded(value: String) {
            if (value.length > MAX_REPLAY_CHARS - text.length - reasoning.length - signature.length) overflow = true
            else append(value)
        }
        when (event) {
            is GenerationEvent.TextDelta -> {
                if (event.replace) text.clear()
                text.appendBounded(event.text)
            }
            is GenerationEvent.ReasoningDelta -> reasoning.appendBounded(event.text)
            is GenerationEvent.ReasoningSignature -> signature.appendBounded(event.signature)
            else -> Unit
        }
    }

    suspend fun execute(
        plan: GenerationPlan,
        generationId: String,
        call: GeneratedToolCall,
        executeBoundTool: (suspend (String, JsonObject) -> BoundToolOutput)?,
    ): NativeToolCallRecord? {
        val definition = plan.tools.singleOrNull { it.name == call.name }
            ?: invalid("收到本轮未授权或重名的工具调用，未执行")
        val dice = definition == PlayerDiceTool.definition
        if (plan.toolChoice == "none" || plan.toolChoice !in listOf(null, "auto", "required", call.name) ||
            (!dice && (call.name == PlayerDiceTool.definition.name || executeBoundTool == null))
        ) invalid("工具不在本轮允许的执行范围，未执行")
        val maxArguments = if (dice) 1024 else MAX_ARGUMENT_CHARS
        if (overflow || call.arguments.length > maxArguments || call.signature.length > MAX_REPLAY_CHARS) {
            invalid("工具请求或待回传内容过长，未执行")
        }
        if (call.id.isBlank() || call.id.length > 256 || call.id.any { it.isISOControl() } ||
            plan.messages.any { message -> message.injection?.toolCalls?.any { it.id == call.id } == true }
        ) invalid("工具调用编号无效或重复，未执行")
        val args = parseToolObject(call.arguments) ?: invalid("工具参数必须是有效的 JSON 对象")
        if (!boundedToolJson(args, maxArguments)) invalid("工具参数过大或结构无效，未执行")
        val output = if (dice) {
            try {
                BoundToolOutput(PlayerDiceTool.roll(args, Random.Default))
            } catch (_: IllegalArgumentException) {
                invalid("掷骰参数无效，未执行")
            }
        } else {
            if (!matchesToolParameters(definition.parameters, args)) invalid("工具参数不符合本轮声明，未执行")
            currentCoroutineContext().ensureActive()
            try {
                requireNotNull(executeBoundTool)(call.name, args)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                invalid("预设工具执行失败，已停止生成")
            }
        }
        if (output.stealth) return null
        if (!boundedToolJson(output.result, MAX_RESULT_CHARS)) invalid("工具结果过大或结构无效，未发起续写")
        return NativeToolCallRecord(
            generationId, call.id, call.name, args, output.result,
            displayName = output.displayName.take(128), formattedMessage = output.formattedMessage.take(1024),
        )
    }

    suspend fun continuation(
        generator: ConversationGenerator, connection: StoredConnection, plan: GenerationPlan,
        call: GeneratedToolCall, execution: NativeToolCallRecord,
    ): GenerationPlan {
        val turn = PreparedMessage(
            MessageRole.ASSISTANT, text.toString(), PromptOrigin("native-tool-result", listOf(call.id)),
            adapterId = connection.protocol.name, required = true, toolReplay = call.replay,
            injection = SPresetMessageInjection(
                reasoning.toString(), signature.toString(),
                listOf(PresetToolCall(call.id, call.name, execution.arguments, call.signature)),
                listOf(PresetToolResult(call.id, call.name, execution.result)),
            ),
        )
        // Some providers omit usage on tool turns. Estimate the generated payload conservatively
        // without treating opaque provider signatures as visible generated text.
        val totalOutput = usage.inputTokens?.let { input -> usage.totalTokens?.minus(input) }
        val output = maxOf(usage.outputTokens ?: 0L, totalOutput ?: 0L)
            .takeIf { it > 0 } ?: (text.toString() + reasoning + call.name + call.arguments).toByteArray().size.toLong()
        if (output >= plan.maxOutputTokens) invalid("本轮回复预算已用完，工具执行后未发起续写")
        val remaining = plan.maxOutputTokens - output.toInt()
        val envelope = Json.encodeToString(PreparedMessage.serializer(), turn)
        val extraBytes = envelope.toByteArray().size.toLong() +
            (turn.toolReplay?.toString()?.toByteArray()?.size ?: 0)
        val accounting = plan.tokenAccounting?.let {
            it.copy(inputTokens = (it.inputTokens + extraBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                reservedOutputTokens = remaining, quality = TokenCountQuality.ESTIMATED, tokenizer = "tool-replay-estimate")
        }
        val next = plan.copy(
            messages = plan.messages + turn, assistantPrefill = "", toolChoice = "none",
            maxOutputTokens = remaining, tokenAccounting = accounting,
            generationSettings = plan.generationSettings.withEnabled(PresetGenerationParameter.OUTPUT_LIMIT, true),
        )
        val checked = generator.validateTokens(connection, next)
        val input = checked?.inputTokens ?: accounting?.inputTokens ?: invalid("无法核对续写上下文，已停止生成")
        val limit = plan.declaredContextTokens?.let { minOf(remaining, it - input) } ?: remaining
        if (limit <= 0) invalid("工具结果超出本轮上下文容量，未发起续写")
        return next.copy(maxOutputTokens = limit, tokenAccounting = TokenAccountingReport(
            input, plan.declaredContextTokens, limit, checked?.quality ?: TokenCountQuality.ESTIMATED,
            checked?.counter ?: "tool-replay-estimate",
        ))
    }
}

// Usage events within one request are snapshots, not deltas.
private fun GenerationUsage.updated(value: GenerationUsage) = GenerationUsage(
    value.inputTokens ?: inputTokens, value.outputTokens ?: outputTokens, value.totalTokens ?: totalTokens,
    value.cachedTokens ?: cachedTokens, value.reasoningTokens ?: reasoningTokens,
)

private fun GenerationUsage.plusRequest(other: GenerationUsage): GenerationUsage {
    fun sum(a: Long?, b: Long?): Long? = if (a == null && b == null) null else (a ?: 0L) + (b ?: 0L)
    return GenerationUsage(sum(inputTokens, other.inputTokens), sum(outputTokens, other.outputTokens),
        sum(totalTokens, other.totalTokens), sum(cachedTokens, other.cachedTokens), sum(reasoningTokens, other.reasoningTokens))
}

private fun invalid(message: String): Nothing = throw GatewayException.Protocol(message)
