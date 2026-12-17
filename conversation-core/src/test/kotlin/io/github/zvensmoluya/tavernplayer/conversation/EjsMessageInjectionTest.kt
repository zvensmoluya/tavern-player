package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetToolCall
import io.github.zvensmoluya.tavernplayer.content.PresetToolResult
import io.github.zvensmoluya.tavernplayer.content.SPresetMessageInjection
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.conversation.MessageRole.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class EjsMessageInjectionTest {
    private val diagnostics = mutableListOf<CompilationDiagnostic>()
    private val trace = mutableListOf<CompilationTraceEntry>()
    private fun message(role: MessageRole, text: String, stage: String = "chat-history") =
        PreparedMessage(role, text, PromptOrigin(stage, listOf(text)))
    private val source = listOf(message(SYSTEM, "intro"), message(USER, "first"),
        message(ASSISTANT, "answer"), message(USER, "last"))

    private fun hook(id: String, args: String, order: Int = 100, required: Boolean = false) =
        EjsWorldHook("book", WorldBookEntryDefinition(id, comment = "@INJECT $args",
            content = id, insertionOrder = order), required)

    @Test fun positionsAndRolesUseOriginalIndexesAndStableOrder() {
        val result = injectEjsMessages(source, listOf(
            hook("head", "pos=0,role=user"),
            hook("before", "target=user"),
            hook("early", "pos=2,role=assistant", order = 10),
            hook("same", "pos=2"),
            hook("tail", "target=user, index=-1, at=after", required = true),
            hook("near", "pos=-1"),
            hook("after", "target=assistant,at=after,order=1"),
        ), diagnostics, trace) { it.entry.content }
        assertEquals(listOf("head", "intro", "early", "same", "before", "first", "answer", "after", "near", "last", "tail"),
            result.map { it.content })
        assertEquals(USER, result.first().role)
        assertEquals(ASSISTANT, result[2].role)
        assertEquals(SYSTEM, result.last().role)
        assertTrue(result.last().required)
        assertEquals(PromptOrigin("world-book", listOf("tail")), result.last().origin)
        assertSame(source.first(), result[1])
        assertEquals(7, trace.count { it.stage == "ejs-inject" })
        assertTrue(diagnostics.isEmpty())
    }

    @Test fun regexMatchesFirstRenderedMessageIncludingPositionalInsertsButNotOtherRegexInserts() {
        val result = injectEjsMessages(source, listOf(
            hook("comment", """regex="HELLO, WORLD",at=after"""),
            hook("generated", "pos=2"),
            hook("prefix", "regex='^hello'"),
            hook("skip", "regex=comment"),
        ), diagnostics, trace) {
            when (it.entry.id) {
                "skip" -> error("A missed selector must not run a template")
                "generated" -> "hello, world"
                else -> it.entry.content
            }
        }
        assertEquals(listOf("intro", "prefix", "hello, world", "comment", "first", "answer", "last"),
            result.map { it.content })
        assertEquals("EJS_INJECTION_TARGET_MISSING", diagnostics.single().code)
    }

    @Test fun privateGuidanceAndToolResultsStayAttachedAndAreNotSearchable() {
        val guidance = message(USER, "private", TURN_GUIDANCE_STAGE).copy(required = true)
        val call = message(ASSISTANT, "call").copy(injection = SPresetMessageInjection(
            toolCalls = listOf(PresetToolCall("id", "demo", JsonObject(emptyMap())))))
        val result = message(SYSTEM, "").copy(injection = SPresetMessageInjection(
            toolResults = listOf(PresetToolResult("id", content = JsonPrimitive("private")))))
        val messages = listOf(call, result, source.last(), guidance)
        val injected = injectEjsMessages(messages, listOf(
            hook("middle", "target=assistant,at=after"),
            hook("end", "target=user,at=after"),
            hook("hidden", "regex=private"),
        ), diagnostics, trace) { it.entry.content }
        assertEquals(listOf(call, result, injected[2], source.last(), guidance, injected.last()), injected)
        assertEquals("middle", injected[2].content)
        assertEquals("end", injected.last().content)
        assertEquals("hidden", diagnostics.single().sourceId)
    }

    @Test fun invalidDirectivesAndMissingTargetsDoNotRenderOrLeakParameters() {
        val invalid = listOf(
            "pos=1,target=user", "role=tool,pos=2", "target=user,at=unknown", "pos=5,unknown=0",
            "pos=99999999999999", "pos=0,pos=1", "regex='unfinished",
        ).mapIndexed { i, args -> hook("invalid-$i", args) }
        val hooks = invalid + listOf(
            hook("regex", "regex='(private'"),
            hook("missing", "target=system,index=-2", required = true),
            hook("blank", "pos=1", required = true),
        )
        assertSame(source, injectEjsMessages(source, hooks, diagnostics, trace) {
            assertEquals("blank", it.entry.id)
            " "
        })
        assertEquals(invalid.size, diagnostics.count { it.code == "EJS_INVALID_INJECTION" })
        assertTrue(diagnostics.any { it.code == "EJS_INJECTION_REGEX_FAILED" })
        assertEquals(setOf("missing", "blank"), diagnostics.filter { it.severity == DiagnosticSeverity.ERROR }
            .map { it.sourceId }.toSet())
        assertFalse(diagnostics.any { "private" in it.message })
        assertTrue(trace.isEmpty())
    }
}
