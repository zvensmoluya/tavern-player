package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StructuredMessagesTest {
    private val call = """{"id":"c1","name":"check","arguments":{"target":5},"signature":"secret-call"}"""
    private val result = """{"tool_call_id":"c1","content":{"roll":7}}"""
    private fun group(calls: String = call, results: String = result, reason: String = "") =
        """{"enabled":true,"reasoning":"$reason","signature":"","toolCalls":[$calls],"toolResults":[$results]}"""

    private fun input(
        first: String = group(),
        second: String = group("", ""),
        depth: Boolean = false,
        forced: String = "",
        firstEnabled: Boolean = true,
        secondEnabled: Boolean = true,
        tools: String = "",
    ): NormalGenerationInput {
        val position = if (depth) 1 else 0
        val source = """
            {$tools
             "extensions":{"SPreset":{
                "MessageInjections":{"main":$first,"reply":$second},
                "OutputPreprocessing":{"enabled":true,"consumeToolCalls":true},
                "ForcedPostProcessing":{"enabled":true,"mode":"$forced"}
             }},
             "new_chat_prompt":"","squash_system_messages":true,
             "prompts":[
               {"identifier":"main","content":"","role":"system","injection_position":$position,"injection_depth":0},
               {"identifier":"reply","content":"","role":"system","injection_position":$position,"injection_depth":0},
               {"identifier":"chatHistory","marker":true}
             ],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"main","enabled":$firstEnabled},
             {"identifier":"reply","enabled":$secondEnabled},{"identifier":"chatHistory","enabled":true}]}]}
        """
        val preset = (PresetImporter().import(source.encodeToByteArray()) as PresetImportResult.Ready).preset
        return NormalGenerationInput(
            character = CharacterAsset("test", "Guide").snapshot(), persona = Persona("user", "Player"),
            history = listOf(ConversationMessage("u", MessageRole.USER, "go", "Player")),
            preset = preset,
        )
    }

    private fun compile(input: NormalGenerationInput): GenerationPlan {
        val result = PromptCompiler().compile(input)
        assertTrue(result.toString(), result is CompilationResult.Success)
        return (result as CompilationResult.Success).plan
    }

    @Test fun emptyRowsAreKeptAndPairedBeforeMergingInBothPositions() {
        for (absolute in listOf(false, true)) {
            val request = input(group(results = ""), group("", result), absolute, "single")
            val plan = compile(request)
            assertEquals(2, plan.messages.size)
            val example = plan.messages.single { it.injection != null }
            assertEquals(absolute, example == plan.messages.last())
            assertEquals(MessageRole.ASSISTANT, example.role)
            assertEquals("", example.content)
            assertEquals(listOf("main", "reply"), example.origin.sourceIds)
            assertEquals("check", example.injection!!.toolResults.single().name)
            assertEquals("secret-call", example.injection.toolCalls.single().signature)
            assertEquals(1, request.history.size)
        }
    }

    @Test fun conditionsAndTriggerOrderCannotLeaveOrphanedOrDuplicateExamples() {
        assertTrue(compile(input(firstEnabled = false)).messages.none { it.injection != null })
        val cases = listOf(
            input(group(results = ""), group("", result), secondEnabled = false),
            input(group(results = ""), group("", result), firstEnabled = false),
            input(group(), group()),
            input(group(results = result.replace("c1", "missing"))),
            input(group(results = "$result,$result")),
        )
        for (request in cases) {
            val result = PromptCompiler().compile(request) as CompilationResult.Failure
            assertTrue(result.diagnostics.any { it.code == "SPRESET_MESSAGE_PAIR_INVALID" })
        }
    }

    @Test fun protectedTurnSurvivesScriptsWithoutExposingSignaturesOrAllowingFakeReplies() {
        val plan = compile(input(first = group(reason = "example")))
        val wire = SPresetMessages.encode(plan.messages)
        assertFalse(wire.toString().contains("secret-call"))
        assertEquals("example", wire[0].jsonObject["reasoning"]!!.jsonPrimitive.content)
        assertEquals("tool", wire[1].jsonObject["role"]!!.jsonPrimitive.content)
        val changed = buildJsonObject { put("role", "user"); put("content", "go now") }
        val edited = SPresetMessages.decode(JsonArray(wire.dropLast(1) + changed), plan.messages, "script")
        assertSame(plan.messages[0], edited.first())
        assertEquals("go now", edited.last().content)
        for (bad in listOf(listOf(wire[0], changed, wire[1]), wire.drop(1), wire + wire[1], wire.take(1))) {
            assertThrows(IllegalArgumentException::class.java) {
                SPresetMessages.decode(JsonArray(bad), plan.messages, "script")
            }
        }
    }

    @Test fun accountingIncludesStructuredDataAndSchemasAndTrimsOnlyRemovableHistory() {
        val example = input()
        val empty = compile(input(firstEnabled = false)).tokenAccounting!!.inputTokens
        val withExample = compile(example).tokenAccounting!!.inputTokens
        assertTrue(withExample > empty + 50)
        val declaration = """
           "tools":[{"type":"function","function":{"name":"write","parameters":{"type":"object"}}}],
           "tool_choice":"required",
        """
        val request = input(tools = declaration)
        val full = compile(request)
        val total = full.tokenAccounting!!.inputTokens
        assertTrue(total > withExample + 50)
        assertEquals("required", full.toolChoice)
        assertEquals("write", full.tools.single().name)
        assertTrue(PromptCompiler().compile(request.copy(maxInputTokens = total - 1)) is CompilationResult.Failure)
        val history = listOf(ConversationMessage("old", MessageRole.ASSISTANT, "earlier", "Guide")) + request.history
        val trimmed = compile(request.copy(maxInputTokens = total, history = history))
        assertEquals(full.messages, trimmed.messages)
        assertEquals(total, trimmed.tokenAccounting!!.inputTokens)
    }
}
