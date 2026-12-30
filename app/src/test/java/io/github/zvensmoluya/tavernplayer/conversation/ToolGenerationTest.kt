package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.GatewayException
import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.ModelCache
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationParameter
import io.github.zvensmoluya.tavernplayer.content.PresetToolDefinition
import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolGenerationTest {
    private val connection = StoredConnection(
        id = "test", name = "Test", templateId = "test", protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
        apiAddress = "https://example.com", streamEndpoint = "https://example.com/stream", catalogEndpoint = null,
        authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
        selectedModel = "model", modelCache = ModelCache(),
    )
    private val plan = GenerationPlan(
        messages = listOf(PreparedMessage(MessageRole.USER, "roll", PromptOrigin("prompt", emptyList()))),
        maxOutputTokens = 512, presetId = "p", presetName = "p", assistantPrefill = "",
        diagnostics = emptyList(), trace = emptyList(), tools = listOf(PlayerDiceTool.definition), toolChoice = "auto",
        nativeToolsEnabled = true,
    )
    private val roll = GeneratedToolCall("roll-1", PlayerDiceTool.definition.name, """{"sides":12}""")
    private val calls = GenerationEvent.ToolCalls(listOf(roll))
    private val finish = GenerationEvent.Finished("tool_calls")
    private val lookup = PresetToolDefinition("lookup", "Find a clue", Json.parseToJsonElement("""
        {"type":"object","properties":{"key":{"type":"string","pattern":"^[a-z]+$","maxLength":8}},
         "required":["key"],"additionalProperties":false}
    """).jsonObject)
    private val boundPlan = plan.copy(tools = listOf(lookup))
    private val lookupCall = GeneratedToolCall("call-2", lookup.name, """{"key":"gate"}""", "signed")
    private val lookupEvent = GenerationEvent.ToolCalls(listOf(lookupCall))

    private inner class Generator(
        val first: List<GenerationEvent>, val failure: Exception? = null, val reply: String = "rain",
        val followUp: List<GenerationEvent>? = null,
    ) : ConversationGenerator {
        val requests = mutableListOf<GenerationPlan>()
        val records = mutableListOf<NativeToolCallRecord>()
        override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
            requests += plan
            if (requests.size == 1) {
                for (event in first) emit(event)
                failure?.let { throw it }
            } else {
                assertTrue(records.last().followUpStarted)
                val events = followUp ?: listOf(GenerationEvent.TextDelta(reply), GenerationEvent.Finished("stop"))
                for (event in events) emit(event)
            }
        }

        fun reply(
            request: GenerationPlan = plan,
            executor: (suspend (String, JsonObject) -> BoundToolOutput)? = null,
        ) = streamMainReply(connection, request, "gen", Dispatchers.Unconfined, executor) { record, _ -> records += record }
    }

    @Test fun historicalAnthropicCacheCountsNeverAppearAsHits() {
        val original = MessageVariant("v", ConversationMessage("m", MessageRole.ASSISTANT, "text", "A"),
            adapterId = ModelProtocol.ANTHROPIC_MESSAGES.name, inputTokens = 100, outputTokens = 50,
            totalTokens = 150, cachedTokens = 800)
        assertEquals(GenerationUsage(900, 50, 950), original.recordedUsage())
        val current = original.copy(inputTokens = 900, totalTokens = 950, separateCacheCounts = true)
        assertEquals(GenerationUsage(900, 50, 950, cachedTokens = 800), current.recordedUsage())
        val other = original.copy(adapterId = ModelProtocol.OPENAI_RESPONSES.name)
        assertEquals(GenerationUsage(100, 50, 150, cachedTokens = 800), other.recordedUsage())
    }

    @Test fun usageKeepsBothRequestsWithoutTreatingUnreportedCacheCountersAsZero() = runTest {
        val first = GenerationUsage(100, 5, 105, cachedTokens = 50)
        val next = GenerationUsage(50, 1, 51, cacheWriteTokens = 5)
        val generator = Generator(
            listOf(GenerationEvent.Usage(first), calls, finish),
            followUp = listOf(GenerationEvent.Usage(next), GenerationEvent.TextDelta("done"), GenerationEvent.Finished("stop")),
        )
        val usage = generator.reply().toList().filterIsInstance<GenerationEvent.Usage>().last()
        assertEquals(GenerationUsage(150, 6, 156), usage.value)
        assertEquals(listOf(first, next), usage.requests)
    }

    @Test fun boundToolRunsOnceAndKeepsTheTypedResultInOneContinuation() = runTest {
        val outputs = listOf(JsonPrimitive("open"), JsonPrimitive(7), JsonPrimitive(false), JsonNull,
            Json.parseToJsonElement("""[1,{"entry":"hidden"}]"""))
        for (output in outputs) {
            val generator = Generator(
                listOf(GenerationEvent.TextDelta("wind"), GenerationEvent.Usage(GenerationUsage(50, 32, 82)),
                    lookupEvent, finish),
                followUp = listOf(GenerationEvent.Usage(GenerationUsage(120, 8, 128)), GenerationEvent.TextDelta("rain"),
                    GenerationEvent.Finished("stop")),
            )
            var executions = 0
            val events = generator.reply(boundPlan) { name, args ->
                executions++
                assertEquals(lookup.name, name)
                assertEquals(JsonPrimitive("gate"), args["key"])
                BoundToolOutput(output, "Lookup", "Checking the gate")
            }.toList()
            assertEquals(1, executions)
            assertEquals(2, generator.requests.size)
            val next = generator.requests.last()
            assertEquals(boundPlan.tools, next.tools)
            assertEquals("none", next.toolChoice)
            assertEquals(480, next.maxOutputTokens)
            val replay = next.messages.last().injection!!
            assertEquals("signed", replay.toolCalls.single().signature)
            assertEquals(output, replay.toolResults.single().content)
            assertEquals(lookupCall.id, replay.toolResults.single().toolCallId)
            val record = generator.records.last()
            assertEquals("Lookup", record.displayName)
            assertEquals("Checking the gate", record.formattedMessage)
            assertTrue(record.followUpConfirmed)
            assertEquals(output, record.result)
            assertEquals(GenerationUsage(170, 40, 210), events.filterIsInstance<GenerationEvent.Usage>().last().value)
            assertEquals("windrain", events.filterIsInstance<GenerationEvent.TextDelta>().joinToString("") { it.text })
        }
    }

    @Test fun stealthActionEndsLocallyWithoutSavingOrSendingItsResult() = runTest {
        val text = GenerationEvent.TextDelta("wind")
        val generator = Generator(listOf(text, lookupEvent, finish))
        val events = generator.reply(boundPlan) { _, _ ->
            BoundToolOutput(JsonPrimitive("local"), stealth = true)
        }.toList()
        assertEquals(listOf(text, GenerationEvent.Finished("stop")), events)
        assertEquals(1, generator.requests.size)
        assertTrue(generator.records.isEmpty())
    }

    @Test fun multipleDeclarationsAndNamedChoicesCannotRedirectNativeDice() = runTest {
        val both = plan.copy(tools = listOf(lookup, PlayerDiceTool.definition))
        var executions = 0
        val dice = Generator(listOf(calls, finish))
        dice.reply(both) { _, _ -> executions++; BoundToolOutput(JsonNull) }.toList()
        assertEquals(0, executions)
        assertTrue("rolls" in dice.records.single { it.followUpConfirmed }.result.jsonObject)
        for (choice in listOf(null, "auto", "required", lookup.name)) {
            Generator(listOf(lookupEvent, finish)).reply(both.copy(toolChoice = choice)) { _, _ ->
                executions++
                BoundToolOutput(JsonPrimitive(1))
            }.toList()
        }
        assertEquals(4, executions)
        val rejected = listOf(
            both.copy(toolChoice = "none"), both.copy(toolChoice = PlayerDiceTool.definition.name),
            boundPlan.copy(tools = listOf(lookup, lookup)), plan,
        )
        for (request in rejected) {
            val generator = Generator(listOf(lookupEvent, finish))
            val error = runCatching {
                generator.reply(request) { _, _ -> executions++; BoundToolOutput(JsonNull) }.toList()
            }.exceptionOrNull()
            assertTrue(error is GatewayException.Protocol)
            assertTrue(generator.records.isEmpty())
        }
        val fakeDice = boundPlan.copy(tools = listOf(lookup.copy(name = PlayerDiceTool.definition.name)))
        assertTrue(runCatching {
            Generator(listOf(calls, finish)).reply(fakeDice) { _, _ -> executions++; BoundToolOutput(JsonNull) }.toList()
        }.exceptionOrNull() is GatewayException.Protocol)
        assertEquals(4, executions)
    }

    @Test fun failedValidationNeverRunsTheBindingAndDoesNotExposeArguments() = runTest {
        for (arguments in listOf("[]", "{}", """{"key":true}""", """{"key":"SECRET"}""",
            """{"key":"gate","extra":"SECRET"}""", """{"key":"gate"}""" + " ".repeat(16 * 1024))) {
            val bad = GenerationEvent.ToolCalls(listOf(lookupCall.copy(arguments = arguments)))
            val generator = Generator(listOf(bad, finish))
            val error = runCatching { generator.reply(boundPlan) { _, _ -> throw AssertionError() }.toList() }.exceptionOrNull()
            assertTrue(error is GatewayException.Protocol)
            assertFalse("SECRET" in error?.message.orEmpty())
            assertTrue(generator.records.isEmpty())
        }
        val generator = Generator(listOf(lookupEvent, finish))
        val error = runCatching { generator.reply(boundPlan) { _, _ -> error("SECRET") }.toList() }.exceptionOrNull()
        assertTrue(error is GatewayException.Protocol)
        assertFalse("SECRET" in error?.message.orEmpty())
        assertEquals(1, generator.requests.size)
        assertTrue(generator.records.isEmpty())
    }

    @Test fun oversizedResultsMissingBindingsAndRepeatedRequestsCannotRunAgain() = runTest {
        var executions = 0
        val oversized = Generator(listOf(lookupEvent, finish))
        assertTrue(runCatching { oversized.reply(boundPlan) { _, _ ->
            executions++
            BoundToolOutput(JsonPrimitive("x".repeat(32 * 1024)))
        }.toList() }.exceptionOrNull() is GatewayException.Protocol)
        assertTrue(oversized.records.isEmpty())
        assertEquals(1, oversized.requests.size)
        val missing = Generator(listOf(lookupEvent, finish))
        assertTrue(runCatching { missing.reply(boundPlan).toList() }.exceptionOrNull() is GatewayException.Protocol)
        val repeated = Generator(listOf(lookupEvent, finish), followUp = listOf(lookupEvent, finish))
        assertTrue(runCatching { repeated.reply(boundPlan) { _, _ ->
            executions++
            BoundToolOutput(JsonPrimitive("ok"))
        }.toList() }.exceptionOrNull() is GatewayException.Protocol)
        assertEquals(2, repeated.requests.size)
        for (used in listOf(repeated.requests.last(), boundPlan.copy(nativeToolCall = repeated.records.last()))) {
            val attempt = Generator(listOf(lookupEvent, finish))
            assertTrue(runCatching { attempt.reply(used) { _, _ ->
                executions++
                BoundToolOutput(JsonNull)
            }.toList() }.exceptionOrNull() is GatewayException.Protocol)
            assertTrue(attempt.requests.isEmpty())
        }
        assertEquals(2, executions)
    }

    @Test fun collectingTheSameFlowOrReusingACompletedPlanCannotRepeatExecution() = runTest {
        val generator = Generator(listOf(lookupEvent, finish))
        var executions = 0
        val events = generator.reply(boundPlan) { _, _ ->
            executions++
            BoundToolOutput(JsonPrimitive("done"))
        }
        events.toList()
        assertTrue(runCatching { events.toList() }.exceptionOrNull() is GatewayException.Protocol)
        assertEquals(1, executions)
        assertEquals(2, generator.requests.size)
    }

    @Test fun longReplayAndToolResultWithoutUsageAreSentWithTheOriginalReplyLimit() = runTest {
        val previous = "风".repeat(1500)
        val result = JsonPrimitive("雨".repeat(1500))
        val generator = Generator(listOf(GenerationEvent.TextDelta(previous), lookupEvent, finish))
        generator.reply(boundPlan) { _, _ -> BoundToolOutput(result) }.toList()
        assertEquals(2, generator.requests.size)
        val next = generator.requests.last()
        assertEquals(plan.maxOutputTokens, next.maxOutputTokens)
        assertEquals(previous, next.messages.last().content)
        assertEquals(result, next.messages.last().injection!!.toolResults.single().content)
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
        val generator = Generator(listOf(GenerationEvent.TextDelta("wind"),
            GenerationEvent.Usage(GenerationUsage(inputTokens = 4000, totalTokens = 4416)), calls, finish))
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

    @Test fun disabledReplyLimitStaysDisabledOnContinuation() = runTest {
        val disabled = plan.copy(generationSettings = plan.generationSettings.withEnabled(PresetGenerationParameter.OUTPUT_LIMIT, false))
        val generator = Generator(listOf(GenerationEvent.Usage(GenerationUsage(outputTokens = 600)), calls, finish))
        generator.reply(disabled).toList()
        assertEquals(2, generator.requests.size)
        assertNull(generator.records.last().followUpMaxOutputTokens)
        val next = generator.requests.last()
        assertNull(GenerationRequestMapper.map(connection, next).preview.maxOutputTokens)
        assertEquals(plan.maxOutputTokens, next.outputLimitFor(ModelProtocol.ANTHROPIC_MESSAGES))
    }

    @Test fun exhaustedReplyLimitDoesNotIssueFollowUp() = runTest {
        for (generator in listOf(
            Generator(listOf(GenerationEvent.Usage(GenerationUsage(inputTokens = 4096, totalTokens = 4608)), calls, finish)),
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
