package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.anthropic.AnthropicMessage
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicMessagesAccumulator
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicMessagesEvent
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicMessagesRequest
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicOutputConfig
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicRole
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicThinking
import io.github.zvensmoluya.modelgateway.anthropic.AnthropicThinkingType
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsAccumulator
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsEvent
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsRequest
import io.github.zvensmoluya.modelgateway.chat.ChatMessage
import io.github.zvensmoluya.modelgateway.chat.ChatRole
import io.github.zvensmoluya.modelgateway.gemini.GeminiContent
import io.github.zvensmoluya.modelgateway.gemini.GeminiContentRole
import io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentAccumulator
import io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentEvent
import io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentRequest
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionInputStep
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionsAccumulator
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionsEvent
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionsRequest
import io.github.zvensmoluya.modelgateway.gemini.GeminiThinkingConfig
import io.github.zvensmoluya.modelgateway.responses.ResponsesAccumulator
import io.github.zvensmoluya.modelgateway.responses.ResponsesEvent
import io.github.zvensmoluya.modelgateway.responses.ResponsesInputMessage
import io.github.zvensmoluya.modelgateway.responses.ResponsesReasoning
import io.github.zvensmoluya.modelgateway.responses.ResponsesRequest
import io.github.zvensmoluya.modelgateway.responses.ResponsesRole
import io.github.zvensmoluya.modelgateway.responses.ResponsesTextConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolClientsTest {
    @Test fun `http errors distinguish context overflow from quota and output limits`() = runBlocking {
        HttpsTestServer().use { test ->
            val client = test.gateway().chatCompletions
            val target = test.target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions")
            val request = ChatCompletionsRequest("custom", listOf(ChatMessage(ChatRole.USER, "hi")))
            suspend fun error(code: Int, diagnostic: String): GatewayException.HttpFailure {
                test.enqueueSse(diagnostic, code)
                return runCatching { client.stream(target, request).toList() }.exceptionOrNull() as GatewayException.HttpFailure
            }
            assertTrue(error(400, """{"error":{"code":"context_length_exceeded"}}""").isContextLimit)
            assertTrue(error(400, "prompt is too long: 1025 tokens > 1024 maximum").isContextLimit)
            assertTrue(error(400, "The input token count (8193) exceeds the maximum number of tokens allowed (8192).").isContextLimit)
            assertTrue(error(400, "Your input exceeds the context window of this model.").isContextLimit)
            assertTrue(error(400, "已超出模型上下文上限").isContextLimit)
            assertFalse(error(400, "max_tokens exceeds the maximum output token limit").isContextLimit)
            assertFalse(error(402, "This request requires more credits, or fewer max_tokens").isContextLimit)
            assertFalse(error(429, "Input token count exceeds the rate limit per minute").isContextLimit)
            assertFalse(error(413, "Request entity too large").isContextLimit)
        }
    }

    @Test fun `all streaming clients preserve context errors even without a useful message`() = runBlocking {
        HttpsTestServer().use { test ->
            val gateway = test.gateway()
            test.enqueueSse("""data: {"type":"response.failed","response":{"error":{"code":"context_length_exceeded","message":"invalid request"}}}""")
            val responses = gateway.responses.stream(test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses"),
                ResponsesRequest("custom", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))))
                .toList().single() as ResponsesEvent.Failed
            assertTrue(GatewayException.Protocol(checkNotNull(responses.message)).isContextLimit)

            test.enqueueSse("""data: {"code":"context_length_exceeded"}""")
            val chat = runCatching {
                gateway.chatCompletions.stream(test.target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions"),
                    ChatCompletionsRequest("custom", listOf(ChatMessage(ChatRole.USER, "hi")))).toList()
            }.exceptionOrNull()
            assertTrue(chat is GatewayException.Protocol && chat.isContextLimit)

            test.enqueueSse("""data: {"type":"error","error":{"type":"prompt_too_long"}}""")
            val anthropic = gateway.anthropicMessages.stream(test.target(ModelProtocol.ANTHROPIC_MESSAGES, "/v1/messages", AuthScheme.X_API_KEY),
                AnthropicMessagesRequest("custom", listOf(AnthropicMessage(AnthropicRole.USER, "hi")), 128))
                .toList().single() as AnthropicMessagesEvent.Failed
            assertTrue(GatewayException.Protocol(checkNotNull(anthropic.message)).isContextLimit)

            test.enqueueSse("""data: {"event_type":"interaction.failed","interaction":{"error":{"code":"input_too_long"}}}""")
            val interactions = gateway.geminiInteractions.stream(
                test.target(ModelProtocol.GEMINI_INTERACTIONS, "/v1beta/interactions", AuthScheme.X_GOOG_API_KEY),
                GeminiInteractionsRequest("custom", listOf(GeminiInteractionInputStep.UserInput("hi"))))
                .toList().single() as GeminiInteractionsEvent.Failed
            assertTrue(GatewayException.Protocol(checkNotNull(interactions.message)).isContextLimit)

            test.enqueueSse("""data: {"error":{"code":400,"status":"INPUT_TOKEN_LIMIT_EXCEEDED"}}""")
            val content = runCatching {
                gateway.geminiGenerateContent.stream(
                    test.target(ModelProtocol.GEMINI_GENERATE_CONTENT, "/v1beta/models/{model}:streamGenerateContent?alt=sse", AuthScheme.X_GOOG_API_KEY),
                    GeminiGenerateContentRequest("custom", listOf(GeminiContent(GeminiContentRole.USER, "hi")))).toList()
            }.exceptionOrNull()
            assertTrue(content is GatewayException.Protocol && content.isContextLimit)
        }
    }

    @Test fun `an incomplete interaction exposes context finish reasons without treating output caps as context errors`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""data: {"event_type":"interaction.completed","interaction":{"status":"incomplete","incomplete_details":{"reason":"MODEL_CONTEXT_WINDOW_EXCEEDED"}}}""")
            val event = test.gateway().geminiInteractions.stream(
                test.target(ModelProtocol.GEMINI_INTERACTIONS, "/v1beta/interactions", AuthScheme.X_GOOG_API_KEY),
                GeminiInteractionsRequest("custom", listOf(GeminiInteractionInputStep.UserInput("hi"))))
                .toList().single() as GeminiInteractionsEvent.Finished
            assertEquals("incomplete", event.status)
            assertTrue(GatewayException.isContextLimitReason(event.reason))
            assertFalse(GatewayException.isContextLimitReason("max_tokens"))
            assertFalse(GatewayException.isContextLimitReason("length"))
            assertFalse(GatewayException.isContextLimitReason(null))
        }
    }

    @Test fun `responses exposes the reason for incomplete output separately from status`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}

            """)
            val event = test.gateway().responses.stream(test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses"),
                ResponsesRequest("test", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))))
                .toList().filterIsInstance<ResponsesEvent.Finished>().single()
            assertEquals("incomplete", event.status)
            assertEquals("max_output_tokens", event.reason)
        }
    }

    @Test
    fun `responses preserves text reasoning usage finish and unknown events`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                event: response.created
                data: {"type":"response.created","response":{"id":"resp_1"}}

                event: response.reasoning_summary_text.delta
                data: {"type":"response.reasoning_summary_text.delta","delta":"think "}

                event: response.output_text.delta
                data: {"type":"response.output_text.delta","delta":"hello"}

                event: response.future
                data: {"type":"response.future","value":1}

                event: response.completed
                data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","usage":{"input_tokens":2,"output_tokens":3,"total_tokens":5,"output_tokens_details":{"reasoning_tokens":1}}}}

                """,
            )
            val gateway = test.gateway()
            val target = test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses")
            val events = gateway.responses.stream(
                target,
                ResponsesRequest(
                    model = "gpt-test",
                    input = listOf(ResponsesInputMessage(ResponsesRole.USER, "hi")),
                    instructions = "system",
                    maxOutputTokens = 512,
                    previousResponseId = "resp_0",
                    reasoning = ResponsesReasoning(effort = "high", summary = "auto"),
                    text = ResponsesTextConfig(verbosity = "high"),
                    temperature = 0.7,
                    topP = 0.9,
                    store = false,
                ),
            ).toList()

            val accumulator = ResponsesAccumulator().also { value -> events.forEach(value::accept) }
            val result = accumulator.result()
            assertEquals("hello", result.outputText)
            assertEquals("think ", result.reasoningSummary)
            assertEquals(5L, result.usage?.totalTokens)
            assertEquals(1L, result.usage?.reasoningOutputTokens)
            assertEquals("completed", result.status)
            assertEquals(1, result.unknownEventCount)
            assertTrue(events.filterIsInstance<ResponsesEvent.Unknown>().single().raw.containsKey("value"))

            val request = test.server.takeRequest()
            assertEquals("Bearer test-secret", request.headers["Authorization"])
            val body = Json.parseToJsonElement(requireNotNull(request.body).utf8()).jsonObject
            assertEquals("false", body["store"].toString())
            assertEquals("512", body["max_output_tokens"].toString())
            assertEquals("0.7", body["temperature"].toString())
            assertEquals("0.9", body["top_p"].toString())
            assertEquals("\"high\"", body["text"]!!.jsonObject["verbosity"].toString())
        }
    }

    @Test
    fun `chat stream error after text reaches the caller without dropping the preceding delta`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"choices":[{"delta":{"content":"portion"}}]}

                data: {"error":{"message":"stream closed by provider"}}

            """)
            val events = mutableListOf<ChatCompletionsEvent>()
            val failure = runCatching {
                test.gateway().chatCompletions.stream(
                    test.target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions"),
                    ChatCompletionsRequest("chat-model", listOf(ChatMessage(ChatRole.USER, "hi")))
                ).toList(events)
            }.exceptionOrNull()
            assertTrue(failure is GatewayException.Protocol)
            assertEquals("stream closed by provider", failure?.message)
            assertEquals("portion", events.filterIsInstance<ChatCompletionsEvent.TextDelta>().single().text)
        }
    }

    @Test
    fun `chat completions sends native fields and accumulates chunks`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                data: {"id":"chat_1","choices":[{"delta":{"content":"hel","reasoning_content":"why "},"finish_reason":null}]}

                data: {"id":"chat_1","choices":[{"delta":{"content":"lo"},"finish_reason":"stop"}]}

                data: {"id":"chat_1","choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}

                data: [DONE]

                """,
            )
            val gateway = test.gateway()
            val events = gateway.chatCompletions.stream(
                test.target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions"),
                ChatCompletionsRequest(
                    stopSequences = listOf("END", "\nUser:"),
                    model = "chat-model",
                    messages = listOf(
                        ChatMessage(ChatRole.SYSTEM, "system"),
                        ChatMessage(ChatRole.USER, "hi", name = "Traveler"),
                    ),
                    maxCompletionTokens = 512,
                    reasoningEffort = "low",
                    verbosity = "high",
                    temperature = 0.6,
                    topP = 0.8,
                    frequencyPenalty = 0.2,
                    presencePenalty = -0.1,
                    seed = 42,
                    store = false,
                ),
            ).toList()
            val result = ChatCompletionsAccumulator().also { a -> events.forEach(a::accept) }.result()
            assertEquals("hello", result.content)
            assertEquals("why ", result.reasoningContent)
            assertEquals("stop", result.finishReason)
            assertEquals(6L, result.usage?.totalTokens)
            assertTrue(events.any { it is ChatCompletionsEvent.Usage })
            val body = Json.parseToJsonElement(requireNotNull(test.server.takeRequest().body).utf8()).jsonObject
            assertEquals("true", body["stream"].toString())
            assertTrue(body.containsKey("max_completion_tokens"))
            assertEquals("""["END","\nUser:"]""", body["stop"].toString())
            assertFalse(body.containsKey("max_tokens"))
            assertEquals("1", body["n"].toString())
            assertEquals("42", body["seed"].toString())
            assertEquals("0.2", body["frequency_penalty"].toString())
            assertEquals("\"Traveler\"", body["messages"]!!.let { it as kotlinx.serialization.json.JsonArray }[1].jsonObject["name"].toString())
        }
    }

    @Test
    fun `anthropic keeps thinking signature usage and protocol header separate`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_1","usage":{"input_tokens":8,"output_tokens":0}}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"reason"}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"type":"signature_delta","signature":"sig"}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"answer"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                event: message_stop
                data: {"type":"message_stop"}

                """,
            )
            val gateway = test.gateway()
            val events = gateway.anthropicMessages.stream(
                test.target(ModelProtocol.ANTHROPIC_MESSAGES, "/v1/messages", AuthScheme.X_API_KEY),
                AnthropicMessagesRequest(
                    stopSequences = listOf("END"),
                    model = "claude-test",
                    system = "system",
                    messages = listOf(AnthropicMessage(AnthropicRole.USER, "hi")),
                    maxTokens = 512,
                    thinking = AnthropicThinking(AnthropicThinkingType.ADAPTIVE),
                    outputConfig = AnthropicOutputConfig("high"),
                    temperature = 0.8,
                    topP = 0.9,
                    topK = 40,
                ),
            ).toList()
            val result = AnthropicMessagesAccumulator().also { a -> events.forEach(a::accept) }.result()
            assertEquals("answer", result.text)
            assertEquals("reason", result.thinking)
            assertEquals(listOf("sig"), result.thinkingSignatures)
            assertEquals(8L, result.usage?.inputTokens)
            assertEquals(3L, result.usage?.outputTokens)
            assertEquals("end_turn", result.stopReason)
            val request = test.server.takeRequest()
            assertEquals("test-secret", request.headers["x-api-key"])
            assertEquals("2023-06-01", request.headers["anthropic-version"])
            val body = Json.parseToJsonElement(requireNotNull(request.body).utf8()).jsonObject
            assertEquals("\"adaptive\"", body["thinking"]!!.jsonObject["type"].toString())
            assertEquals("\"high\"", body["output_config"]!!.jsonObject["effort"].toString())
            assertEquals("40", body["top_k"].toString())
            assertEquals("""["END"]""", body["stop_sequences"].toString())
        }
    }

    @Test
    fun `gemini interactions uses native steps and event types`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                event: interaction.created
                data: {"interaction":{"id":"int_1","status":"in_progress"},"event_type":"interaction.created"}

                event: step.start
                data: {"index":0,"step":{"type":"thought"},"event_type":"step.start"}

                event: step.delta
                data: {"index":0,"delta":{"text":"summary","type":"thought_summary"},"event_type":"step.delta"}

                event: step.delta
                data: {"index":0,"delta":{"signature":"sig","type":"thought_signature"},"event_type":"step.delta"}

                event: step.delta
                data: {"index":1,"delta":{"text":"answer","type":"text"},"event_type":"step.delta"}

                event: interaction.completed
                data: {"interaction":{"id":"int_1","status":"completed","usage":{"total_input_tokens":5,"total_output_tokens":2,"total_tokens":7}},"event_type":"interaction.completed"}

                """,
            )
            val gateway = test.gateway()
            val events = gateway.geminiInteractions.stream(
                test.target(ModelProtocol.GEMINI_INTERACTIONS, "/v1beta/interactions", AuthScheme.X_GOOG_API_KEY),
                GeminiInteractionsRequest(
                    stopSequences = listOf("END"),
                    model = "gemini-test",
                    input = listOf(
                        GeminiInteractionInputStep.UserInput("hi"),
                        GeminiInteractionInputStep.Thought("previous-signature"),
                    ),
                    systemInstruction = "system",
                    maxOutputTokens = 512,
                    seed = 7,
                    thinkingLevel = "high",
                    store = false,
                ),
            ).toList()
            val result = GeminiInteractionsAccumulator().also { a -> events.forEach(a::accept) }.result()
            assertEquals("answer", result.outputText)
            assertEquals("summary", result.thoughtSummary)
            assertEquals(listOf("sig"), result.thoughtSignatures)
            assertEquals("int_1", result.interactionId)
            assertEquals("completed", result.status)
            assertEquals(7L, result.usage?.totalTokens)
            assertTrue(events.any { it is GeminiInteractionsEvent.StepStarted })
            val request = test.server.takeRequest()
            assertEquals("test-secret", request.headers["x-goog-api-key"])
            val body = Json.parseToJsonElement(requireNotNull(request.body).utf8()).jsonObject
            assertTrue(body.containsKey("generation_config"))
            assertEquals("""["END"]""", body["generation_config"]!!.jsonObject["stop_sequences"].toString())
            assertEquals("false", body["store"].toString())
            assertEquals("7", body["generation_config"]!!.jsonObject["seed"].toString())
            assertEquals("\"high\"", body["generation_config"]!!.jsonObject["thinking_level"].toString())
        }
    }

    @Test
    fun `generate content resolves model placeholder and separates thoughts signatures`() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse(
                """
                data: {"candidates":[{"content":{"parts":[{"text":"reason","thought":true},{"thoughtSignature":"sig"},{"text":"answer"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":6,"candidatesTokenCount":4,"thoughtsTokenCount":2,"totalTokenCount":10}}

                """,
            )
            val gateway = test.gateway()
            val base = test.server.url("/v1beta/models/placeholder:streamGenerateContent?alt=sse").toString()
                .replace("placeholder", "{model}")
            val target = ConnectionTarget(
                protocol = ModelProtocol.GEMINI_GENERATE_CONTENT,
                streamEndpoint = base,
                authScheme = AuthScheme.QUERY_KEY,
                credentialRef = "credential",
                authorizedOrigins = setOf(EndpointRules.origin(test.server.url("/"))),
            )
            val events = gateway.geminiGenerateContent.stream(
                target,
                GeminiGenerateContentRequest(
                    stopSequences = listOf("END"),
                    model = "models/gemini-test",
                    contents = listOf(GeminiContent(GeminiContentRole.USER, "hi", "old-sig")),
                    systemInstruction = "system",
                    maxOutputTokens = 512,
                    temperature = 0.7,
                    topP = 0.8,
                    topK = 32,
                    seed = 9,
                    frequencyPenalty = 0.1,
                    presencePenalty = -0.2,
                    thinking = GeminiThinkingConfig(includeThoughts = true),
                ),
            ).toList()
            val result = GeminiGenerateContentAccumulator().also { a -> events.forEach(a::accept) }.result()
            assertEquals("answer", result.text)
            assertEquals("reason", result.thoughts)
            assertEquals(listOf("sig"), result.thoughtSignatures)
            assertEquals("STOP", result.finishReason)
            assertEquals(2L, result.usage?.thoughtsTokenCount)
            assertTrue(events.any { it is GeminiGenerateContentEvent.Signature })
            val request = test.server.takeRequest()
            assertTrue(request.target.startsWith("/v1beta/models/gemini-test:streamGenerateContent?"))
            assertTrue(request.target.contains("key=test-secret"))
            val body = Json.parseToJsonElement(requireNotNull(request.body).utf8()).jsonObject
            val config = body["generationConfig"]!!.jsonObject
            assertFalse(body.containsKey("store"))
            assertEquals("""["END"]""", body["generationConfig"]!!.jsonObject["stopSequences"].toString())
            assertEquals("0.7", config["temperature"].toString())
            assertEquals("32", config["topK"].toString())
            assertEquals("9", config["seed"].toString())
            assertEquals("-0.2", config["presencePenalty"].toString())
        }
    }
}
