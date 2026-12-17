package io.github.zvensmoluya.modelgateway

import io.github.zvensmoluya.modelgateway.anthropic.*
import io.github.zvensmoluya.modelgateway.chat.*
import io.github.zvensmoluya.modelgateway.gemini.*
import io.github.zvensmoluya.modelgateway.responses.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import org.junit.Assert.*
import org.junit.Test

class StructuredRequestTest {
    private val parameters = buildJsonObject { put("type", "object") }
    private val tools = listOf(GatewayTool("roll", "dice", parameters))
    private val args = buildJsonObject { put("sides", 6) }
    private val structure = GatewayStructure(
        calls = listOf(GatewayToolCall("c1", "roll", args)),
        results = listOf(GatewayToolResult("c1", "roll", JsonPrimitive("four"))),
    )

    @Test fun chatAndResponsesUseDistinctCallAndDeclarationShapes() {
        val chat = ChatCompletionsRequest("model",
            listOf(ChatMessage(ChatRole.ASSISTANT, "", structure = structure)), tools = tools, toolChoice = "roll").toJson()
        val rows = chat.getValue("messages").jsonArray
        assertEquals(2, rows.size)
        assertFalse("content" in rows[0].jsonObject)
        val call = rows[0].jsonObject.getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(args.toString()), call.getValue("function").jsonObject["arguments"])
        assertEquals(call["id"], rows[1].jsonObject["tool_call_id"])
        assertEquals(JsonPrimitive("four"), rows[1].jsonObject["content"])
        assertEquals(parameters, chat.getValue("tools").jsonArray[0].jsonObject.getValue("function").jsonObject["parameters"])
        assertEquals(JsonPrimitive("roll"), chat.getValue("tool_choice").jsonObject.getValue("function").jsonObject["name"])

        val response = ResponsesRequest("model",
            listOf(ResponsesInputMessage(ResponsesRole.ASSISTANT, "try", structure)), tools = tools, toolChoice = "roll").toJson()
        val items = response.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(listOf(null, JsonPrimitive("function_call"), JsonPrimitive("function_call_output")), items.map { it["type"] })
        assertEquals(items[1]["call_id"], items[2]["call_id"])
        assertEquals(JsonPrimitive("four"), items[2]["output"])
        assertEquals(parameters, response.getValue("tools").jsonArray[0].jsonObject["parameters"])
        assertEquals(JsonPrimitive("roll"), response.getValue("tool_choice").jsonObject["name"])
    }

    @Test fun anthropicUsesOrderedBlocksAndCountsTheSameHistory() = runBlocking {
        val data = structure.copy(reasoning = "think", signature = "sig",
            results = listOf(structure.results.single().copy(isError = true)))
        val request = AnthropicMessagesRequest("model", listOf(AnthropicMessage(AnthropicRole.ASSISTANT, "try", data)),
            100, tools = tools, toolChoice = "required")
        val wire = request.toJson()
        val messages = wire.getValue("messages").jsonArray
        val content = messages[0].jsonObject.getValue("content").jsonArray
        assertEquals(listOf("thinking", "text", "tool_use"), content.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertEquals(args, content[2].jsonObject["input"])
        val result = messages[1].jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), result["is_error"])
        assertEquals(JsonPrimitive("c1"), result["tool_use_id"])
        assertEquals(JsonPrimitive("any"), wire.getValue("tool_choice").jsonObject["type"])
        HttpsTestServer().use { test ->
            test.server.enqueue(MockResponse(body = """{"input_tokens":42}"""))
            val target = test.target(ModelProtocol.ANTHROPIC_MESSAGES, "/v1/messages", AuthScheme.X_API_KEY)
            test.gateway().anthropicMessages.countTokens(target, request)
            val count = Json.parseToJsonElement(test.server.takeRequest().body!!.utf8()).jsonObject
            assertEquals(wire["messages"], count["messages"])
            assertEquals(wire["tools"], count["tools"])
            assertFalse("stream" in count)
        }
    }

    @Test fun generateContentKeepsCallSignaturesAndNativeResultsInCounting() = runBlocking {
        val data = structure.copy(calls = listOf(structure.calls.single().copy(signature = "tool-sig")))
        val request = GeminiGenerateContentRequest("model",
            listOf(GeminiContent(GeminiContentRole.MODEL, "", structure = data)), tools = tools, toolChoice = "roll")
        val wire = request.toJson()
        val turns = wire.getValue("contents").jsonArray
        val part = turns[0].jsonObject.getValue("parts").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("tool-sig"), part["thoughtSignature"])
        assertEquals(args, part.getValue("functionCall").jsonObject["args"])
        val result = turns[1].jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("functionResponse").jsonObject
        assertEquals(JsonPrimitive("four"), result.getValue("response").jsonObject["output"])
        assertEquals(JsonPrimitive("c1"), result["id"])
        HttpsTestServer().use { test ->
            test.server.enqueue(MockResponse(body = """{"totalTokens":42}"""))
            val target = test.target(ModelProtocol.GEMINI_GENERATE_CONTENT, "/v1beta/models/{model}:streamGenerateContent?alt=sse",
                AuthScheme.X_GOOG_API_KEY)
            test.gateway().geminiGenerateContent.countTokens(target, request)
            val count = Json.parseToJsonElement(test.server.takeRequest().body!!.utf8()).jsonObject
                .getValue("generateContentRequest").jsonObject
            assertEquals(wire["contents"], count["contents"])
            assertEquals(wire["tools"], count["tools"])
            assertEquals(JsonPrimitive("models/model"), count["model"])
        }
    }

    @Test fun interactionsSerializesNativeFunctionStepsAndConstrainedChoice() {
        val step = GeminiInteractionInputStep.ModelOutput("", structure.copy(reasoning = "think", signature = "sig",
            results = listOf(structure.results.single().copy(isError = true))))
        val wire = GeminiInteractionsRequest("model", listOf(step), tools = tools, toolChoice = "roll").toJson()
        val rows = wire.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(listOf("thought", "function_call", "function_result"), rows.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(args, rows[1]["arguments"])
        assertEquals(rows[1]["id"], rows[2]["call_id"])
        assertEquals(JsonPrimitive(true), rows[2]["is_error"])
        val choice = wire.getValue("generation_config").jsonObject.getValue("tool_choice").jsonObject
        assertEquals(JsonPrimitive("roll"), choice.getValue("allowed_tools").jsonObject.getValue("tools").jsonArray.single())
    }
}
