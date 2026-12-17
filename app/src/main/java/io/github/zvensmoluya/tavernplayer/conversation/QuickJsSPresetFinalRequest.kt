package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter.*
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import io.github.zvensmoluya.tavernplayer.content.PresetTools
import io.github.zvensmoluya.tavernplayer.content.PresetVerbosity
import io.github.zvensmoluya.tavernplayer.content.SUPPORTED_SPRESET_POST_MODES
import io.github.zvensmoluya.tavernplayer.conversation.SPresetRequestFailure.Reason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** One generation, including budget probes. The script sees ST fields, never the HTTP envelope. */
internal class QuickJsSPresetFinalRequest(
    private val script: String,
    private val source: String,
    private val model: String,
    type: String,
    characterName: String,
    userName: String,
) : SPresetFinalRequest {
    private val fixed = buildJsonObject {
        put("model", model)
        put("chat_completion_source", source)
        put("stream", true)
        put("type", type)
        put("char_name", characterName)
        put("user_name", userName)
    }
    private var last: Pair<SPresetRequest, SPresetRequest>? = null
    private var remainingNanos = 2_000_000_000L

    override fun process(request: SPresetRequest): SPresetRequest {
        last?.let { if (it.first == request) return it.second }
        if (remainingNanos <= 0) throw SPresetRequestFailure()
        val start = System.nanoTime()
        try {
            val context = buildJsonObject {
                put("request", encode(request))
                put("provider", spresetProvider(source, model))
                put("model", model)
                put("source", source)
                put("stream", true)
                put("preview", false)
            }
            val result = runBlocking {
                SPresetJs.run(script, context, """
                    const draft = input.request;
                    const value = await fn(input);
                    return value === undefined ? draft : value;
                """.trimIndent())
            }
            return decode(result.jsonObject, request).also { last = request to it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SPresetRequestFailure) {
            throw failure
        } catch (_: Exception) {
            // Exceptions can contain literal history or script text.
            throw SPresetRequestFailure()
        } finally {
            remainingNanos -= System.nanoTime() - start
        }
    }

    private val PresetGenerationParameter.key get() = if (this == OUTPUT_LIMIT) "max_tokens" else sourceKey

    private fun encode(input: SPresetRequest) = buildJsonObject {
        fixed.forEach { (key, value) -> put(key, value) }
        put("messages", SPresetMessages.encode(input.messages))
        PresetTools(input.tools, input.toolChoice).toWire().forEach { (key, value) -> put(key, value) }
        put("custom_prompt_post_processing", input.mode.orEmpty())
        put("stop", JsonArray(input.stop.map { JsonPrimitive(it) }))
        with(input.settings) {
            fun field(parameter: PresetGenerationParameter, value: JsonPrimitive) {
                if (isEnabled(parameter) && value != JsonNull) put(parameter.key, value)
            }
            field(OUTPUT_LIMIT, JsonPrimitive(input.outputLimit))
            field(TEMPERATURE, JsonPrimitive(temperature))
            field(TOP_P, JsonPrimitive(topP))
            field(TOP_K, JsonPrimitive(topK))
            field(TOP_A, JsonPrimitive(topA))
            field(MIN_P, JsonPrimitive(minP))
            field(REPETITION_PENALTY, JsonPrimitive(repetitionPenalty))
            field(FREQUENCY_PENALTY, JsonPrimitive(frequencyPenalty))
            field(PRESENCE_PENALTY, JsonPrimitive(presencePenalty))
            field(SEED, JsonPrimitive(seed))
            field(REASONING_EFFORT, JsonPrimitive(reasoningEffort.wireValue))
            field(VERBOSITY, JsonPrimitive(verbosity.wireValue))
        }
    }

    private fun decode(body: JsonObject, input: SPresetRequest): SPresetRequest {
        val settings = input.settings
        val allowed = fixed.keys + setOf("messages", "custom_prompt_post_processing", "stop", "tools", "tool_choice") +
            PresetGenerationParameter.entries.map { it.key }
        if (!allowed.containsAll(body.keys)) throw SPresetRequestFailure(Reason.UNSUPPORTED_FIELD)
        if (fixed.any { (key, value) -> body[key] != value }) throw SPresetRequestFailure(Reason.FIXED_FIELD)
        if (settings.disabledParameters.any { it.key in body }) throw SPresetRequestFailure(Reason.DISABLED_PARAMETER)
        val tools = try {
            val declarations = PresetTools.parse(body)
            require(input.consumeToolCalls || declarations.definitions.isEmpty())
            declarations
        } catch (_: Exception) {
            throw SPresetRequestFailure(Reason.TOOLS)
        }

        fun JsonElement.string() = jsonPrimitive.also { require(it.isString) }.content
        fun number(p: PresetGenerationParameter) = body[p.key]?.jsonPrimitive?.also { require(!it.isString) }
        fun decimal(p: PresetGenerationParameter, old: Double?) =
            if (!settings.isEnabled(p)) old else number(p)?.double?.also { require(it.isFinite()) }
        fun integer(p: PresetGenerationParameter, old: Int?) =
            if (!settings.isEnabled(p)) old else number(p)?.int
        val limit = requireNotNull(integer(OUTPUT_LIMIT, input.outputLimit))
        if (limit !in 1..input.outputLimit) throw SPresetRequestFailure(Reason.OUTPUT_LIMIT)
        val mode = body["custom_prompt_post_processing"]?.string()
        require(mode == null || mode in SUPPORTED_SPRESET_POST_MODES)
        val stop = when (val value = body["stop"]) {
            null -> emptyList()
            is JsonArray -> value.map { it.string() }
            else -> listOf(value.string())
        }
        require(stop.all { it.isNotEmpty() })
        val edited = settings.copy(
            maxOutputTokens = limit,
            temperature = decimal(TEMPERATURE, settings.temperature),
            topP = decimal(TOP_P, settings.topP),
            topK = integer(TOP_K, settings.topK),
            topA = decimal(TOP_A, settings.topA),
            minP = decimal(MIN_P, settings.minP),
            repetitionPenalty = decimal(REPETITION_PENALTY, settings.repetitionPenalty),
            frequencyPenalty = decimal(FREQUENCY_PENALTY, settings.frequencyPenalty),
            presencePenalty = decimal(PRESENCE_PENALTY, settings.presencePenalty),
            seed = integer(SEED, settings.seed),
            reasoningEffort = if (!settings.isEnabled(REASONING_EFFORT)) settings.reasoningEffort else
                PresetReasoningEffort.entries.single { it.wireValue == (body[REASONING_EFFORT.key]?.string() ?: "auto") },
            verbosity = if (!settings.isEnabled(VERBOSITY)) settings.verbosity else
                PresetVerbosity.entries.single { it.wireValue == (body[VERBOSITY.key]?.string() ?: "auto") },
        )
        return SPresetRequest(
            SPresetMessages.decode(body.getValue("messages"), input.messages, "spreset-final-request"),
            edited, limit, stop, mode, tools.definitions, tools.choice, input.consumeToolCalls,
        )
    }
}
