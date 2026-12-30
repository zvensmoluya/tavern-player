package io.github.zvensmoluya.modelgateway.gemini

import io.github.zvensmoluya.modelgateway.ConnectionTarget
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.GatewayStructure
import io.github.zvensmoluya.modelgateway.GatewayTool
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.ToolCallStream
import io.github.zvensmoluya.modelgateway.ToolReplay
import io.github.zvensmoluya.modelgateway.eventTypeOrError
import io.github.zvensmoluya.modelgateway.long
import io.github.zvensmoluya.modelgateway.obj
import io.github.zvensmoluya.modelgateway.providerErrorMessage
import io.github.zvensmoluya.modelgateway.putInteractionChoice
import io.github.zvensmoluya.modelgateway.putToolOptions
import io.github.zvensmoluya.modelgateway.string
import io.github.zvensmoluya.modelgateway.toolArguments
import io.github.zvensmoluya.modelgateway.transport.GatewayTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

sealed interface GeminiInteractionInputStep {
    data class UserInput(val text: String) : GeminiInteractionInputStep
    data class ModelOutput(val text: String, val structure: GatewayStructure? = null) : GeminiInteractionInputStep
    data class Thought(val signature: String, val summary: String? = null) : GeminiInteractionInputStep
}

data class GeminiInteractionsRequest(
    val model: String,
    val input: List<GeminiInteractionInputStep>,
    val systemInstruction: String? = null,
    val maxOutputTokens: Int? = null,
    val seed: Int? = null,
    val thinkingLevel: String? = null,
    val previousInteractionId: String? = null,
    val store: Boolean? = null,
    val stopSequences: List<String> = emptyList(),
    val tools: List<GatewayTool> = emptyList(),
    val toolChoice: String? = null,
    val captureToolReplay: Boolean = false,
)

data class GeminiInteractionsUsage(
    val totalInputTokens: Long? = null,
    val totalOutputTokens: Long? = null,
    val totalTokens: Long? = null,
    val totalCachedTokens: Long? = null,
    val totalThoughtTokens: Long? = null,
    val totalToolUseTokens: Long? = null,
    val raw: JsonObject,
)

data class GeminiInteractionsResult(
    val outputText: String,
    val thoughtSummary: String,
    val thoughtSignatures: List<String>,
    val usage: GeminiInteractionsUsage?,
    val status: String?,
    val interactionId: String?,
    val unknownEventCount: Int,
    val toolCalls: List<GeneratedToolCall> = emptyList(),
)

sealed interface GeminiInteractionsEvent {
    val raw: JsonObject

    data class ToolCalls(val calls: List<GeneratedToolCall>, override val raw: JsonObject) : GeminiInteractionsEvent

    data class Started(val interactionId: String?, override val raw: JsonObject) : GeminiInteractionsEvent
    data class StepStarted(val index: Int?, val stepType: String?, override val raw: JsonObject) : GeminiInteractionsEvent
    data class TextDelta(val text: String, override val raw: JsonObject) : GeminiInteractionsEvent
    data class ThoughtDelta(val text: String, override val raw: JsonObject) : GeminiInteractionsEvent
    data class Signature(val signature: String, override val raw: JsonObject) : GeminiInteractionsEvent
    data class StepFinished(val index: Int?, override val raw: JsonObject) : GeminiInteractionsEvent
    data class StatusUpdated(val status: String?, override val raw: JsonObject) : GeminiInteractionsEvent
    data class Usage(val usage: GeminiInteractionsUsage, override val raw: JsonObject) : GeminiInteractionsEvent
    data class Finished(val status: String?, val interactionId: String?, override val raw: JsonObject) : GeminiInteractionsEvent {
        val reason: String? get() = raw.obj("interaction")?.let { interaction ->
            interaction.obj("incomplete_details")?.string("reason") ?: interaction.string("finish_reason")
        } ?: status
    }
    data class Failed(val message: String?, override val raw: JsonObject) : GeminiInteractionsEvent
    data class Unknown(override val raw: JsonObject) : GeminiInteractionsEvent
}

class GeminiInteractionsClient internal constructor(
    private val transport: GatewayTransport,
) {
    fun stream(target: ConnectionTarget, request: GeminiInteractionsRequest): Flow<GeminiInteractionsEvent> = flow {
        if (target.protocol != ModelProtocol.GEMINI_INTERACTIONS) {
            throw GatewayException.Configuration("Interactions client requires a GEMINI_INTERACTIONS connection")
        }
        validateRequest(request)
        val calls = ToolCallStream<GeminiInteractionsEvent>(GeminiInteractionsEvent::ToolCalls)
        if (request.captureToolReplay) calls.replay = ToolReplay()
        transport.postSse(
            target = target,
            url = target.resolveStreamUrl(request.model),
            jsonBody = request.toJson().toString(),
        ).collect { frame ->
            parse(frame.data, frame.event, calls).forEach { emit(it) }
        }
        calls.publish { emit(it) }
    }
}

