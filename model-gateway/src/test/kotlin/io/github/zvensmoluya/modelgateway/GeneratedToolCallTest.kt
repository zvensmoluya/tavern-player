package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.anthropic.*
import io.github.zvensmoluya.modelgateway.chat.*
import io.github.zvensmoluya.modelgateway.gemini.*
import io.github.zvensmoluya.modelgateway.responses.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GeneratedToolCallTest {
    private fun HttpsTestServer.chat() = gateway().chatCompletions.stream(
        target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions"),
        ChatCompletionsRequest("test", listOf(ChatMessage(ChatRole.USER, "hi"))),
    )

    @Test fun chatInterleavesArgumentsByIndexAndPublishesOnceAfterUsage() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"b","function":{"name":"second","arguments":"{\"n\":"}},{"index":0,"id":"a","function":{"name":"first","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}},{"index":1,"function":{"arguments":"2}"}}]},"finish_reason":"tool_calls"}]}

                data: {"choices":[],"usage":{"total_tokens":19}}

                data: [DONE]
            """)
            val events = test.chat().toList()
            assertEquals(19L, events.filterIsInstance<ChatCompletionsEvent.Usage>().single().usage.totalTokens)
            assertEquals("tool_calls", (events.last() as ChatCompletionsEvent.Finished).reason)
            val calls = events.filterIsInstance<ChatCompletionsEvent.ToolCalls>().single().calls
            assertEquals(listOf(
                GeneratedToolCall("a", "first", "{}"),
                GeneratedToolCall("b", "second", """{"n":2}"""),
            ), calls)
            assertEquals(calls, ChatCompletionsAccumulator().apply { events.forEach(::accept) }.result().toolCalls)
            assertEquals(1, test.server.requestCount)
        }
    }

    @Test fun responsesDeltaAndRepeatedSnapshotsResolveToOneCall() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"item","call_id":"a","name":"roll","arguments":""}}

                data: {"type":"response.function_call_arguments.delta","item_id":"item","output_index":0,"delta":"{\"n\":1"}

                data: {"type":"response.function_call_arguments.delta","item_id":"item","delta":"}"}

                data: {"type":"response.function_call_arguments.done","output_index":0,"arguments":"{\"n\":1}"}

                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"item","call_id":"a","name":"roll","arguments":"{\"n\":1}"}}

                data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"item","call_id":"a","name":"roll","arguments":"{\"n\":1}"}]}}
            """)
            val events = test.gateway().responses.stream(test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses"),
                ResponsesRequest("test", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi")))).toList()
            assertEquals(GeneratedToolCall("a", "roll", """{"n":1}"""),
                events.filterIsInstance<ResponsesEvent.ToolCalls>().single().calls.single())
            assertEquals("completed", (events.last() as ResponsesEvent.Finished).status)
            assertTrue(events.none { it is ResponsesEvent.ToolArgumentDelta })
        }
    }

    @Test fun responsesPreviewIsOptInAndNeverMixesParallelCalls() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"item","call_id":"a","name":"write","arguments":""}}

                data: {"type":"response.function_call_arguments.delta","item_id":"item","delta":"first"}

                data: {"type":"response.function_call_arguments.delta","output_index":1,"delta":"second"}

                data: {"type":"response.output_item.added","output_index":2,"item":{"type":"function_call","id":"other","call_id":"b","name":"read","arguments":""}}

                data: {"type":"response.function_call_arguments.delta","item_id":"other","delta":"secret"}

                data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}
            """)
            val events = test.gateway().responses.stream(test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses"),
                ResponsesRequest("test", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi"))),
                previewFunction = "write").toList()
            assertEquals(listOf("first", "second"), events.filterIsInstance<ResponsesEvent.ToolArgumentDelta>().map { it.delta })
            assertTrue(events.none { it is ResponsesEvent.ToolCalls })
            assertEquals("max_output_tokens", (events.last() as ResponsesEvent.Finished).reason)
        }
    }

    @Test fun anthropicReplacesPlaceholderAndWaitsForMessageStop() = runBlocking {
        HttpsTestServer().use { test ->
            val frames = """
                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"a","name":"roll","input":{}}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"n\":"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"2}"}}

                data: {"type":"content_block_stop","index":1}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}
            """
            fun stream() = test.gateway().anthropicMessages.stream(
                test.target(ModelProtocol.ANTHROPIC_MESSAGES, "/v1/messages", AuthScheme.X_API_KEY),
                AnthropicMessagesRequest("test", listOf(AnthropicMessage(AnthropicRole.USER, "hi")), 100),
            )
            test.enqueueSse(frames.trimIndent() + "\n\ndata: {\"type\":\"message_stop\"}\n")
            val events = stream().toList()
            assertEquals(GeneratedToolCall("a", "roll", """{"n":2}"""),
                events.filterIsInstance<AnthropicMessagesEvent.ToolCalls>().single().calls.single())
            assertEquals("tool_use", events.filterIsInstance<AnthropicMessagesEvent.Finished>().single().reason)
            assertEquals(9L, events.filterIsInstance<AnthropicMessagesEvent.Usage>().single().usage.outputTokens)

            test.enqueueSse(frames)
            val partial = mutableListOf<AnthropicMessagesEvent>()
            assertTrue(runCatching { stream().toList(partial) }.exceptionOrNull() is GatewayException.Protocol)
            assertFalse(partial.any { it is AnthropicMessagesEvent.ToolCalls || it is AnthropicMessagesEvent.Finished })
        }
    }

    @Test fun interactionsKeepsArgumentsSeparateFromThoughts() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"event_type":"step.start","index":3,"step":{"type":"function_call","id":"fc","name":"send","arguments":{}}}

                data: {"event_type":"step.delta","index":3,"delta":{"type":"arguments_delta","arguments":"{\"text\":\"ab"}}

                data: {"event_type":"step.delta","index":3,"delta":{"type":"arguments_delta","arguments":"c\"}"}}

                data: {"event_type":"step.stop","index":3}

                data: {"event_type":"interaction.completed","interaction":{"status":"requires_action"}}
            """)
            val events = test.gateway().geminiInteractions.stream(
                test.target(ModelProtocol.GEMINI_INTERACTIONS, "/v1beta/interactions", AuthScheme.X_GOOG_API_KEY),
                GeminiInteractionsRequest("test", listOf(GeminiInteractionInputStep.UserInput("hi"))),
            ).toList()
            assertEquals(GeneratedToolCall("fc", "send", """{"text":"abc"}"""),
                events.filterIsInstance<GeminiInteractionsEvent.ToolCalls>().single().calls.single())
            assertEquals("requires_action", (events.last() as GeminiInteractionsEvent.Finished).status)
        }
    }

    @Test fun generateContentPreservesToolSignatureAndAnonymousParallelCalls() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"candidates":[{"content":{"parts":[{"functionCall":{"id":"a","name":"send","args":{}},"thoughtSignature":"sig"}]}}]}

                data: {"candidates":[{"content":{"parts":[{"functionCall":{"id":"a","name":"send","args":{}},"thoughtSignature":"sig"},{"functionCall":{"name":"send","args":{}}}]},"finishReason":"STOP"}]}
            """)
            val events = test.gateway().geminiGenerateContent.stream(
                test.target(ModelProtocol.GEMINI_GENERATE_CONTENT, "/v1beta/models/{model}:streamGenerateContent?alt=sse",
                    AuthScheme.X_GOOG_API_KEY),
                GeminiGenerateContentRequest("test", listOf(GeminiContent(GeminiContentRole.USER, "hi"))),
            ).toList()
            assertEquals(listOf(
                GeneratedToolCall("a", "send", "{}", "sig"), GeneratedToolCall("call_1", "send", "{}"),
            ), events.filterIsInstance<GeminiGenerateContentEvent.ToolCalls>().single().calls)
            assertTrue(events.none { it is GeminiGenerateContentEvent.Signature })
            assertEquals("STOP", (events.last() as GeminiGenerateContentEvent.Finished).reason)
        }
    }

    @Test fun malformedTruncatedOrConflictingChatCallsNeverReachConsumer() = runBlocking {
        HttpsTestServer().use { test ->
            val start = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"one","arguments":"{}"}}]}}]}"""
            val finish = """data: {"choices":[{"finish_reason":"tool_calls"}]}"""
            for (frames in listOf(
                listOf(start), listOf(finish),
                listOf(start, finish, """data: {"error":{"message":"late failure"}}"""),
                listOf(start, """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"b"}]}}]}""", finish),
                listOf(start.replace("\"{}\"", "\"{\""), finish),
                listOf(start.replace("\"{}\"", "\"\""), finish),
            )) {
                test.enqueueSse(frames.joinToString("\n\n"))
                val events = mutableListOf<ChatCompletionsEvent>()
                assertTrue(runCatching { test.chat().toList(events) }.exceptionOrNull() is GatewayException.Protocol)
                assertFalse(events.any { it is ChatCompletionsEvent.ToolCalls || it is ChatCompletionsEvent.Finished })
            }
            test.enqueueSse(start + "\n\n" + finish.replace("tool_calls", "length"))
            val truncated = test.chat().toList()
            assertFalse(truncated.any { it is ChatCompletionsEvent.ToolCalls })
            assertEquals("length", (truncated.last() as ChatCompletionsEvent.Finished).reason)
        }
    }

    @Test fun boundedCallCountAndAggregatePayload() {
        fun batch() = ToolCallStream<ChatCompletionsEvent>(ChatCompletionsEvent::ToolCalls)
        val many = batch()
        repeat(128) { many.add(it.toLong(), "id$it", "f", "{}") }
        assertThrows(GatewayException.Protocol::class.java) { many.add(128, "another", "f", "{}") }
        assertThrows(GatewayException.Protocol::class.java) { batch().add(0, "id", "f", "a".repeat(2 * 1024 * 1024)) }
    }
}
