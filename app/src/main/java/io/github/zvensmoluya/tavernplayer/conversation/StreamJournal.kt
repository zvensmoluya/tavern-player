package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetAsset
import io.github.zvensmoluya.tavernplayer.conversation.storage.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId

@Serializable
data class StreamContext(val generationId: String, val preset: PresetAsset, val modelId: String,
    val evaluationInstant: String, val evaluationZone: String, val projectionVersion: Int = 1,
    val priorSelection: Int? = null)

/** A completed local tool call is durable even when its follow-up never produced any text. */
internal fun MessageVariant.hasRetainedOutput(keepReasoning: Boolean): Boolean =
    generationPlan?.nativeToolCall != null || message.content.isNotBlank() || message.sourceText.isNotBlank() ||
        (keepReasoning && message.reasoning.any { it.text.isNotBlank() })

/** Ordered wire events and a latest projection have independent durable watermarks. */
internal class StreamJournal(val id: String) {
    val pending = ArrayList<StreamChunk>()
    var seq = 0L; private set
    var projectedThrough = 0L
    var pendingChars = 0; private set
    fun endToolStep() {
        pending += StreamChunk(++seq, "tool-step-end", "")
    }
    fun receive(event: GenerationEvent) {
        val (kind, payload) = encodeStreamEvent(event)
        pending += StreamChunk(++seq, kind, payload)
        pendingChars += payload.length
    }
    fun persisted(through: Long) {
        pending.removeAll { it.seq <= through }
        pendingChars = pending.sumOf { it.payload.length }
    }
}

