package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.anthropic.toJson
import io.github.zvensmoluya.modelgateway.chat.toJson
import io.github.zvensmoluya.modelgateway.gemini.toJson
import io.github.zvensmoluya.modelgateway.responses.toJson
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SPresetRequestMappingTest {
    private val schema = buildJsonObject { put("type", "object") }
    private val data = SPresetMessageInjection(
        reasoning = "reason", signature = "static-signature",
        toolCalls = listOf(PresetToolCall("sample-call", "roll", buildJsonObject { put("sides", 6) })),
        toolResults = listOf(PresetToolResult("sample-call", content = JsonPrimitive("four"))),
    )
    private val origin = PromptOrigin("prompt", listOf("sample"))
    private val plan = GenerationPlan(
        messages = listOf(
            PreparedMessage(MessageRole.USER, "first", origin),
            PreparedMessage(MessageRole.ASSISTANT, "", origin, injection = data),
            PreparedMessage(MessageRole.USER, "last", origin),
        ),
        maxOutputTokens = 256, declaredContextTokens = 8192, assistantPrefill = "", presetId = "test",
        presetName = "test", diagnostics = emptyList(), trace = emptyList(),
        tools = listOf(PresetToolDefinition("roll", "die", schema)), toolChoice = "roll",
    )

    private fun connection(protocol: ModelProtocol, host: String = "example.com") = StoredConnection(
        id = protocol.name, name = protocol.name, templateId = protocol.name, protocol = protocol,
        apiAddress = "https://$host", streamEndpoint = "https://$host/stream", catalogEndpoint = null,
        authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
        selectedModel = "model", modelCache = ModelCache(),
    )

    private fun PreparedGenerationRequest.body() = when (this) {
        is PreparedGenerationRequest.Chat -> request.toJson()
        is PreparedGenerationRequest.Responses -> request.toJson()
        is PreparedGenerationRequest.Anthropic -> request.toJson()
        is PreparedGenerationRequest.Interactions -> request.toJson()
        is PreparedGenerationRequest.GenerateContent -> request.toJson()
    }

    @Test fun everyProtocolCarriesDeclarationsAndAtomicExamplesWithoutLeakingThemIntoText() {
        for (protocol in ModelProtocol.entries) {
            val mapped = GenerationRequestMapper.map(connection(protocol), plan)
            val json = mapped.body()
            assertTrue(protocol.name, "tools" in json)
            assertTrue(protocol.name, "sample-call" in json.toString() && "four" in json.toString())
            assertEquals("roll", mapped.preview.toolChoice)
            assertEquals(plan.tools, mapped.preview.tools)
            assertEquals("roll", mapped.preview.structuredMessages.single().injection!!.toolResults.single().name)
            assertEquals(listOf("first", "last"), mapped.preview.messages.map { it.content }.filter { it.isNotEmpty() })
            assertTrue(mapped.conservativeInputTokens() > json.toString().toByteArray().size)
        }
        assertEquals("", data.toolResults.single().name)
    }

    @Test fun reasoningAndSignaturesFollowProviderCapabilityWithoutClaimingLocalProvenance() {
        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), plan)
        assertFalse(chat.body().toString().contains("static-signature"))
        assertTrue(chat.preview.omittedPresetControls.any { it.control == "message.reasoning" })
        val deepSeek = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "api.deepseek.com"), plan)
        assertTrue("reasoning_content" in deepSeek.body().toString())
        assertFalse("static-signature" in deepSeek.body().toString())
        val gemini = GenerationRequestMapper.map(connection(ModelProtocol.GEMINI_GENERATE_CONTENT), plan)
        val projected = gemini.preview.structuredMessages.single()
        assertEquals("static-signature", projected.injection!!.toolCalls.single().signature)
        assertEquals("", projected.injection!!.signature)
        assertTrue(projected.reasoning.isEmpty())
        assertNull(projected.adapterId)
        assertEquals("static-signature", data.signature)
    }

    @Test fun routerSignatureBelongsToTheCallAndOnlyPresenceIsShownInDetails() {
        val router = connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "openrouter.ai").copy(selectedModel = "google/gemini-test")
        val mapped = GenerationRequestMapper.map(router, plan)
        val wire = mapped.body().getValue("messages").jsonArray[1].jsonObject
        val details = wire.getValue("reasoning_details").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("google-gemini-v1"), details["format"])
        assertEquals(JsonPrimitive("sample-call"), details["id"])
        assertEquals(JsonPrimitive(0), details["index"])
        assertEquals(JsonPrimitive("static-signature"), details["data"])
        assertTrue("signature" !in wire.getValue("tool_calls").jsonArray.single().jsonObject)
        val preview = mapped.preview.captureStructure()
        assertTrue(preview.any { "sample-call" in it.title && "含签名" in it.title })
        assertFalse("static-signature" in preview.toString())
    }

    @Test fun unsupportedMetadataDoesNotChangeRoleOrLeaveAnEmptyPlaceholder() {
        val body = PreparedMessage(MessageRole.SYSTEM, "instruction", origin,
            injection = SPresetMessageInjection(reasoning = "example"))
        val source = plan.copy(messages = listOf(body, body.copy(content = ""), plan.messages.last()),
            tools = emptyList(), toolChoice = null)
        val chat = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS), source)
        assertEquals(listOf("system", "user"), chat.preview.messages.map { it.role })
        assertTrue(chat.preview.structuredMessages.isEmpty())
        val deepSeek = GenerationRequestMapper.map(connection(ModelProtocol.OPENAI_CHAT_COMPLETIONS, "api.deepseek.com"), source)
        assertEquals(listOf("assistant", "assistant", "user"), deepSeek.preview.messages.map { it.role })
    }
}
