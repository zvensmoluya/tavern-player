package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.GeneratedToolCall
import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import io.github.zvensmoluya.tavernplayer.conversation.GenerationEvent.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class SPresetOutputPreprocessingTest {
    private fun script(source: String) = SPresetScriptSettings(enabled = true, script = source)
    private val consume = SPresetScriptSettings(enabled = true, consumeToolCalls = true)
    private val call = GeneratedToolCall("a", "write", """{"text":"one"}""", signature = "signed")

    @Test fun convertsCompleteParallelCallsInOrderWithoutExecutingOrRepeatingThem() = runBlocking {
        val calls = ToolCalls(listOf(
            call,
            GeneratedToolCall("b", "count", """{"dice":6}"""),
            GeneratedToolCall("c", "set", """{"answer":[1,2]}"""),
            GeneratedToolCall("d", "step", """{"other":"four"}"""),
        ))
        val before = TextDelta("prefix\n")
        val output = TextDelta("one\n{\"dice\":6}\n[1,2]\nfour")
        val flow = flowOf(before, calls, Finished("tool_calls")).preprocessSPresetOutput(consume)
        repeat(2) { assertEquals(listOf(before, output, Finished("stop")), flow.toList()) }
        for (reason in listOf("tool_use", "function_call", "requires_action", "completed", "STOP", "end_turn")) {
            val events = flowOf(calls, Finished(reason)).preprocessSPresetOutput(consume).toList()
            assertEquals(output, events.first())
            assertEquals(null, replyIssue((events.last() as Finished).reason))
        }
    }

    @Test fun formattedTextRunsThroughTheSameStatefulOutputScriptBeforeFinal() = runBlocking {
        val formatter = script("""
            async ({calls, defaultText, provider, stream, final, channel}) => {
                if (!stream || !final || channel !== 'main' || provider.source !== 'makersuite'
                    || provider.model !== 'm' || provider.adapter !== 'gemini') throw new Error();
                const [{id, name, arguments: arg, signature}] = calls;
                return {text: [id,name,arg.text,signature,defaultText].join('/')};
            }
        """)
        val settings = consume.copy(toolCallFormatter = formatter, script = """
            ({chunk, hold, final, buffer, raw, state}) => {
                if (chunk === 'first') return {output: '', hold: 'held', state:{first:true}};
                if (!state.first || raw !== 'first\na/write/one/signed/one') throw new Error();
                return final ? '!' : buffer;
            }
        """)
        val response = flowOf(TextDelta("first"), ToolCalls(listOf(call)), Finished("tool_use"))
            .preprocessSPresetOutput(settings, "makersuite", "m").toList()
        assertEquals(listOf(TextDelta("held\na/write/one/signed/one!"), Finished("stop")), response)
    }

    @Test fun unconsumedCallsCannotBecomeSuccessfulOrLeakArgumentsAndErrors() = runBlocking {
        val settings = consume.copy(script = "({chunk}) => chunk.toUpperCase()")
        val valid = ToolCalls(listOf(call))
        val original = TextDelta("prefix")
        for ((config, calls) in listOf(
            settings.copy(consumeToolCalls = false) to valid,
            settings to ToolCalls(listOf(call.copy(arguments = "{broken"))),
            settings to ToolCalls(listOf(call, call)),
            settings to ToolCalls(emptyList()),
            settings.copy(toolCallFormatter = script("() => {throw new Error('hidden')}")) to valid,
            settings.copy(toolCallFormatter = script("() => ({unknown: 'hidden'})")) to valid,
            settings.copy(script = "({chunk, final}) => { if (final) throw new Error('hidden'); return chunk; }") to valid,
        )) {
            val events = flowOf(original, calls, Finished("stop")).preprocessSPresetOutput(config).toList()
            assertEquals(original.copy(replace = true), events.filterIsInstance<TextDelta>().last())
            assertTrue(events.filterIsInstance<Diagnostic>().isNotEmpty())
            assertNotNull(replyIssue((events.last() as Finished).reason))
            assertTrue(events.none { it is ToolCalls })
            assertFalse(events.toString().contains("hidden"))
            assertFalse(events.filterIsInstance<TextDelta>().any { it.text.contains("one") })
        }
    }

    @Test fun missingEndDisconnectionAndCancellationNeverCommitPendingCalls() = runBlocking {
        val settings = consume.copy(script = "({buffer}) => ({text:'', hold:buffer})")
        val events = flowOf(TextDelta("raw"), ToolCalls(listOf(call)))
        val result = events.preprocessSPresetOutput(settings).toList()
        assertEquals(listOf(TextDelta("raw", replace = true)), result.filterIsInstance<TextDelta>())
        assertTrue(result.none { it is ToolCalls || it is Finished })
        assertTrue(result.last() is Diagnostic)
        for (cause in listOf(IOException("disconnect"), CancellationException("cancel"))) {
            val captured = mutableListOf<GenerationEvent>()
            val error = runCatching {
                events.onCompletion { throw cause }.preprocessSPresetOutput(settings).toList(captured)
            }.exceptionOrNull()
            assertSame(cause, error)
            if (cause is CancellationException) assertTrue(captured.isEmpty())
            else assertEquals(listOf(TextDelta("raw", replace = true)), captured)
        }
        val limited = flowOf(ToolCalls(listOf(call)), Finished("length")).preprocessSPresetOutput(settings).toList()
        assertEquals(Finished("length"), limited.last())
        assertTrue(limited.none { it is ToolCalls || it is TextDelta })
    }

    @Test fun keepsClosuresAndStateBetweenChunksButNeverBetweenGenerations() = runBlocking {
        val settings = script("""
            (() => {
                let count = 0;
                return async ({chunk, buffer, hold, raw, output, final, stream, channel, state}) => {
                    if (!stream || channel !== 'main') throw new Error();
                    if (++count === 1) {
                        if (final || chunk !== 'A<' || raw !== chunk || output || hold) throw new Error();
                        return {emit: 'a', hold: '<', state: {next: 2}};
                    }
                    if (count === 2) {
                        if (final || state.next !== 2 || hold !== '<' || output !== 'a' ||
                            raw !== 'A<bc' || buffer !== '<bc') throw new Error();
                        state.done = true;
                        return {text: await Promise.resolve(buffer.toUpperCase()), hold: '!'};
                    }
                    if (!final || chunk || !state.done || buffer !== '!' || output !== 'a<BC') throw new Error();
                    return {content: '', hold: buffer};
                };
            })();
        """)
        val done = Finished("stop")
        val flow = flowOf(TextDelta("A<"), TextDelta(""), TextDelta("bc"), done)
            .preprocessSPresetOutput(settings)
        val expected = listOf(TextDelta("a"), TextDelta("<BC"), TextDelta("!"), done)
        repeat(2) { assertEquals(expected, flow.toList()) }
    }

    @Test fun onlyMainTextIsExposedToScriptAndEofIsFlushedExactlyOnce() = runBlocking {
        val settings = script("({raw, chunk, final}) => final ? raw : chunk.toUpperCase()")
        val prefix = listOf(
            ReasoningStarted, ReasoningDelta("private"), ReasoningSignature("signed"), ReasoningFinished,
            AssistantStateConfirmed("opaque"), Usage(GenerationUsage(inputTokens = 5)), Diagnostic("log"),
        )
        val events = (prefix + TextDelta("a")).asFlow()
        assertEquals(prefix + listOf(TextDelta("A"), TextDelta("a")), events.preprocessSPresetOutput(settings).toList())
        assertSame(events, events.preprocessSPresetOutput(settings.copy(enabled = false)))
    }

    @Test fun scriptFailureRestoresOriginalPrefixAndKeepsFollowingDeltas() = runBlocking {
        val events = flowOf(TextDelta("a"), TextDelta("b"), TextDelta("c"), Finished("stop"))
        for (bad in listOf(
            "return { unknown: 'ignored' }",
            "throw new Error('private data')",
            "while (true) {}",
            "return new Promise(() => {})",
            "return 'z'.repeat(2097153)",
        )) {
            val settings = script("({chunk}) => { if (chunk === 'a') return 'X'; $bad }")
            val result = withTimeout(5_000) { events.preprocessSPresetOutput(settings).toList() }
            assertEquals(
                listOf(TextDelta("X"), TextDelta("ab", replace = true), TextDelta("c"), Finished("stop")),
                result.filterNot { it is Diagnostic },
            )
            assertFalse(result.filterIsInstance<Diagnostic>().single().summary.contains("private data"))
        }
    }

    @Test fun transportFailureRestoresHeldTextAndPreservesTheFailure() = runBlocking {
        val original = IOException("disconnected")
        val flow = flow { emit(TextDelta("a")); throw original }
        val output = mutableListOf<GenerationEvent>()
        try {
            flow.preprocessSPresetOutput(script("({buffer}) => ({output: '', hold: buffer})")).toList(output)
            fail("Expected a transport failure")
        } catch (error: IOException) {
            assertSame(original, error)
        }
        assertEquals(listOf(TextDelta("a", replace = true)), output)
    }

    @Test fun consumerCancellationDoesNotRestartTheScriptOrEmitFallback() = runBlocking {
        val events = flowOf(TextDelta("a"), TextDelta("b"), Finished("stop"))
        val result = events.preprocessSPresetOutput(script("({chunk}) => chunk.toUpperCase()")).take(1).toList()
        assertEquals(listOf(TextDelta("A")), result)
    }
}