private fun encodeStreamEvent(event: GenerationEvent): Pair<String, String> = when (event) {
    is GenerationEvent.ToolCalls, is GenerationEvent.ToolArgumentDelta -> error("Only processed tool output may be persisted")
    is GenerationEvent.TextDelta -> (if (event.replace) "text-replace" else "text") to event.text
    GenerationEvent.ReasoningStarted -> "reasoning-start" to ""
    is GenerationEvent.ReasoningDelta -> "reasoning" to event.text
    is GenerationEvent.ReasoningSignature -> "signature" to event.signature
    GenerationEvent.ReasoningFinished -> "reasoning-end" to ""
    is GenerationEvent.AssistantStateConfirmed -> "state" to event.envelope
    is GenerationEvent.Finished -> "finish" to (event.reason?.let(::JsonPrimitive) ?: JsonNull).toString()
    is GenerationEvent.Diagnostic -> "diagnostic" to event.summary
    is GenerationEvent.Usage -> "usage" to buildJsonObject {
        event.value.inputTokens?.let { put("input", it) }; event.value.outputTokens?.let { put("output", it) }
        event.value.totalTokens?.let { put("total", it) }; event.value.cachedTokens?.let { put("cached", it) }
        event.value.reasoningTokens?.let { put("reasoning", it) }
        event.value.cacheWriteTokens?.let { put("cacheWrite", it) }
        if (event.requests.isNotEmpty()) put("requests", Json.encodeToJsonElement(event.requests))
    }.toString()
    // The plan stores the request. Recovery needs the event order, never another copy of the prompt.
    is GenerationEvent.RequestPrepared -> "request" to buildJsonObject {
        put("protocol", event.preview.protocol.name); put("model", event.preview.model)
        put("messageCount", event.preview.messages.size)
        put("maxOutputTokens", event.preview.maxOutputTokens?.let(::JsonPrimitive) ?: JsonNull)
        put("store", event.preview.store); put("usesHostedState", event.preview.usesHostedState)
        put("assistantPrefillApplied", event.preview.assistantPrefillApplied)
        putJsonArray("appliedPresetControls") { event.preview.appliedPresetControls.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("omittedPresetControls") { event.preview.omittedPresetControls.forEach { omission ->
            add(buildJsonObject { put("control", omission.control); put("reason", omission.reason) })
        } }
    }.toString()
}

internal fun recoverConversation(record: ConversationRecord, streams: List<RecoveredStream>, compiler: PromptCompiler): ConversationRecord {
    // A crash before the journal starts can leave a STREAMING placeholder even without a log.
    if (streams.isEmpty() && record.turns.none { turn ->
        turn.variants.any { it.status == PersistedMessageStatus.STREAMING }
    }) return record
    val byVariant = streams.associateBy { it.progress.variantId }
    val head = record.turns.lastOrNull()?.selected
    var priorSelection: Int? = null
    val turns = record.turns.map { turn -> turn.copy(variants = turn.variants.map { variant ->
        val saved = byVariant[variant.id]
        if (saved == null) {
            if (variant.status == PersistedMessageStatus.STREAMING) variant.copy(status = PersistedMessageStatus.INTERRUPTED) else variant
        } else {
            val context = Json.decodeFromString<StreamContext>(saved.context)
            if (variant.id == head?.id) priorSelection = context.priorSelection
            check(context.projectionVersion == 1) { "旧生成的投影版本不可用，原始事件和已保存正文仍保留" }
            val raw = StringBuilder()
            val reasoning = mutableListOf<Pair<StringBuilder, String?>>()
            var confirmation: String? = null
            var input = variant.inputTokens; var output = variant.outputTokens
            var total = variant.totalTokens; var cached = variant.cachedTokens; var reasoningTokens = variant.reasoningTokens
            var cacheWrite = variant.cacheWriteTokens
            var requests = variant.requestUsages
            var finishReason = variant.finishReason
            var expected = 1L
            saved.chunks.forEach { event ->
                check(event.seq == expected++) { "已保存生成事件不连续，停止恢复" }
                when (event.kind) {
                    "text" -> raw.append(event.payload)
                    "text-replace" -> { raw.setLength(0); raw.append(event.payload) }
                    "reasoning-start" -> if (reasoning.lastOrNull()?.let { it.first.isEmpty() && it.second == null } != true) reasoning += StringBuilder() to null
                    "reasoning" -> { if (reasoning.isEmpty()) reasoning += StringBuilder() to null; reasoning.last().first.append(event.payload) }
                    "signature" -> {
                        if (reasoning.isEmpty() || reasoning.last().second != null) reasoning += StringBuilder() to null
                        reasoning[reasoning.lastIndex] = reasoning.last().first to event.payload
                    }
                    "state" -> confirmation = event.payload
                    "tool-step-end" -> {
                        confirmation = null
                        reasoning.indices.forEach { index -> reasoning[index] = reasoning[index].first to null }
                    }
                    "finish" -> finishReason = Json.parseToJsonElement(event.payload).jsonPrimitive.contentOrNull
                    "usage" -> Json.parseToJsonElement(event.payload).jsonObject.let {
                        // A two-request snapshot may explicitly have no total for a partially reported field.
                        fun count(key: String, previous: Long?) =
                            it[key]?.jsonPrimitive?.longOrNull ?: previous.takeUnless { _ -> "requests" in it }
                        input = count("input", input)
                        output = count("output", output)
                        total = count("total", total)
                        cached = count("cached", cached)
                        cacheWrite = count("cacheWrite", cacheWrite)
                        reasoningTokens = count("reasoning", reasoningTokens)
                        requests = it["requests"]?.let { rows -> Json.decodeFromJsonElement<List<GenerationUsage>>(rows) }.orEmpty()
                    }
                }
            }
            check(saved.progress.persistedThrough == expected - 1)
            val before = variant.projectionRuntimeStateBefore ?: record.runtimeState
            val projected = compiler.projectAssistantOutput(rawText = raw.toString(), rawReasoning = reasoning.map { it.first.toString() },
                character = record.promptCharacter, persona = record.persona, preset = context.preset, runtimeState = before,
                history = record.copy(turns = record.turns.takeWhile { it.id != turn.id }).promptMessages(),
                conversationId = record.id, generationId = context.generationId, modelId = context.modelId,
                evaluationInstant = Instant.parse(context.evaluationInstant), evaluationZoneId = ZoneId.of(context.evaluationZone),
                incomplete = true)
            variant.copy(status = PersistedMessageStatus.INTERRUPTED, inputTokens = input, outputTokens = output,
                totalTokens = total, cachedTokens = cached, reasoningTokens = reasoningTokens, finishReason = finishReason,
                cacheWriteTokens = cacheWrite, requestUsages = requests,
                message = variant.message.copy(content = projected.storageText, sourceText = raw.toString(), stateConfirmation = confirmation,
                    reasoning = projected.storageReasoning.mapIndexed { index, value -> ReasoningBlock(value, reasoning.getOrNull(index)?.second) }),
                runtimeStateAfter = record.runtimeState)
        }
    }) }
    val recovered = record.copy(turns = turns)
    if (head?.status != PersistedMessageStatus.STREAMING || head.message.role != MessageRole.ASSISTANT ||
        turns.getOrNull(turns.lastIndex - 1)?.role != MessageRole.USER) return recovered
    val turn = turns.last()
    val interrupted = turn.selected
    if (interrupted.hasRetainedOutput(keepReasoning = true)) {
        // Keep only the prompt checkpoint. No output macros, tool edits or MVU are replayed.
        val runtime = interrupted.projectionRuntimeStateBefore ?: record.runtimeState
        val variants = turn.variants.map { if (it.id == interrupted.id) it.copy(runtimeStateAfter = runtime) else it }
        return recovered.copy(turns = turns.dropLast(1) + turn.copy(variants = variants), runtimeState = runtime)
    }
    // A crash can occur after saving the placeholder but before creating the stream log.
    val alternatives = turn.variants.filterNot { it.id == interrupted.id }
    if (alternatives.isEmpty()) return recovered.copy(
        turns = turns.dropLast(1), runtimeState = interrupted.runtimeStateBefore ?: record.runtimeState,
    )
    val original = priorSelection?.takeIf { it in alternatives.indices }
    val restored = original
        ?: alternatives.indexOfLast { it.nativeHead() == record.runtimeState }.takeIf { it >= 0 }
        ?: alternatives.lastIndex
    return recovered.copy(
        turns = turns.dropLast(1) + turn.copy(variants = alternatives, selectedVariantIndex = restored),
        runtimeState = if (original != null) record.runtimeState else alternatives[restored].nativeHead() ?: record.runtimeState,
    )
}
