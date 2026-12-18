package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SPresetCompilationTest {
    private val compiler = PromptCompiler()

    private fun input(options: String, instruction: String = ""): NormalGenerationInput {
        val source = """
            {
              "extensions": {"SPreset": {$options}},
              "new_chat_prompt": "",
              "prompts": [
                {"identifier":"rule", "role":"system", "content":"$instruction"},
                {"identifier":"chatHistory","marker":true},
                {"identifier":"regexes-bindings","content":"[]"}
              ],
              "prompt_order":[{"character_id":100001, "order":[
                {"identifier":"rule"},{"identifier":"chatHistory"},{"identifier":"regexes-bindings"}
              ]}]
            }
        """
        val preset = (PresetImporter().import(source.toByteArray()) as PresetImportResult.Ready).preset
        return NormalGenerationInput(
            character = CharacterAsset("card", "A").snapshot(),
            persona = Persona("player", "U"),
            history = listOf(
                ConversationMessage("m1", MessageRole.ASSISTANT, "hello", "A"),
                ConversationMessage("m2", MessageRole.USER, "read", "U"),
            ),
            preset = preset,
        )
    }

    private fun plan(input: NormalGenerationInput) = (compiler.compile(input) as CompilationResult.Success).plan

    @Test fun `imported affixes and stops reach the final plan without rewriting the chat`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false, "role":"user", "separate_chat_history":true,
              "conditional_enabled":true, "conditional_tag":"[merge]", "enable_stop_string":true, "stop_string":"END",
              "user_prefix":"{{user}}>", "char_prefix":"{{char}}>", "char_suffix":"!"}
        """, "rule[merge]")
        val result = plan(input)
        assertEquals(listOf(MessageRole.SYSTEM to "rule", MessageRole.USER to "A>hello!U>read"),
            result.messages.map { it.role to it.content })
        assertEquals(listOf("END"), result.stopStrings)
        assertEquals(result.messages.map { it.content }, result.trace.filter { it.stage == "final-message" }.map { it.content })
        assertEquals("read", input.history.last().content)
        val disabled = plan(input(""" "ChatSquash":{"enabled":false,"enable_stop_string":true,"stop_string":"END"} """, "rule[merge]"))
        assertEquals(listOf("rule[merge]", "hello", "read"), disabled.messages.map { it.content })
        assertTrue(disabled.stopStrings.isEmpty())
    }

    @Test fun `budget accounts for projected wire text and only commits the final affix expansion`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false,
              "char_prefix":"large prefix ", "user_prefix":"{{incvar::visits}}>"}
        """)
        val result = plan(input.copy(maxInputTokens = 15))
        assertEquals("1>read", result.messages.single().content)
        assertEquals("1", result.runtimeState.localVariables["visits"]?.text)
        assertEquals(13, result.tokenAccounting?.inputTokens)
        assertTrue(result.trace.any { it.stage == "context-budget" && "m1" in it.sourceIds })
        assertTrue(compiler.compile(input.copy(maxInputTokens = 12)) is CompilationResult.Failure)
        assertTrue(input.runtimeState.localVariables.isEmpty())
    }

    @Test fun `nested prompt tokens execute in closing order and never execute returned braces`() {
        val input = input(""" "MacroNest":true """,
            "{{setvar::who::{{char}}}}{{getvar::who}}|{{getvar::literal}}|{{getvar::count}}")
        val state = input.runtimeState.copy(localVariables = mapOf("literal" to MacroValue("{{incvar::count}}")))
        val result = plan(input.copy(runtimeState = state))
        assertEquals("A|{{incvar::count}}|", result.messages.first().content)
        assertFalse("count" in result.runtimeState.localVariables)
        assertEquals("A", result.runtimeState.localVariables["who"]?.text)
    }

    @Test fun `entry decision overrides both order states for one request only`() {
        val input = input("", "optional")
        val preset = input.preset.copy(prompts = input.preset.prompts.map {
            if (it.identifier != "rule") it else it.copy(raw = Json.parseToJsonElement(
                """{"spreset_condition_enabled":true}""").jsonObject)
        })
        for (enabled in listOf(true, false)) {
            val snapshot = preset.copy(promptOrder = preset.promptOrder.map {
                if (it.identifier != "rule") it else it.copy(enabled = !enabled)
            })
            val result = plan(input.copy(preset = snapshot, spresetDecisions = SPresetEntryDecisions(mapOf("rule" to enabled))))
            assertEquals(enabled, result.messages.any { it.content == "optional" })
            assertEquals(!enabled, snapshot.promptOrder.first().enabled)
        }
        val missing = plan(input.copy(preset = preset))
        assertTrue(missing.diagnostics.any { it.code == "SPRESET_CONDITION_MISSING" })
        assertFalse(missing.messages.any { it.content == "optional" })
    }

    @Test fun `failed projection never commits probe macros and keeps guidance separate`() {
        val input = input("""
            "ChatSquash":{"enabled":true,"user_prefix":"{{incvar::visits}}","parse_clewd":false,
              "enable_squashed_separator":true,"squashed_separator_regex":true,"squashed_separator_string":"["}
        """).copy(turnGuidance = "write slowly")
        val result = plan(input)
        assertTrue(result.diagnostics.any { it.code == "SPRESET_CHAT_SQUASH_SKIPPED" })
        assertFalse("visits" in result.runtimeState.localVariables)
        assertEquals(listOf("hello", "read"), result.messages.take(2).map { it.content })
        assertEquals(TURN_GUIDANCE_STAGE, result.messages.last().origin.stage)
    }

    @Test fun `affix macros resolve the first surviving history message after trimming`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false,
              "char_prefix":"large prefix ", "user_prefix":"{{firstIncludedMessageId}}>"}
        """)
        assertEquals("1>read", plan(input.copy(maxInputTokens = 15)).messages.single().content)
    }

    @Test fun `rewrite remains intact across chat squash and final request processing or aborts`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false, "user_prefix":"U>"},
            "FinalRequestProcessing":{"enabled":true,"script":"x => x"}
        """).copy(rewrite = RewriteRequest("draft", "rewrite", "keep dialogue"))
        val result = plan(input.copy(spresetFinalRequest = SPresetFinalRequest { it.copy(mode = "single") }))
        assertTrue(result.messages.first().content.contains("U>read"))
        assertEquals(input.rewrite!!.message(""), result.messages.last().copy(sources = emptyList()))
        val removed = compiler.compile(input.copy(spresetFinalRequest = SPresetFinalRequest {
            it.copy(messages = it.messages.dropLast(1))
        })) as CompilationResult.Failure
        assertTrue(removed.diagnostics.any { it.code == "REWRITE_MISSING_CONTEXT" })
    }
}