class GeminiInteractionsAccumulator {
    private val text = StringBuilder()
    private val thought = StringBuilder()
    private val signatures = mutableListOf<String>()
    private var usage: GeminiInteractionsUsage? = null
    private var status: String? = null
    private var interactionId: String? = null
    private var unknown = 0
    private val toolCalls = mutableListOf<GeneratedToolCall>()

    fun accept(event: GeminiInteractionsEvent) {
        when (event) {
            is GeminiInteractionsEvent.ToolCalls -> toolCalls += event.calls
            is GeminiInteractionsEvent.Started -> interactionId = event.interactionId ?: interactionId
            is GeminiInteractionsEvent.StepStarted,
            is GeminiInteractionsEvent.StepFinished,
            -> Unit
            is GeminiInteractionsEvent.StatusUpdated -> status = event.status ?: status
            is GeminiInteractionsEvent.TextDelta -> text.append(event.text)
            is GeminiInteractionsEvent.ThoughtDelta -> thought.append(event.text)
            is GeminiInteractionsEvent.Signature -> signatures += event.signature
            is GeminiInteractionsEvent.Usage -> usage = event.usage
            is GeminiInteractionsEvent.Finished -> {
                status = event.status ?: status
                interactionId = event.interactionId ?: interactionId
            }
            is GeminiInteractionsEvent.Failed -> status = "failed"
            is GeminiInteractionsEvent.Unknown -> unknown += 1
        }
    }

    fun result(): GeminiInteractionsResult = GeminiInteractionsResult(
        outputText = text.toString(),
        thoughtSummary = thought.toString(),
        thoughtSignatures = signatures.toList(),
        usage = usage,
        status = status,
        interactionId = interactionId,
        unknownEventCount = unknown,
        toolCalls = toolCalls.toList(),
    )
}

private val json = Json { ignoreUnknownKeys = true }

private fun validateRequest(request: GeminiInteractionsRequest) {
    if (request.model.isBlank()) throw GatewayException.Configuration("Model id is required")
    if (request.input.isEmpty()) throw GatewayException.Configuration("Interaction input cannot be empty")
    if (request.maxOutputTokens != null && request.maxOutputTokens <= 0) {
        throw GatewayException.Configuration("maxOutputTokens must be positive")
    }
    if (request.store == false && request.previousInteractionId != null) {
        throw GatewayException.Configuration("store=false cannot be combined with previousInteractionId")
    }
}

fun GeminiInteractionsRequest.toJson(): JsonObject = buildJsonObject {
    putToolOptions(ModelProtocol.GEMINI_INTERACTIONS, tools, toolChoice)
    put("model", model)
    put("stream", true)
    put("input", buildJsonArray {
        input.forEach { step ->
            if (step is GeminiInteractionInputStep.ModelOutput && step.structure != null) {
                val data = step.structure
                data.replay?.forEach { entry ->
                    val stepData = entry as? JsonObject ?: return@forEach
                    if (stepData.string("type") == "thought") addJsonObject {
                        put("type", "thought")
                        stepData.string("signature")?.let { put("signature", it) }
                        stepData.string("text")?.let { text ->
                            putJsonArray("summary") { addJsonObject { put("type", "text"); put("text", text) } }
                        }
                    }
                }
                if (data.replay == null && (data.signature.isNotEmpty() || data.reasoning.isNotEmpty())) addJsonObject {
                    put("type", "thought")
                    if (data.signature.isNotEmpty()) put("signature", data.signature)
                    if (data.reasoning.isNotEmpty()) putJsonArray("summary") {
                        addJsonObject { put("type", "text"); put("text", data.reasoning) }
                    }
                }
                if (step.text.isNotEmpty()) addJsonObject {
                    put("type", "model_output")
                    putJsonArray("content") { addJsonObject { put("type", "text"); put("text", step.text) } }
                }
                data.calls.forEach { call ->
                    addJsonObject {
                        put("type", "function_call")
                        put("id", call.id)
                        put("name", call.name)
                        put("arguments", call.arguments)
                    }
                }
                data.results.forEach { result ->
                    addJsonObject {
                        put("type", "function_result")
                        put("call_id", result.id)
                        if (result.isError) put("is_error", true)
                        put("name", result.name)
                        putJsonArray("result") { addJsonObject { put("type", "text"); put("text", result.text) } }
                    }
                }
                return@forEach
            }
            add(when (step) {
                is GeminiInteractionInputStep.UserInput -> buildJsonObject {
                    put("type", "user_input")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", step.text)
                        })
                    })
                }
                is GeminiInteractionInputStep.ModelOutput -> buildJsonObject {
                    put("type", "model_output")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", step.text)
                        })
                    })
                }
                is GeminiInteractionInputStep.Thought -> buildJsonObject {
                    put("type", "thought")
                    put("signature", step.signature)
                    step.summary?.let { summary ->
                        putJsonArray("summary") { addJsonObject { put("type", "text"); put("text", summary) } }
                    }
                }
            })
        }
    })
    systemInstruction?.let { put("system_instruction", it) }
    if (maxOutputTokens != null || seed != null || thinkingLevel != null || stopSequences.isNotEmpty() || toolChoice != null) {
        put("generation_config", buildJsonObject {
            toolChoice?.takeIf { tools.isNotEmpty() }?.let { putInteractionChoice(it) }
            maxOutputTokens?.let { put("max_output_tokens", it) }
            if (stopSequences.isNotEmpty()) put("stop_sequences", buildJsonArray { stopSequences.forEach { add(it) } })
            seed?.let { put("seed", it) }
            thinkingLevel?.let { put("thinking_level", it) }
        })
    }
    previousInteractionId?.let { put("previous_interaction_id", it) }
    store?.let { put("store", it) }
}

