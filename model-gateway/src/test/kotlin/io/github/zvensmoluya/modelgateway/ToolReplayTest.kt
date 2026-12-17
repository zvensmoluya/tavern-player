package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.anthropic.*
import io.github.zvensmoluya.modelgateway.chat.*
import io.github.zvensmoluya.modelgateway.gemini.*
import io.github.zvensmoluya.modelgateway.responses.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolReplayTest {
    private fun GeneratedToolCall.reconstruct() = GatewayStructure(
        calls = listOf(GatewayToolCall(id, name, Json.parseToJsonElement(arguments).jsonObject, signature)),
        results = listOf(GatewayToolResult(id, name, JsonPrimitive("four"))),
        replay = replay,
    )

    @Test fun generateContentKeepsPartBoundariesAndDoesNotInventAnAnonymousId() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"candidates":[{"content":{"parts":[{"text":"wait","thoughtSignature":"text-sig","secret":"drop"}]}}]}

                data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"roll","args":{}},"thoughtSignature":"call-sig"},{"text":"","thoughtSignature":"tail-sig"}]},"finishReason":"STOP"}]}
            """)
            val request = GeminiGenerateContentRequest("model", listOf(GeminiContent(GeminiContentRole.USER, "hi")),
                captureToolReplay = true)
            val call = test.gateway().geminiGenerateContent.stream(
                test.target(ModelProtocol.GEMINI_GENERATE_CONTENT, "/v1beta/models/{model}:streamGenerateContent?alt=sse",
                    AuthScheme.X_GOOG_API_KEY), request,
            ).filterIsInstance<GeminiGenerateContentEvent.ToolCalls>().single().calls.single()
            assertEquals("call-sig", call.signature)
            assertFalse("drop" in call.replay.toString())
            val json = request.copy(contents = listOf(GeminiContent(GeminiContentRole.MODEL, "wait",
                structure = call.reconstruct()))).toJson()
            val rows = json.getValue("contents").jsonArray
            val parts = rows[0].jsonObject.getValue("parts").jsonArray.map { it.jsonObject }
            assertEquals(listOf("text-sig", "call-sig", "tail-sig"), parts.map { it.getValue("thoughtSignature").jsonPrimitive.content })
            assertFalse("id" in parts[1].getValue("functionCall").jsonObject)
            val result = rows[1].jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("functionResponse").jsonObject
            assertFalse("id" in result)
            assertEquals(JsonPrimitive("four"), result.getValue("response").jsonObject["output"])
        }
    }

    @Test fun anthropicKeepsEachSignedAndRedactedBlockWithTheOriginalToolId() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reason"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig"}}

                data: {"type":"content_block_stop","index":0}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"redacted_thinking","data":"opaque","extra":"drop"}}

                data: {"type":"content_block_stop","index":1}

                data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tool_1","name":"roll","input":{}}}

                data: {"type":"content_block_stop","index":2}

                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                data: {"type":"message_stop"}
            """)
            val request = AnthropicMessagesRequest("model", listOf(AnthropicMessage(AnthropicRole.USER, "hi")), 2000,
                captureToolReplay = true)
            val call = test.gateway().anthropicMessages.stream(
                test.target(ModelProtocol.ANTHROPIC_MESSAGES, "/v1/messages", AuthScheme.X_API_KEY), request,
            ).filterIsInstance<AnthropicMessagesEvent.ToolCalls>().single().calls.single()
            val rows = request.copy(messages = listOf(AnthropicMessage(AnthropicRole.ASSISTANT, "wait", call.reconstruct())))
                .toJson().getValue("messages").jsonArray
            val parts = rows.first().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals(listOf("thinking", "redacted_thinking", "text", "tool_use"), parts.map { it.getValue("type").jsonPrimitive.content })
            assertEquals(JsonPrimitive("sig"), parts[0]["signature"])
            assertEquals(JsonPrimitive("opaque"), parts[1]["data"])
            assertFalse("drop" in rows.toString())
            assertEquals(parts.last()["id"], rows.last().jsonObject.getValue("content").jsonArray.single().jsonObject["tool_use_id"])
        }
    }

    @Test fun responsesOnlyReplaysProjectedEncryptedReasoningOnce() = runBlocking {
        HttpsTestServer().use { test ->
            val item = """{"type":"reasoning","id":"rs_1","encrypted_content":"opaque","summary":[{"type":"summary_text","text":"reason","secret":"drop"}],"extra":"drop"}"""
            test.enqueueSse("""
                data: {"type":"response.output_item.done","output_index":0,"item":$item}

                data: {"type":"response.completed","response":{"status":"completed","output":[$item,{"type":"function_call","id":"item","call_id":"actual","name":"roll","arguments":"{}"}]}}
            """)
            val request = ResponsesRequest("model", listOf(ResponsesInputMessage(ResponsesRole.USER, "hi")),
                captureToolReplay = true)
            val call = test.gateway().responses.stream(test.target(ModelProtocol.OPENAI_RESPONSES, "/v1/responses"), request)
                .filterIsInstance<ResponsesEvent.ToolCalls>().single().calls.single()
            val rows = request.copy(input = listOf(ResponsesInputMessage(ResponsesRole.ASSISTANT, "", call.reconstruct())))
                .toJson().getValue("input").jsonArray
            assertEquals(3, rows.size)
            assertEquals(JsonPrimitive("opaque"), rows.first().jsonObject["encrypted_content"])
            assertFalse("drop" in rows.toString())
            assertEquals(JsonPrimitive("actual"), rows[1].jsonObject["call_id"])
            assertEquals(JsonPrimitive("actual"), rows[2].jsonObject["call_id"])
        }
    }

    @Test fun interactionsKeepsSignaturesOnSeparateThoughtSteps() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"event_type":"step.delta","index":0,"delta":{"type":"thought_signature","signature":"first"}}

                data: {"event_type":"step.delta","index":1,"delta":{"type":"thought_signature","signature":"second"}}

                data: {"event_type":"interaction.completed","interaction":{"status":"requires_action","steps":[{"type":"thought","signature":"first"},{"type":"thought","signature":"second"},{"type":"function_call","id":"fc","name":"roll","arguments":{}}]}}
            """)
            val request = GeminiInteractionsRequest("model", listOf(GeminiInteractionInputStep.UserInput("hi")),
                captureToolReplay = true)
            val call = test.gateway().geminiInteractions.stream(
                test.target(ModelProtocol.GEMINI_INTERACTIONS, "/v1beta/interactions", AuthScheme.X_GOOG_API_KEY), request,
            ).filterIsInstance<GeminiInteractionsEvent.ToolCalls>().single().calls.single()
            val rows = request.copy(input = listOf(GeminiInteractionInputStep.ModelOutput("", call.reconstruct())))
                .toJson().getValue("input").jsonArray.map { it.jsonObject }
            assertEquals(4, rows.size)
            assertEquals(JsonPrimitive("first"), rows[0]["signature"])
            assertEquals(JsonPrimitive("second"), rows[1]["signature"])
            assertFalse("signature" in rows[2])
            assertEquals(rows[2]["id"], rows[3]["call_id"])
        }
    }

    @Test fun routerKeepsStreamedDetailIdsAndDropsUnrelatedResponseFields() = runBlocking {
        HttpsTestServer().use { test ->
            test.enqueueSse("""
                data: {"choices":[{"delta":{"reasoning_details":[{"index":0,"type":"reasoning.text","text":"a","id":"rs","secret":"drop"}]}}]}

                data: {"choices":[{"delta":{"reasoning_details":[{"index":0,"type":"reasoning.text","text":"b","id":"rs","signature":"sig"}],"tool_calls":[{"index":0,"id":"call","function":{"name":"roll","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
            """)
            val request = ChatCompletionsRequest("model", listOf(ChatMessage(ChatRole.USER, "hi")), captureToolReplay = true)
            val call = test.gateway().chatCompletions.stream(
                test.target(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "/v1/chat/completions"), request,
            ).filterIsInstance<ChatCompletionsEvent.ToolCalls>().single().calls.single()
            val message = ChatMessage(ChatRole.ASSISTANT, "", structure = call.reconstruct().copy(openRouter = true))
            val rows = request.copy(messages = listOf(message)).toJson().getValue("messages").jsonArray
            val block = rows.first().jsonObject.getValue("reasoning_details").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("ab"), block["text"])
            assertEquals(JsonPrimitive("rs"), block["id"])
            assertEquals(JsonPrimitive("sig"), block["signature"])
            assertFalse("drop" in rows.toString())
        }
    }

    @Test fun replayRefusesTruncationAndMissingClaudeSignatures() {
        val oversized = ToolReplay().apply { prefill("a".repeat(1024 * 1024 + 1)) }
        assertThrows(GatewayException.Protocol::class.java) { oversized.snapshot() }
        val unsigned = ToolReplay().apply {
            anthropic(Json.parseToJsonElement("""{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"r"}}""").jsonObject, 0)
        }
        assertThrows(GatewayException.Protocol::class.java) { unsigned.snapshot() }
    }
}
