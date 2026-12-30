package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.ChatSquashSettings
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SPresetPostScriptTest {
    private val user = PreparedMessage(MessageRole.USER, "hello", PromptOrigin("chat-history", listOf("u")))
    private val reply = PreparedMessage(MessageRole.ASSISTANT, "ok", PromptOrigin("chat-history", listOf("a")))
    private val input = listOf(user, reply)
    private val diagnostics = mutableListOf<CompilationDiagnostic>()
    private val settings = ChatSquashSettings(squashedPostScriptEnable = true)

    private fun apply(
        source: List<PreparedMessage>,
        config: ChatSquashSettings = settings,
        script: SPresetPostScript,
    ) = SPresetChatSquash.apply(source, config, diagnostics, script) { it }

    @Test fun stringRunsAfterClewdBeforeSplitAndSkipsUntouchedGroups() {
        val config = settings.copy(enabled = true, reSplit = true, userPrefix = "U>", charPrefix = "A>")
        val source = listOf(user.copy(content = "x<|join|>y"), reply,
            user.copy(content = "<|no-trans|>skip"), user.copy(content = "tail"))
        val visited = mutableListOf<String>()
        val output = apply(source, config) { data ->
            visited += data.jsonPrimitive.content
            JsonPrimitive(data.jsonPrimitive.content.replace("xy", "done"))
        }
        assertEquals(listOf("U>xyA>ok", "U>tail"), visited)
        assertEquals(listOf("done", "ok", "skip", "tail"), output.map { it.content })
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.USER),
            output.map { it.role })
        assertTrue(diagnostics.isEmpty())
    }

    @Test fun tagMissAndDisabledPostScriptAreNoOps() {
        val noTag = settings.copy(enabled = true, conditionalEnabled = true, conditionalTag = "#trigger")
        assertSame(input, apply(input, noTag) { fail(); it })
        assertSame(input, apply(input, ChatSquashSettings()) { fail(); it })
        assertTrue(diagnostics.isEmpty())
    }

    @Test fun invalidPostScriptRetainsMergedTextAndHidesExceptionSource() {
        val merged = apply(input, settings.copy(enabled = true)) { error("private data") }
        assertEquals("\n\nUser:hello\n\nAssistant:ok", merged.single().content)
        assertEquals("SPRESET_POST_SCRIPT_FAILED", diagnostics.single().code)
        assertFalse(diagnostics.toString().contains("private data"))
    }

    @Test fun arrayProjectionProtectsRequiredStateAndSignedMessages() {
        val signed = reply.copy(reasoning = listOf(ReasoningBlock("hidden", "signature")))
        val state = user.copy(origin = PromptOrigin("conversation-state", listOf("state")))
        val source = listOf(user.copy(content = "editable"), signed, state, user.copy(required = true))
        val result = apply(source) { wire ->
            assertFalse(wire.toString().contains("signature"))
            JsonArray(listOf(buildJsonObject { put("role", "system"); put("content", "new") }) + wire.jsonArray.drop(1))
        }
        assertEquals(MessageRole.SYSTEM, result.first().role)
        assertEquals("new", result.first().content)
        assertSame(signed, result[1])
        assertSame(state, result[2])
        assertSame(source.last(), result.last())
        assertTrue(diagnostics.isEmpty())
        assertSame(source, apply(source) { JsonArray(it.jsonArray.reversed()) })
        assertSame(source, apply(source) { JsonArray(it.jsonArray.dropLast(1)) })
        assertSame(source, apply(source) { JsonArray(emptyList()) })
        assertSame(source, apply(source) { JsonArray(listOf(JsonPrimitive(1))) })
        assertSame(source, apply(source) { Json.parseToJsonElement("""[{"role":"tool","content":"fake"}]""") })
        assertEquals(5, diagnostics.size)
    }

    @Test fun repeatedRowsKeepTheirOwnMetadataAndCannotForgeNewProviderFields() {
        val duplicate = user.copy(origin = PromptOrigin("chat-history", listOf("u2")))
        val wire = SPresetMessages.encode(listOf(user, duplicate, reply))
        val decoded = SPresetMessages.decode(wire, listOf(user, duplicate), "test")
        assertSame(user, decoded[0])
        assertSame(duplicate, decoded[1])
        assertEquals("test", decoded[2].origin.stage)
        for (invalid in listOf(
            """[{"role":"user","content":"hello","signature":"forged"}]""",
            """[{"role":"tool","content":"x"}]""",
            """[{"role":"assistant","content":42}]""",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                SPresetMessages.decode(Json.parseToJsonElement(invalid), input, "test")
            }
        }
    }

    @Test fun disabledSquashStillProjectsTheFullArrayOnce() {
        val source = """
            {"extensions":{"SPreset":{"ChatSquash":{"squashed_post_script_enable":true,"squashed_post_script":"x=>x"}}},
             "new_chat_prompt":"","prompts":[{"identifier":"chatHistory","marker":true}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory"}]}]}
        """
        val preset = (PresetImporter().import(source.toByteArray()) as PresetImportResult.Ready).preset
        val seen = mutableListOf<Int>()
        val generation = NormalGenerationInput(
            character = CharacterAsset("card", "A").snapshot(), persona = Persona("player", "U"),
            history = listOf(ConversationMessage("a", MessageRole.ASSISTANT, "a", "A"),
                ConversationMessage("u", MessageRole.USER, "b", "U")),
            preset = preset, modelContextTokens = 17,
            spresetPostScript = SPresetPostScript { value ->
                seen += value.jsonArray.size
                JsonArray(value.jsonArray.map { JsonObject(it.jsonObject + ("content" to JsonPrimitive("edited"))) })
            },
        )
        val plan = (PromptCompiler().compile(generation) as CompilationResult.Success).plan
        assertEquals(listOf(2), seen)
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.USER), plan.messages.map { it.role })
        assertEquals(listOf("edited", "edited"), plan.messages.map { it.content })
        assertEquals("b", generation.history.last().content)
    }
}
