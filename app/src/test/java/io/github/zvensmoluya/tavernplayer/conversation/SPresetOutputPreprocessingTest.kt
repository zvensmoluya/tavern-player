package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.SPresetScriptSettings
import io.github.zvensmoluya.tavernplayer.conversation.GenerationEvent.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class SPresetOutputPreprocessingTest {
    private fun script(source: String) = SPresetScriptSettings(enabled = true, script = source)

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
