package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ModelTokenLimits
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.RegexDefinition
import io.github.zvensmoluya.tavernplayer.content.RegexPlacement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaymateGeneratorTest {
    private val connection = StoredConnection(
        "side", "Test", "custom", ModelProtocol.OPENAI_CHAT_COMPLETIONS, "https://example.com",
        "https://example.com/stream", null, AuthScheme.NONE, null, emptySet(), "playmate",
        modelTokenLimitOverrides = mapOf("playmate" to ModelTokenLimits(4096, 128)),
    )
    private val request = PlaymateRequest(
        conversationId = "main",
        connection = connection,
        preset = BuiltInPresets.playmate,
        persona = Persona("player", "旅人"),
        history = listOf(ConversationMessage("m1", MessageRole.USER, "你看这个！", "旅人")),
        story = listOf("第1楼 · 角色\n门铃响了。"),
    )

    @Test fun `playmate uses its own identity, projections and connection with a replaceable preview`() {
        val card = CharacterAsset("test", "店长", description = "{{char}}认识{{user}}。").snapshot().copy(
            regexScripts = listOf(
                RegexDefinition("ask", "ask", "这个", "这里", placements = setOf(RegexPlacement.USER_INPUT)),
                RegexDefinition("hide", "hide", "abc", "", placements = setOf(RegexPlacement.AI_OUTPUT), markdownOnly = true),
            ),
        )
        val fake = FakeGenerator(flowOf(
            GenerationEvent.ReasoningDelta("hidden"),
            GenerationEvent.TextDelta("草稿"),
            GenerationEvent.TextDelta("abc我来开门。", replace = true),
            GenerationEvent.Finished("stop"),
        ))
        val preview = mutableListOf<String>()
        val result = runBlocking {
            PlaymateGenerator(fake).generate(request.copy(character = card)) { preview += it }
        }
        assertEquals(listOf("草稿", "我来开门。"), preview)
        assertEquals("我来开门。", result.text)
        assertEquals("abc我来开门。", result.sourceText)
        assertEquals("你看这里！", result.userSourceText)
        assertNull(result.warning)
        assertEquals(1, result.runtime.generationIndex)
        assertEquals(0, request.runtime.generationIndex)
        val messages = fake.plan.messages.joinToString("\n") { it.content }
        assertTrue("店长认识旅人。" in messages && "门铃响了。" in messages && "你看这里！" in messages)
        assertFalse("小白" in messages)
        assertFalse("白发红瞳" in messages)
        assertTrue("环境或外貌描写" in messages)
        assertEquals(connection, fake.connection)
        assertEquals(128, fake.plan.maxOutputTokens)
        assertFalse(fake.plan.nativeToolsEnabled)
    }

    @Test fun `customized playmate survives a preset without character slots and each provider mapping`() {
        val preset = BuiltInPresets.default.let { preset ->
            preset.copy(promptOrder = preset.promptOrder.filter { it.identifier == "chatHistory" })
        }
        val custom = request.copy(
            preset = preset, whiteName = "澄", whitePersona = "{{char}}和{{user}}喜欢猜谜。{{incvar::test}}",
            chatInstructions = "{{char}}只说给{{user}}听，简短一点。",
        )
        val fake = FakeGenerator(flowOf(GenerationEvent.TextDelta("嗯")))
        runBlocking { PlaymateGenerator(fake).generate(custom) {} }
        val plan = fake.plan
        val rule = plan.messages.single { it.origin.sourceIds == listOf("chat-instructions") }
        assertTrue(rule.required)
        assertTrue("澄只说给旅人听，简短一点。" in rule.content)
        assertEquals("你看这个！", plan.messages[plan.messages.indexOf(rule) + 1].content)
        assertFalse("test" in plan.runtimeState.localVariables)
        for (protocol in ModelProtocol.entries) {
            val preview = GenerationRequestMapper.map(connection.copy(protocol = protocol), plan).preview
            val text = preview.captureText(plan)
            assertTrue(protocol.name, text.single { "内置玩伴人设" in it.title }.text.contains("澄和旅人喜欢猜谜。{{incvar::test}}"))
            assertTrue(protocol.name, text.single { "聊天要求" in it.title }.text.contains(rule.content))
            assertTrue(protocol.name, text.any { "共同阅读 · 剧情" in it.title && "门铃响了" in it.text })
            assertFalse(protocol.name, text.any { "小白" in it.text || "白发红瞳" in it.text })
        }
        runBlocking { PlaymateGenerator(fake).generate(custom.copy(chatInstructions = " ")) {} }
        assertFalse(fake.plan.messages.any { it.origin.sourceIds == listOf("chat-instructions") })
    }

    @Test fun `trace captures mapped passages after a response but never claims a rejected request was sent`() {
        var trace: GenerationTraceState? = null
        for (success in listOf(true, false)) {
            val fake = object : FakeGenerator(flowOf()) {
                override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                    emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                    if (!success) error("rejected")
                    emit(GenerationEvent.TextDelta("嗯"))
                    emit(GenerationEvent.Usage(GenerationUsage(inputTokens = 410)))
                }
            }
            val result = runCatching {
                runBlocking { PlaymateGenerator(fake).generate(request, onTrace = { trace = it }) {} }
            }
            val plan = requireNotNull(trace?.plan)
            assertEquals(success, result.isSuccess)
            assertEquals(success, plan.sentPassages.any { "聊天要求" in it.title })
            assertEquals(success, plan.sentReasoning != null)
            assertEquals(if (success) 410L else null, trace.usage?.inputTokens)
            assertEquals(connection.selectedModel, trace.providerPreview?.model)
        }
    }

    @Test fun `provider budget can trim early floors without generating twice`() {
        var validations = 0
        val fake = object : FakeGenerator(flowOf(GenerationEvent.TextDelta("嗯"), GenerationEvent.Finished("length"))) {
            override suspend fun validateTokens(connection: StoredConnection, plan: GenerationPlan): ProviderTokenValidation {
                val first = ++validations == 1
                assertEquals(first, plan.messages.any { "过去过去" in it.content })
                return ProviderTokenValidation(if (first) 4100 else 1200, TokenCountQuality.EXACT, "test")
            }
        }
        val input = request.copy(story = listOf("过去".repeat(25)) + request.story)
        val result = runBlocking { PlaymateGenerator(fake).generate(input) {} }
        assertEquals(2, validations)
        assertEquals(1, fake.streams)
        assertTrue(fake.plan.messages.none { "过去过去" in it.content })
        assertTrue(fake.plan.messages.any { "门铃响了。" in it.content })
        val persona = fake.plan.messages.single { it.origin.sourceIds == listOf("persona") }.content
        assertTrue("你叫小白，是 Tavern Player 里白发红瞳的看板娘" in persona)
        assertTrue("你和旅人是很要好的朋友" in persona)
        assertEquals("嗯", result.text)
        assertEquals(ReplyIssue.OUTPUT_LIMIT.label(), result.warning)
    }

    @Test fun `cancellation never commits a partial reply and missing text fails`() {
        val interrupted = FakeGenerator(flow {
            emit(GenerationEvent.TextDelta("草稿"))
            throw CancellationException()
        })
        assertThrows(CancellationException::class.java) {
            runBlocking { PlaymateGenerator(interrupted).generate(request) {} }
        }
        val empty = FakeGenerator(flowOf(GenerationEvent.Finished("stop")))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { PlaymateGenerator(empty).generate(request) {} }
        }
    }

    private open class FakeGenerator(private val events: Flow<GenerationEvent>) : ConversationGenerator {
        lateinit var plan: GenerationPlan
        lateinit var connection: StoredConnection
        var streams = 0
        override fun stream(connection: StoredConnection, plan: GenerationPlan): Flow<GenerationEvent> {
            this.connection = connection
            this.plan = plan
            streams++
            return events
        }
    }
}
