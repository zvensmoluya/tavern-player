package io.github.zvensmoluya.tavernplayer.connections

import io.github.zvensmoluya.modelgateway.anthropic.AnthropicUsage
import io.github.zvensmoluya.modelgateway.chat.ChatCompletionsUsage
import io.github.zvensmoluya.modelgateway.chat.ChatRole
import io.github.zvensmoluya.modelgateway.gemini.GeminiGenerateContentUsage
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionInputStep
import io.github.zvensmoluya.modelgateway.gemini.GeminiInteractionsUsage
import io.github.zvensmoluya.modelgateway.responses.ResponsesUsage
import io.github.zvensmoluya.modelgateway.responses.ResponsesRole
import io.github.zvensmoluya.tavernplayer.conversation.GenerationUsage
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeRequestMapperTest {
    @Test fun cacheCreationIsNotAHitAndMissingValuesAreUnknown() {
        val raw = buildJsonObject {}
        val report = AnthropicUsage(100, 50, 800, 0, raw).toGenerationUsage()
        assertEquals(GenerationUsage(900, 50, 950, cachedTokens = 0, cacheWriteTokens = 800), report)
        assertEquals("缓存读取 0 · 缓存写入 800", report.cacheSummary())
        val partial = AnthropicUsage(null, 50, 100, null, raw).toGenerationUsage()
        assertEquals(GenerationUsage(outputTokens = 50, cacheWriteTokens = 100), partial)
        assertEquals("缓存读取 未报告 · 缓存写入 100", partial.cacheSummary())
        val missing = ChatCompletionsUsage(900, 50, 950, null, null, raw).toGenerationUsage()
        assertEquals("缓存读取 未报告 · 缓存写入 未报告", missing.cacheSummary())
    }

    @Test
    fun `probe maps five native requests with fixed output limit and explicit storage policy`() {
        val input = ProbeInput(system = "system", user = "user")

        val responses = ProbeRequestMapper.responses("model", input)
        assertEquals(512, responses.maxOutputTokens)
        assertEquals(false, responses.store)
        assertEquals(ResponsesRole.USER, responses.input.single().role)

        val chat = ProbeRequestMapper.chat("model", input)
        assertEquals(512, chat.maxCompletionTokens)
        assertEquals(false, chat.store)
        assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), chat.messages.map { it.role })

        val anthropic = ProbeRequestMapper.anthropic("model", input)
        assertEquals(512, anthropic.maxTokens)
        assertEquals("system", anthropic.system)
        assertNull(anthropic.thinking)

        val interactions = ProbeRequestMapper.interactions("model", input)
        assertEquals(512, interactions.maxOutputTokens)
        assertEquals(false, interactions.store)
        assertEquals("user", (interactions.input.single() as GeminiInteractionInputStep.UserInput).text)

        val generateContent = ProbeRequestMapper.generateContent("models/model", input)
        assertEquals(512, generateContent.maxOutputTokens)
        assertEquals("system", generateContent.systemInstruction)
        assertNull(generateContent.thinking)
        assertFalse(generateContent.contents.isEmpty())
    }

    @Test
    fun `probe projects protocol native usage only at the app boundary`() {
        val raw = buildJsonObject {}

        assertEquals(
            GenerationUsage(1, 2, 3, 4, 5),
            ResponsesUsage(1, 2, 3, 4, 5, raw).toGenerationUsage(),
        )
        assertEquals(
            GenerationUsage(6, 7, 13, 8, 9),
            ChatCompletionsUsage(6, 7, 13, 8, 9, raw).toGenerationUsage(),
        )
        assertEquals(
            GenerationUsage(inputTokens = 35, outputTokens = 11, totalTokens = 46, cachedTokens = 13, cacheWriteTokens = 12),
            AnthropicUsage(10, 11, 12, 13, raw).toGenerationUsage(),
        )
        assertEquals(
            GenerationUsage(14, 15, 29, 16, 17),
            GeminiInteractionsUsage(14, 15, 29, 16, 17, 18, raw).toGenerationUsage(),
        )
        assertEquals(
            GenerationUsage(19, 20, 39, 21, 22),
            GeminiGenerateContentUsage(19, 20, 39, 21, 22, 23, raw).toGenerationUsage(),
        )
    }
}