private fun parse(data: String, sseEvent: String?, calls: ToolCallStream<GeminiInteractionsEvent>): List<GeminiInteractionsEvent> {
    val raw = try {
        json.parseToJsonElement(data) as? JsonObject
            ?: throw GatewayException.Protocol("Interactions event was not a JSON object")
    } catch (error: GatewayException) {
        throw error
    } catch (error: Exception) {
        throw GatewayException.Protocol("Malformed Interactions event JSON", error)
    }
    val index = raw.long("index")
    fun readStep(step: JsonObject?, position: Long?, open: Boolean) {
        calls.replay?.interaction(step, position, snapshot = !open)
        if (step?.string("type") == "function_call") {
            calls.add(position, step.string("id"), step.string("name"), step["arguments"].toolArguments(),
                signature = step.string("signature"), open = open)
        }
    }
    val type = raw.string("event_type") ?: sseEvent ?: raw.eventTypeOrError()
    if (type == "step.start") readStep(raw.obj("step"), index, open = true)
    return when (type) {
        "interaction.created" -> listOf(
            GeminiInteractionsEvent.Started(raw.obj("interaction")?.string("id"), raw),
        )
        "step.start" -> listOf(
            GeminiInteractionsEvent.StepStarted(
                index = raw["index"]?.toString()?.toIntOrNull(),
                stepType = raw.obj("step")?.string("type"),
                raw = raw,
            ),
        )
        "step.delta" -> {
            val delta = raw.obj("delta")
            calls.replay?.interaction(delta, index, snapshot = false)
            when (delta?.string("type")) {
                "arguments_delta" -> {
                    if (calls.contains(index)) calls.add(index, delta = delta.string("arguments")
                        ?: throw GatewayException.Protocol("Missing function argument delta"))
                    emptyList()
                }
                "text" -> listOf(GeminiInteractionsEvent.TextDelta(delta.string("text").orEmpty(), raw))
                "thought", "thought_summary" -> listOf(
                    GeminiInteractionsEvent.ThoughtDelta(delta.string("text").orEmpty(), raw),
                )
                "thought_signature" -> listOf(
                    GeminiInteractionsEvent.Signature(delta.string("signature").orEmpty(), raw),
                )
                else -> listOf(GeminiInteractionsEvent.Unknown(raw))
            }
        }
        "step.stop" -> buildList {
            calls.close(index)
            raw.obj("step_usage")?.let { usage -> add(GeminiInteractionsEvent.Usage(usage.toUsage(), raw)) }
            add(GeminiInteractionsEvent.StepFinished(raw["index"]?.toString()?.toIntOrNull(), raw))
        }
        "interaction.status_update" -> listOf(
            GeminiInteractionsEvent.StatusUpdated(raw.string("status"), raw),
        )
        "interaction.completed" -> {
            val interaction = raw.obj("interaction")
            buildList {
                interaction?.obj("usage")?.let { usage ->
                    add(
                        GeminiInteractionsEvent.Usage(
                            usage.toUsage(),
                            raw,
                        ),
                    )
                }
                val status = interaction?.string("status") ?: "completed"
                if (status == "completed" || status == "requires_action") {
                    (interaction?.get("steps") as? JsonArray)?.forEachIndexed { i, item ->
                        readStep(item as? JsonObject, i.toLong(), open = false)
                    }
                }
                addAll(calls.finish(
                    GeminiInteractionsEvent.Finished(
                        status = status,
                        interactionId = interaction?.string("id"),
                        raw = raw,
                    ),
                    raw, status == "completed" || status == "requires_action", status == "requires_action",
                ))
            }
        }
        "interaction.failed", "error" -> {
            calls.abort()
            val message = raw.obj("interaction")?.providerErrorMessage() ?: raw.providerErrorMessage()
            listOf(GeminiInteractionsEvent.Failed(message, raw))
        }
        else -> listOf(GeminiInteractionsEvent.Unknown(raw))
    }
}

private fun JsonObject.toUsage(): GeminiInteractionsUsage = GeminiInteractionsUsage(
    totalInputTokens = long("total_input_tokens"),
    totalOutputTokens = long("total_output_tokens"),
    totalTokens = long("total_tokens"),
    totalCachedTokens = long("total_cached_tokens"),
    totalThoughtTokens = long("total_thought_tokens"),
    totalToolUseTokens = long("total_tool_use_tokens"),
    raw = this,
)
