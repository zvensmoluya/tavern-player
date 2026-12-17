package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class NativeDiceGenerationTest {
    private val connection = StoredConnection(
        id = "test", name = "Test", templateId = "test", protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
        apiAddress = "https://example.com", streamEndpoint = "https://example.com/stream", catalogEndpoint = null,
        authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
        selectedModel = "model", modelCache = ModelCache(),
    )
    private val plan = GenerationPlan(
        messages = listOf(PreparedMessage(MessageRole.USER, "roll", PromptOrigin("prompt", emptyList()))),
        maxOutputTokens = 512, declaredContextTokens = 4096, presetId = "p", presetName = "p", assistantPrefill = "",
        diagnostics = emptyList(), trace = emptyList(), tools = listOf(PlayerDiceTool.definition), toolChoice = "auto",
        nativeDiceEnabled = true, tokenAccounting = TokenAccountingReport(100, 4096, 512, TokenCountQuality.ESTIMATED, "test"),
    )
    private val roll = GeneratedToolCall("roll-1", PlayerDiceTool.definition.name, """{"sides":12}""")
    private val calls = GenerationEvent.ToolCalls(listOf(roll))
    private val finish = GenerationEvent.Finished("tool_calls")

    private inner class Generator(
        val first: List<GenerationEvent>, val failure: Exception? = null, val inputs: Int = 200, val reply: String = "rain",
    ) : ConversationGenerator {
        val requests = mutableListOf<GenerationPlan>()
        val records = mutableListOf<NativeToolCallRecord>()
        override suspend fun validateTokens(connection: StoredConnection, plan: GenerationPlan) =
            ProviderTokenValidation(inputs, TokenCountQuality.EXACT, "test")

        override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
            requests += plan
            if (requests.size == 1) {
                for (event in first) emit(event)
                failure?.let { throw it }
            } else {
                assertTrue(records.last().followUpStarted)
                emit(GenerationEvent.TextDelta(reply))
                emit(GenerationEvent.Finished("stop"))
            }
        }

        fun reply() = streamMainReply(connection, plan, "gen", Dispatchers.Unconfined) { record, _ -> records += record }
    }

    @Test fun invalidBatchesAndFailedStreamsNeverExecute() = runTest {
        val invalidCalls = listOf(
            emptyList(), listOf(roll, roll), listOf(roll.copy(name = "other")), listOf(roll.copy(arguments = "[]")),
            listOf(roll.copy(arguments = """{"sides":1}""")), listOf(roll.copy(id = "a".repeat(257))),
        )
        val attempts = invalidCalls.map { Generator(listOf(GenerationEvent.ToolCalls(it), finish)) } + listOf(
            Generator(listOf(calls)), Generator(listOf(calls, calls, finish)),
            Generator(listOf(calls, GenerationEvent.Finished("length"))),
            Generator(listOf(calls, finish), GatewayException.Protocol("late failure")),
        )
        for (attempt in attempts) {
            val error = runCatching { attempt.reply().toList() }.exceptionOrNull()
            assertTrue(error is GatewayException.Protocol)
            assertTrue(attempt.records.isEmpty())
            assertEquals(1, attempt.requests.size)
        }
    }

    @Test fun continuationSharesOutputSessionAndUsesTheRawFirstResponseForReplay() = runTest {
        val generator = Generator(listOf(GenerationEvent.TextDelta("wind"), calls, finish), inputs = 4000)
        val events = generator.reply().preprocessSPresetOutput(SPresetScriptSettings(
            enabled = true, script = """({chunk,final}) => final ? "!" : chunk.toUpperCase()""",
        )).toList()
        assertEquals("WINDRAIN!", events.filterIsInstance<GenerationEvent.TextDelta>().joinToString("") { it.text })
        assertEquals("stop", events.filterIsInstance<GenerationEvent.Finished>().single().reason)
        assertEquals("wind", generator.requests.last().messages.last().content)
        assertEquals(96, generator.requests.last().maxOutputTokens)
        assertEquals(listOf(false, true, true), generator.records.map { it.followUpStarted })
        assertEquals(listOf(false, false, true), generator.records.map { it.followUpConfirmed })
        assertEquals(1, generator.records.map { it.result }.distinct().size)
    }

    @Test fun insufficientOutputOrContextDoesNotIssueFollowUp() = runTest {
        for (generator in listOf(
            Generator(listOf(calls, finish), inputs = 4096),
            Generator(listOf(GenerationEvent.Usage(GenerationUsage(outputTokens = 512)), calls, finish)),
        )) {
            assertTrue(runCatching { generator.reply().toList() }.exceptionOrNull() is GatewayException.Protocol)
            assertFalse(generator.records.single().followUpStarted)
            assertEquals(1, generator.requests.size)
        }
    }

    @Test fun ordinaryReplyWithMessageStopDoesNotContinue() = runTest {
        val generator = Generator(listOf(GenerationEvent.TextDelta("ok"), GenerationEvent.Finished("end_turn"),
            GenerationEvent.Finished(null)))
        assertEquals(listOf(GenerationEvent.TextDelta("ok"), GenerationEvent.Finished("end_turn")), generator.reply().toList())
        assertTrue(generator.records.isEmpty())
        assertEquals(1, generator.requests.size)
    }

    @Test fun preRollTextCannotHideAnEmptyFollowUp() = runTest {
        val generator = Generator(listOf(GenerationEvent.TextDelta("rolling"), calls, finish), reply = "  ")
        val received = mutableListOf<GenerationEvent>()
        val error = runCatching { generator.reply().toList(received) }.exceptionOrNull()
        assertTrue(error is GatewayException.Protocol)
        assertEquals(GenerationEvent.TextDelta("rolling"), received.first())
        assertTrue(received.none { it is GenerationEvent.Finished })
        assertEquals(2, generator.requests.size)
    }
}
