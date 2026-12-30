package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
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

    @Test fun `full history reaches affix expansion and each macro is committed once`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false,
              "char_prefix":"A>", "user_prefix":"{{incvar::visits}}>"}
        """)
        val result = plan(input.copy(modelContextTokens = 15))
        assertEquals("A>hello1>read", result.messages.single().content)
        assertEquals("1", result.runtimeState.localVariables["visits"]?.text)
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

    @Test fun `affix macros resolve the first included history message independently of context size`() {
        val input = input("""
            "ChatSquash":{"enabled":true, "parse_clewd":false,
              "char_prefix":"A>", "user_prefix":"{{firstIncludedMessageId}}>"}
        """)
        assertEquals("A>hello0>read", plan(input.copy(modelContextTokens = 15)).messages.single().content)
    }

    @Test fun `final script sees resolved macros and all messages once and can select its own history`() {
        val input = input("""
            "FinalRequestProcessing":{"enabled":true,"script":"x => x"}
        """, "first={{firstIncludedMessageId}}").copy(modelContextTokens = 1, modelOutputTokens = 500)
        var calls = 0
        val result = plan(input.copy(spresetFinalRequest = SPresetFinalRequest { draft ->
            calls++
            assertEquals(listOf("first=0", "hello", "read"), draft.messages.map { it.content })
            assertEquals(500, draft.outputLimit)
            draft.copy(messages = draft.messages.filterNot { "m1" in it.origin.sourceIds }, outputLimit = 250)
        }))
        assertEquals(1, calls)
        assertEquals(listOf("first=0", "read"), result.messages.map { it.content })
        assertEquals(250, result.maxOutputTokens)
        assertEquals(listOf("hello", "read"), input.history.map { it.content })
    }

    @Test fun `a script merging lore into new text loses attribution without proving the lore was dropped`() {
        val base = input("""
            "FinalRequestProcessing":{"enabled":true,"script":"x => x"}
        """)
        val entry = WorldBookEntryDefinition("setting", content = "secret harbour", constant = true)
        val card = base.character.copy(worldBooks = listOf(WorldBookDefinition("book", entries = listOf(entry))))
        fun transformed(content: String): GenerationPlan =
            plan(base.copy(character = card, spresetFinalRequest = SPresetFinalRequest { draft ->
                val rows = Json.parseToJsonElement("""[{"role":"user","content":"$content"}]""")
                draft.copy(messages = SPresetMessages.decode(rows, draft.messages, "spreset-final-request"))
            }))
        val merged = transformed("setting: secret harbour; read")
        assertEquals(WorldBookInjectionStatus.UNCONFIRMED, merged.worldBookInjections?.get("book")?.get(entry.id))
        assertTrue(merged.contextNotes.any { "无法确认" in it.text })
        assertEquals(WorldBookInjectionStatus.NOT_INCLUDED,
            transformed("read").worldBookInjections?.get("book")?.get(entry.id))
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
