package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicRole
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicThinkingType
import io.github.zvensmoluya.modelgateway.gemini.GeminiContentRole
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionInputStep
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.ReplyOutputMode
import io.github.zvensmoluya.modelgateway.responses.toJson
import io.github.zvensmoluya.modelgateway.chat.toJson
import io.github.zvensmoluya.modelgateway.anthropic.toJson
import io.github.zvensmoluya.modelgateway.gemini.toJson
import kotlinx.serialization.json.*
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationSettings
import io.github.zvensmoluya.tavernplayer.content.PresetReasoningEffort
import io.github.zvensmoluya.tavernplayer.content.PresetVerbosity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationRequestMapperTest {
    @Test fun `reasoning details match serialized provider controls including budget and level fallbacks`() {
        fun checkRequest(protocol: ModelProtocol, model: String, effort: PresetReasoningEffort,
            vararg paths: String, note: Boolean = false) {
            val mapped = GenerationRequestMapper.map(connection(protocol, model), plan().copy(
                maxOutputTokens = 4096, generationSettings = PresetGenerationSettings(reasoningEffort = effort)))
            val body = when (mapped) {
                is PreparedGenerationRequest.Responses -> mapped.request.toJson()
                is PreparedGenerationRequest.Chat -> mapped.request.toJson()
                is PreparedGenerationRequest.Anthropic -> mapped.request.toJson()
                is PreparedGenerationRequest.Interactions -> mapped.request.toJson()
                is PreparedGenerationRequest.GenerateContent -> mapped.request.toJson()
            }
            val actual = requireNotNull(mapped.preview.reasoning)
            val expected = paths.associateWith { path ->
                path.split('.').fold<String, JsonElement>(body) { obj, field ->
                    obj.jsonObject.getValue(field)
                }.jsonPrimitive.content
            }
            assertEquals(expected, actual.parameters)
            assertEquals(note, actual.note != null)
        }
        for (level in listOf(PresetReasoningEffort.MIN, PresetReasoningEffort.NONE)) {
            checkRequest(ModelProtocol.OPENAI_RESPONSES, "model", level, "reasoning.effort")
        }
        checkRequest(ModelProtocol.OPENAI_RESPONSES, "model", PresetReasoningEffort.AUTO)
        checkRequest(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "model", PresetReasoningEffort.LOW, "reasoning_effort")
        checkRequest(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "model", PresetReasoningEffort.NONE, note = true)
        checkRequest(ModelProtocol.ANTHROPIC_MESSAGES, "claude-opus-4-7", PresetReasoningEffort.MAX,
            "thinking.type", "output_config.effort")
        checkRequest(ModelProtocol.ANTHROPIC_MESSAGES, "claude-3-7-sonnet", PresetReasoningEffort.LOW,
            "thinking.type", "thinking.budget_tokens")
        checkRequest(ModelProtocol.GEMINI_INTERACTIONS, "gemini-3-pro", PresetReasoningEffort.MEDIUM,
            "generation_config.thinking_level", note = true)
        checkRequest(ModelProtocol.GEMINI_GENERATE_CONTENT, "gemini-2.5-pro", PresetReasoningEffort.LOW,
            "generationConfig.thinkingConfig.thinkingBudget", "generationConfig.thinkingConfig.includeThoughts")
        checkRequest(ModelProtocol.GEMINI_GENERATE_CONTENT, "gemini-3-pro", PresetReasoningEffort.MIN,
            "generationConfig.thinkingConfig.thinkingLevel", "generationConfig.thinkingConfig.includeThoughts", note = true)
    }

    @Test fun `DeepSeek describes only the synthetic context call while thinking can be active`() {
        val connection = connection(ModelProtocol.OPENAI_RESPONSES, "deepseek-flash").copy(
            streamEndpoint = "https://api.deepseek.com/responses", replyOutputMode = ReplyOutputMode.READ_WRITE)
        val base = plan()
        fun request(target: StoredConnection = connection, settings: PresetGenerationSettings = base.generationSettings,
            transform: (GenerationPlan) -> GenerationPlan = { it }): PreparedGenerationRequest.Responses {
            val plan = base.copy(generationSettings = settings).withReplyOutput(target, false)
            return GenerationRequestMapper.map(target, transform(plan)) as PreparedGenerationRequest.Responses
        }
        val disabled = base.generationSettings.copy(reasoningEffort = PresetReasoningEffort.NONE)
        val inherited = disabled.copy(disabledParameters = setOf(PresetGenerationParameter.REASONING_EFFORT))
        for (settings in listOf(base.generationSettings, inherited,
            base.generationSettings.copy(reasoningEffort = PresetReasoningEffort.LOW))) {
            val mapped = request(settings = settings)
            val rows = mapped.request.toJson().getValue("input").jsonArray.map { it.jsonObject }
            assertEquals(listOf(null, "reasoning", "function_call", "function_call_output"),
                rows.map { it["type"]?.jsonPrimitive?.content })
            val note = rows[1].getValue("content").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("reasoning_text"), note["type"])
            assertEquals(JsonPrimitive("Context supplied by the client."), note["text"])
            assertEquals(rows[2]["call_id"], rows[3]["call_id"])
            assertEquals(note.getValue("text").jsonPrimitive.content,
                mapped.preview.captureStructure().single { it.title == "上下文封装说明" }.text)
        }
        assertNull(request().request.reasoning)
        assertEquals("none", request(settings = disabled).request.reasoning?.effort)
        val example = request { plan ->
            plan.copy(messages = plan.messages.map { it.copy(origin = PromptOrigin("example", emptyList())) })
        }
        for (mapped in listOf(request(settings = disabled), example,
            request(connection.copy(replyOutputMode = ReplyOutputMode.TOOL)),
            request(connection.copy(streamEndpoint = "https://api.deepseek.com.example.org/responses")))) {
            val input = mapped.request.toJson().getValue("input").jsonArray
            assertTrue(input.none { it.jsonObject["type"] == JsonPrimitive("reasoning") })
        }
    }

    @Test fun `Responses reply modes preserve controls and wrap context only for read write`() {
        val base = plan()
        val connection = connection(ModelProtocol.OPENAI_RESPONSES)
        fun map(plan: GenerationPlan) = GenerationRequestMapper.map(connection, plan) as PreparedGenerationRequest.Responses
        val original = map(base)
        assertTrue(base === base.withReplyOutput(connection, false))
        val tool = base.withReplyOutput(connection.copy(replyOutputMode = ReplyOutputMode.TOOL), false)
        val direct = map(tool)
        assertEquals(original.request.input, direct.request.input)
        assertEquals(original.request.instructions, direct.request.instructions)
        assertEquals(listOf("submit_response"), tool.tools.map { it.name })
        val pinned = PreparedMessage(MessageRole.SYSTEM, "state contract", PromptOrigin("assistant-state-contract", emptyList()))
        val wrapped = base.copy(messages = base.messages + pinned)
            .withReplyOutput(connection.copy(replyOutputMode = ReplyOutputMode.READ_WRITE), false)
        val read = map(wrapped)
        assertEquals(pinned.content, read.request.instructions)
        assertEquals(listOf("read_context", "submit_response"), wrapped.tools.map { it.name })
        val rows = read.request.toJson().getValue("input").jsonArray
        assertEquals(3, rows.size)
        val call = rows[1].jsonObject
        val result = rows[2].jsonObject
        assertEquals(JsonPrimitive("function_call"), call["type"])
        assertEquals(JsonPrimitive("read_context"), call["name"])
        assertEquals(JsonPrimitive("function_call_output"), result["type"])
        assertEquals(call["call_id"], result["call_id"])
        val payload = Json.parseToJsonElement(result.getValue("output").jsonPrimitive.content)
        assertEquals(SPresetMessages.encode(base.messages), payload.jsonObject["messages"])
        assertEquals(base.messages.map { it.content },
            read.preview.captureText(wrapped).filter { it.title.startsWith("工具读取") }.map { it.text })
        for ((plan, mapped) in listOf(tool to direct, wrapped to read)) {
            assertEquals("submit_response", plan.replyTextFunction)
            assertFalse(plan.nativeToolsEnabled)
            val body = mapped.request.toJson()
            assertEquals(JsonPrimitive("submit_response"), body.getValue("tool_choice").jsonObject["name"])
            assertEquals(JsonPrimitive(false), body["parallel_tool_calls"])
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive(512), body["max_output_tokens"])
            assertTrue(mapped.conservativeInputTokens() > original.conservativeInputTokens())
        }
    }

    @Test fun `reply modes defer to existing tooling and leave other protocols alone`() {
        val base = plan()
        val selected = connection(ModelProtocol.OPENAI_RESPONSES).copy(replyOutputMode = ReplyOutputMode.TOOL)
        val active = base.withReplyOutput(selected, false)
        for (existing in listOf(base.copy(nativeToolsEnabled = true), base.copy(tools = active.tools),
            base.copy(assistantPrefill = "intro"), active)) {
            val skipped = existing.withReplyOutput(selected, false)
            assertEquals("REPLY_OUTPUT_SKIPPED", skipped.diagnostics.last().code)
            assertEquals(existing, skipped.copy(diagnostics = existing.diagnostics))
        }
        assertTrue(base.withReplyOutput(selected, true).tools.isEmpty())
        for (protocol in ModelProtocol.entries - ModelProtocol.OPENAI_RESPONSES)
            assertTrue(base === base.withReplyOutput(selected.copy(protocol = protocol), false))
    }

    @Test fun `stop sequences follow provider support and report limits`() {
        val stops = List(6) { "end$it" }
        val plan = plan().copy(stopStrings = stops)
        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "gpt-4o"), plan)
            as PreparedGenerationRequest.Chat
        assertEquals(stops.take(4), chat.request.stopSequences)
        assertTrue(chat.preview.omittedPresetControls.any { it.control == "stop" })
        val unsupported = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "o4-mini"), plan)
            as PreparedGenerationRequest.Chat
        assertTrue(unsupported.request.stopSequences.isEmpty())
        val gemini = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), plan)
            as PreparedGenerationRequest.GenerateContent
        assertEquals(stops.take(5), gemini.request.stopSequences)
        val responses = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_RESPONSES), plan)
        assertTrue(responses.preview.omittedPresetControls.any { it.control == "stop" })
        for (protocol in ModelProtocol.entries) {
            val preview = GenerationRequestMapper.map(connection(protocol), plan.copy(stopStrings = emptyList())).preview
            assertFalse("stop" in preview.appliedPresetControls || preview.omittedPresetControls.any { it.control == "stop" })
        }
    }

    @Test fun `request reader preserves every adapters mapped text and source order`() {
        for (protocol in ModelProtocol.entries) {
            val initial = plan(prefill = "预填", reasoningAdapter = protocol.name)
            val plan = initial.copy(messages = initial.messages.mapIndexed { index, m ->
                m.copy(sources = listOf(ContextSource(0, "来源 $index")))
            })
            val preview = GenerationRequestMapper.map(connection(protocol), plan).preview
            val passages = preview.captureText(plan)
            assertEquals(protocol.name, plan.messages.indices.map { "来源 $it" }, passages.map { it.title }.filter { it.startsWith("来源") })
            val mapped = listOfNotNull(preview.systemInstruction) + preview.messages.map { it.content }
            assertEquals(protocol.name, mapped.joinToString(""), passages.joinToString("") { it.text })
            assertFalse(passages.any { it.text == "sig" })
        }
    }
    @Test
    fun `OpenAI adapters preserve structured roles and disable hosted state`() {
        val responses = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_RESPONSES), plan())
            as PreparedGenerationRequest.Responses
        assertEquals(listOf("user", "system", "assistant", "user"), responses.request.input.map { it.role.wire })
        assertEquals("system one\n\nsystem two", responses.request.instructions)
        assertEquals(responses.request.instructions, responses.preview.systemInstruction)
        assertNull(responses.request.previousResponseId)
        assertEquals(false, responses.request.store)
        assertFalse(responses.preview.usesHostedState)

        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), plan())
            as PreparedGenerationRequest.Chat
        assertEquals(listOf("system", "system", "user", "system", "assistant", "user"), chat.request.messages.map { it.role.wire })
        assertEquals(false, chat.request.store)
        assertEquals(512, chat.request.maxCompletionTokens)
    }

    @Test
    fun `Responses gives the Player owned state contract top level authority`() {
        val base = plan()
        val contract = PreparedMessage(
            role = MessageRole.SYSTEM,
            content = "player state contract",
            origin = PromptOrigin("assistant-state-contract", listOf("assistantStateContract")),
        )
        val state = PreparedMessage(
            role = MessageRole.SYSTEM,
            content = "player current state",
            origin = PromptOrigin("conversation-state", listOf("conversationState")),
        )
        val prepared = GenerationRequestMapper.map(
            connection(ModelProtocol.OPENAI_RESPONSES),
            base.copy(messages = base.messages.toMutableList().apply {
                add(2, state)
                add(3, contract)
            }),
        ) as PreparedGenerationRequest.Responses

        assertEquals("player current state\n\nplayer state contract", prepared.request.instructions)
        assertFalse(prepared.request.input.any { it.text == "player state contract" })
        assertFalse(prepared.request.input.any { it.text == "player current state" })
        assertEquals(
            listOf("developer", "developer", "user", "developer", "assistant", "user"),
            prepared.request.input.map { it.role.wire },
        )
        assertEquals(prepared.request.instructions, prepared.preview.systemInstruction)
        assertEquals(listOf("对话状态", "状态更新指令"), prepared.preview.captureText(base).take(2).map { it.title })
    }

    @Test
    fun `Anthropic extracts leading system converts later system and applies prefill`() {
        val prepared = GenerationRequestMapper.map(
            connection(ModelProtocol.ANTHROPIC_MESSAGES),
            plan(prefill = "米拉："),
        ) as PreparedGenerationRequest.Anthropic

        assertEquals("system one\n\nsystem two", prepared.request.system)
        assertEquals(
            listOf(AnthropicRole.USER, AnthropicRole.ASSISTANT, AnthropicRole.USER, AnthropicRole.ASSISTANT),
            prepared.request.messages.map { it.role },
        )
        assertEquals("user one\n\nlate system", prepared.request.messages[0].text)
        assertEquals("米拉：", prepared.request.messages.last().text)
        assertTrue(prepared.preview.assistantPrefillApplied)
    }

    @Test
    fun `Gemini adapters extract system and replay only matching signatures`() {
        val generate = GenerationRequestMapper.map(
            connection(ModelProtocol.GEMINI_GENERATE_CONTENT),
            plan(reasoningAdapter = ModelProtocol.GEMINI_GENERATE_CONTENT.name),
        ) as PreparedGenerationRequest.GenerateContent
        assertEquals("system one\n\nsystem two", generate.request.systemInstruction)
        assertEquals(listOf(GeminiContentRole.USER, GeminiContentRole.MODEL, GeminiContentRole.USER), generate.request.contents.map { it.role })
        assertEquals("sig", generate.request.contents[1].thoughtSignature)
        assertNull(generate.request.previousStateForTest())

        val interactions = GenerationRequestMapper.map(
            connection(ModelProtocol.GEMINI_INTERACTIONS),
            plan(reasoningAdapter = ModelProtocol.GEMINI_INTERACTIONS.name),
        ) as PreparedGenerationRequest.Interactions
        assertEquals("system one\n\nsystem two", interactions.request.systemInstruction)
        assertTrue(interactions.request.input.any { it is GeminiInteractionInputStep.Thought && it.signature == "sig" })
        assertNull(interactions.request.previousInteractionId)
        assertEquals(false, interactions.request.store)

        val switched = GenerationRequestMapper.map(
            connection(ModelProtocol.GEMINI_INTERACTIONS),
            plan(reasoningAdapter = ModelProtocol.GEMINI_GENERATE_CONTENT.name),
        ) as PreparedGenerationRequest.Interactions
        assertFalse(switched.request.input.any { it is GeminiInteractionInputStep.Thought })
    }

    @Test
    fun `unsupported assistant prefill is omitted and diagnosed without blocking generation`() {
        listOf(
            ModelProtocol.OPENAI_RESPONSES,
            ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            ModelProtocol.GEMINI_INTERACTIONS,
            ModelProtocol.GEMINI_GENERATE_CONTENT,
        ).forEach { protocol ->
            val prepared = GenerationRequestMapper.map(connection(protocol), plan(prefill = "prefix"))
            assertFalse(prepared.preview.assistantPrefillApplied)
            assertTrue(prepared.preview.omittedPresetControls.any { it.control == "assistant_prefill" })
        }
    }

    @Test
    fun `five protocol adapters map supported controls and diagnose every meaningful omission`() {
        val tuned = plan().copy(
            maxOutputTokens = 4_096,
            generationSettings = PresetGenerationSettings(
                maxContextTokens = 8_192,
                maxOutputTokens = 4_096,
                temperature = 0.7,
                topP = 0.8,
                topK = 32,
                topA = 0.2,
                minP = 0.1,
                repetitionPenalty = 1.1,
                frequencyPenalty = 0.2,
                presencePenalty = -0.1,
                seed = 42,
                reasoningEffort = PresetReasoningEffort.HIGH,
                verbosity = PresetVerbosity.HIGH,
            ),
        )

        val responses = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_RESPONSES), tuned)
            as PreparedGenerationRequest.Responses
        assertEquals(0.7, responses.request.temperature)
        assertEquals(0.8, responses.request.topP)
        assertEquals("high", responses.request.reasoning?.effort)
        assertEquals("high", responses.request.text?.verbosity)
        assertTrue(responses.preview.omittedPresetControls.any { it.control == "seed" })

        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), tuned)
            as PreparedGenerationRequest.Chat
        assertEquals(0.2, chat.request.frequencyPenalty)
        assertEquals(-0.1, chat.request.presencePenalty)
        assertEquals(42, chat.request.seed)
        assertEquals("high", chat.request.reasoningEffort)
        assertEquals("high", chat.request.verbosity)

        val anthropic = GenerationRequestMapper.map(
            connection(ModelProtocol.ANTHROPIC_MESSAGES, "claude-opus-4-7"),
            tuned,
        ) as PreparedGenerationRequest.Anthropic
        assertEquals(AnthropicThinkingType.ADAPTIVE, anthropic.request.thinking?.type)
        assertEquals("high", anthropic.request.outputConfig?.effort)
        assertNull(anthropic.request.temperature)
        assertTrue(anthropic.preview.omittedPresetControls.any { it.control == "temperature" })

        val interactions = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_INTERACTIONS), tuned)
            as PreparedGenerationRequest.Interactions
        assertEquals(42, interactions.request.seed)
        assertEquals("high", interactions.request.thinkingLevel)
        assertTrue(interactions.preview.omittedPresetControls.any { it.control == "temperature" })

        val generate = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), tuned)
            as PreparedGenerationRequest.GenerateContent
        assertEquals(0.7, generate.request.temperature)
        assertEquals(32, generate.request.topK)
        assertEquals(42, generate.request.seed)
        assertEquals("high", generate.request.thinking?.thinkingLevel)

        listOf(responses, chat, anthropic, interactions, generate).forEach { prepared ->
            assertTrue(prepared.preview.appliedPresetControls.contains("output_limit"))
            assertTrue(prepared.preview.omittedPresetControls.any { it.control == "top_a" })
            assertTrue(prepared.preview.omittedPresetControls.any { it.control == "min_p" })
            assertTrue(prepared.preview.omittedPresetControls.any { it.control == "repetition_penalty" })
            assertFalse(prepared.preview.usesHostedState)
            assertEquals(false, prepared.preview.store)
        }
    }

    @Test
    fun `OpenAI compatible adapters forward explicit protocol-native controls without a model allowlist`() {
        val tuned = plan().copy(
            generationSettings = plan().generationSettings.copy(
                reasoningEffort = PresetReasoningEffort.MAX,
                verbosity = PresetVerbosity.LOW,
            ),
        )

        val chat = GenerationRequestMapper.map(
            connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "custom-model"),
            tuned,
        ) as PreparedGenerationRequest.Chat

        assertEquals("max", chat.request.reasoningEffort)
        assertEquals("low", chat.request.verbosity)
        assertTrue(chat.preview.appliedPresetControls.contains("reasoning_effort"))
        assertTrue(chat.preview.appliedPresetControls.contains("verbosity"))

        val responses = GenerationRequestMapper.map(
            connection(ModelProtocol.OPENAI_RESPONSES, "custom-model"),
            tuned.copy(
                generationSettings = tuned.generationSettings.copy(reasoningEffort = PresetReasoningEffort.MIN),
            ),
        ) as PreparedGenerationRequest.Responses

        assertEquals("minimal", responses.request.reasoning?.effort)
        assertNull(responses.request.reasoning?.summary)
        assertEquals("low", responses.request.text?.verbosity)
        assertTrue(responses.preview.appliedPresetControls.contains("reasoning_effort"))
        assertTrue(responses.preview.appliedPresetControls.contains("verbosity"))
    }

    @Test
    fun `explicit off sends none only on Responses while disabled or auto sends no reasoning field`() {
        val base = plan()
        val off = base.generationSettings.copy(reasoningEffort = PresetReasoningEffort.NONE)
        fun body(settings: PresetGenerationSettings): JsonObject {
            val request = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_RESPONSES),
                base.copy(generationSettings = settings)) as PreparedGenerationRequest.Responses
            return request.request.toJson()
        }
        assertEquals("none", body(off).getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertFalse("reasoning" in body(base.generationSettings))
        assertFalse("reasoning" in body(off.withEnabled(PresetGenerationParameter.REASONING_EFFORT, false)))

        val tuned = base.copy(generationSettings = off)
        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), tuned)
            as PreparedGenerationRequest.Chat
        val claude = GenerationRequestMapper.map(connection(ModelProtocol.ANTHROPIC_MESSAGES, "claude-opus-4-7"), tuned)
            as PreparedGenerationRequest.Anthropic
        val interactions = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_INTERACTIONS), tuned)
            as PreparedGenerationRequest.Interactions
        val gemini = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), tuned)
            as PreparedGenerationRequest.GenerateContent
        assertNull(chat.request.reasoningEffort)
        assertNull(claude.request.thinking)
        assertNull(claude.request.outputConfig)
        assertNull(interactions.request.thinkingLevel)
        assertNull(gemini.request.thinking)
        listOf(chat, claude, interactions, gemini).forEach { prepared ->
            assertFalse("reasoning_effort" in prepared.preview.appliedPresetControls)
            assertTrue(prepared.preview.omittedPresetControls.any { it.control == "reasoning_effort" })
        }
    }

    @Test
    fun `disabled preset request controls are unplugged before provider capability mapping`() {
        val settings = plan().generationSettings.copy(
            temperature = 0.4,
            topP = 0.7,
            seed = 42,
            reasoningEffort = PresetReasoningEffort.HIGH,
            topA = 0.2,
            disabledParameters = setOf(
                PresetGenerationParameter.OUTPUT_LIMIT,
                PresetGenerationParameter.TEMPERATURE,
                PresetGenerationParameter.TOP_P,
                PresetGenerationParameter.SEED,
                PresetGenerationParameter.REASONING_EFFORT,
                PresetGenerationParameter.TOP_A,
            ),
        )
        val disabled = plan().copy(generationSettings = settings)

        val responses = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_RESPONSES), disabled)
            as PreparedGenerationRequest.Responses
        assertNull(responses.request.maxOutputTokens)
        assertNull(responses.request.temperature)
        assertNull(responses.request.topP)
        assertNull(responses.request.reasoning)
        assertNull(responses.preview.maxOutputTokens)
        assertFalse(responses.preview.appliedPresetControls.contains("output_limit"))
        assertFalse(responses.preview.omittedPresetControls.any { it.control == "top_a" })

        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), disabled)
            as PreparedGenerationRequest.Chat
        assertNull(chat.request.maxCompletionTokens)
        assertNull(chat.request.temperature)
        assertNull(chat.request.topP)
        assertNull(chat.request.seed)
        assertNull(chat.request.reasoningEffort)

        val anthropic = GenerationRequestMapper.map(connection(ModelProtocol.ANTHROPIC_MESSAGES), disabled)
            as PreparedGenerationRequest.Anthropic
        assertEquals(disabled.maxOutputTokens, anthropic.request.maxTokens)
        assertEquals(disabled.maxOutputTokens, anthropic.preview.maxOutputTokens)
        assertTrue(anthropic.preview.omittedPresetControls.any { it.control == "output_limit" })

        val interactions = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_INTERACTIONS), disabled)
            as PreparedGenerationRequest.Interactions
        assertNull(interactions.request.maxOutputTokens)
        assertNull(interactions.request.seed)

        val generate = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), disabled)
            as PreparedGenerationRequest.GenerateContent
        assertNull(generate.request.maxOutputTokens)
        assertNull(generate.request.temperature)
        assertNull(generate.request.topP)
        assertNull(generate.request.seed)
        assertNull(generate.request.thinking)
    }

    @Test
    fun `GenerateContent rejects multiple matching signatures`() {
        val message = plan(reasoningAdapter = ModelProtocol.GEMINI_GENERATE_CONTENT.name).messages[4]
        val invalid = plan().copy(
            messages = plan().messages.toMutableList().also {
                it[4] = message.copy(
                    reasoning = listOf(ReasoningBlock(signature = "one"), ReasoningBlock(signature = "two")),
                )
            },
        )

        assertThrows(GatewayException.Configuration::class.java) {
            GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), invalid)
        }
    }

    private fun plan(
        prefill: String = "",
        reasoningAdapter: String? = ModelProtocol.GEMINI_INTERACTIONS.name,
    ) = GenerationPlan(
        messages = listOf(
            message(MessageRole.SYSTEM, "system one"),
            message(MessageRole.SYSTEM, "system two"),
            message(MessageRole.USER, "user one"),
            message(MessageRole.SYSTEM, "late system"),
            message(
                role = MessageRole.ASSISTANT,
                content = "assistant one",
                reasoning = listOf(ReasoningBlock("summary", "sig")),
                adapterId = reasoningAdapter,
            ),
            message(MessageRole.USER, "user two"),
        ),
        maxOutputTokens = 512,
        declaredContextTokens = 8_192,
        assistantPrefill = prefill,
        presetId = "preset",
        presetName = "Preset",
        presetContentSha256 = "fingerprint",
        generationSettings = PresetGenerationSettings(
            maxContextTokens = 8_192,
            maxOutputTokens = 512,
        ),
        diagnostics = emptyList(),
        trace = emptyList(),
    )

    private fun message(
        role: MessageRole,
        content: String,
        reasoning: List<ReasoningBlock> = emptyList(),
        adapterId: String? = null,
    ) = PreparedMessage(
        role = role,
        content = content,
        origin = PromptOrigin("test", listOf(content)),
        reasoning = reasoning,
        adapterId = adapterId,
    )

    private fun connection(
        protocol: ModelProtocol,
        model: String = when (protocol) {
            ModelProtocol.OPENAI_RESPONSES, ModelProtocol.OPENAI_CHAT_COMPLETIONS -> "gpt-5.6"
            ModelProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5-20250929"
            ModelProtocol.GEMINI_INTERACTIONS, ModelProtocol.GEMINI_GENERATE_CONTENT -> "gemini-3-flash-preview"
        },
    ) = StoredConnection(
        id = protocol.name,
        name = protocol.name,
        templateId = protocol.name,
        protocol = protocol,
        apiAddress = "https://example.com",
        streamEndpoint = "https://example.com/stream",
        catalogEndpoint = null,
        authScheme = AuthScheme.NONE,
        credentialRef = null,
        approvedOrigins = emptySet(),
        selectedModel = model,
        modelCache = ModelCache(),
    )
}

// The request has no hosted-state field; this helper keeps that invariant explicit in the test.
private fun io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentRequest.previousStateForTest(): Nothing? = null
