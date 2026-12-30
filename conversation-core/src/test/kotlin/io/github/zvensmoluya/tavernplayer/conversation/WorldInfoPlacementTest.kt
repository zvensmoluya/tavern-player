package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.content.CharacterCardImporter
import io.github.zvensmoluya.tavernplayer.content.CharacterImportResult
import io.github.zvensmoluya.tavernplayer.content.ContentRole
import io.github.zvensmoluya.tavernplayer.content.PresetExporter
import io.github.zvensmoluya.tavernplayer.content.PresetGenerationTrigger
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldInfoPlacementTest {
    private val compiler = PromptCompiler()
    private val card = (CharacterCardImporter().import("""
        {"spec":"chara_card_v3","spec_version":"3.0","data":{
          "name":"A","first_mes":"Hello","description":"portrait","personality":"quiet","scenario":"port",
          "character_book":{"entries":[
            {"id":1,"comment":"前置","keys":[],"enabled":true,"constant":true,"position":"before_char",
             "insertion_order":100,"extensions":{},"content":"north {{user}}"},
            {"id":2,"comment":"后置","keys":[],"enabled":true,"constant":true,"position":"after_char",
             "insertion_order":101,"extensions":{},"content":"south"}
          ]}}}
    """.trimIndent().encodeToByteArray()) as CharacterImportResult.Ready).character.snapshot()
    private val book = card.worldBooks.single()
    private val before = book.entries.first()
    private val after = book.entries.last()
    private val preset = BuiltInPresets.default
    private val input = NormalGenerationInput(card, Persona("p", "Reader"),
        listOf(ConversationMessage("u", MessageRole.USER, "Continue.", "Reader")), preset)

    private fun plan(request: NormalGenerationInput): GenerationPlan = when (val result = compiler.compile(request)) {
        is CompilationResult.Success -> result.plan
        is CompilationResult.Failure -> error(result.diagnostics.toString())
    }

    @Test fun blankFormatsPreserveCardTextAcrossTurns() {
        val baseline = plan(input).messages
        for (format in listOf("", " \n\t ")) {
            val settings = preset.controlSettings.copy(worldInfoFormat = format, personalityFormat = "", scenarioFormat = "")
            val request = input.copy(preset = preset.copy(controlSettings = settings))
            val first = plan(request)
            val next = plan(request.copy(runtimeState = first.runtimeState))
            for (turn in listOf(first, next)) {
                assertEquals(baseline, turn.messages)
                assertEquals(listOf("north Reader", "south"), turn.messages.filter { it.origin.stage == "world-book" }.map { it.content })
                assertTrue(turn.worldBookInjections!!.getValue(book.id).values.all { it == WorldBookInjectionStatus.INCLUDED })
            }
        }
    }

    @Test fun missingSlotsUseOnlyRuntimePlacementAndDoNotActivateUnusedDefinitions() {
        val partial = preset.copy(
            prompts = preset.prompts.filterNot { it.identifier == "worldInfoAfter" }.map {
                if (it.identifier == "worldInfoBefore") it.copy(role = ContentRole.USER, content = "unused") else it
            },
            promptOrder = preset.promptOrder.filterNot { it.identifier.startsWith("worldInfo") },
            controlSettings = preset.controlSettings.copy(worldInfoFormat = "[{0}]"),
        )
        val exported = PresetExporter.exportToJson(partial)
        val turn = plan(input.copy(preset = partial))
        val texts = turn.messages.map { it.content }
        assertEquals(listOf("[north Reader]", "[south]"), turn.messages.filter { it.origin.stage == "world-book" }.map {
            assertEquals(MessageRole.SYSTEM, it.role)
            assertFalse(it.required)
            it.content
        })
        assertTrue(texts.indexOf("[north Reader]") < texts.indexOf("portrait"))
        assertTrue(texts.indexOf("[south]") in (texts.indexOf("port") + 1) until texts.indexOf("Continue."))
        assertEquals(2, turn.trace.count { it.stage == "world-info-fallback" })
        assertEquals(exported, PresetExporter.exportToJson(partial))
        assertFalse(turn.contextNotes.any { it.title.startsWith("世界书") })
    }

    @Test fun missingDefinitionsHonorExistingOrderAndExplicitOff() {
        val raw = """
            {"prompts":[{"identifier":"chatHistory","marker":true},{"identifier":"charDescription","marker":true}],
             "prompt_order":[{"character_id":100001,"order":[
               {"identifier":"worldInfoAfter","enabled":true},{"identifier":"charDescription","enabled":true},
               {"identifier":"worldInfoBefore","enabled":false},{"identifier":"chatHistory","enabled":true}
             ]}]}
        """.trimIndent()
        val imported = (PresetImporter().import(raw.encodeToByteArray()) as PresetImportResult.Ready).preset
        val turn = plan(input.copy(preset = imported))
        assertEquals("south", turn.messages.first().content)
        assertFalse(turn.messages.any { "north" in it.content })
        assertTrue(before.id in turn.activatedWorldBookEntries)
        assertTrue(turn.contextNotes.any { "前置" in it.title && "worldInfoBefore" in it.text && "关闭" in it.text })
    }

    @Test fun fallbackBeforeHistoryKeepsBudgetAndManualEntriesSeparate() {
        val minimal = preset.copy(promptOrder = listOf(PromptOrderEntry("chatHistory")),
            controlSettings = preset.controlSettings.copy(newChatPrompt = "", squashSystemMessages = true))
        val forced = before.copy(id = "forced", content = "required text")
        val request = input.copy(
            preset = minimal,
            character = card.copy(worldBooks = listOf(book.copy(entries = listOf(before, forced)))),
            worldBookState = ConversationWorldBookState(playerOverrides = mapOf(
                book.id to mapOf(forced.id to WorldBookEntryOverride(WorldBookEntryMode.FORCED)))),
        )
        val full = plan(request)
        assertEquals(listOf("north Reader\n\nrequired text", "Continue."), full.messages.map { it.content })
        val limited = plan(request.copy(character = card.copy(worldBooks = listOf(
            book.copy(entries = listOf(before, forced), tokenBudget = 0)))))
        assertEquals(listOf("required text", "Continue."), limited.messages.map { it.content })
        assertTrue(limited.contextNotes.any { "前置" in it.title && "世界书预算" in it.text })
        val clipped = plan(request.copy(maxInputTokens = requireNotNull(limited.tokenAccounting).inputTokens))
        assertEquals(limited.messages, clipped.messages)
        assertTrue(clipped.contextNotes.any { "前置" in it.title && "上下文预算" in it.text })
    }

    @Test fun templateThatClearsTheFormattedSlotIsReportedWithoutReinsertingRawText() {
        val settings = preset.controlSettings.copy(worldInfoFormat = "<% if (false) { %>{0}<% } %>")
        val turn = plan(input.copy(preset = preset.copy(controlSettings = settings), ejsRenderer = { EjsResult("") }))
        assertFalse(turn.messages.any { "north" in it.content || "south" in it.content })
        assertEquals(2, turn.contextNotes.count { "wi_format" in it.text && "结果为空" in it.text })
    }

    @Test fun disabledAndConditionalSlotsStayClosedButManualInjectionStillWorks() {
        val controlled = preset.copy(
            promptOrder = preset.promptOrder.map { if (it.identifier == "worldInfoBefore") it.copy(enabled = false) else it },
            prompts = preset.prompts.map {
                if (it.identifier == "worldInfoAfter") it.copy(raw = buildJsonObject { put("spreset_condition_enabled", true) }) else it
            },
        )
        val request = input.copy(preset = controlled, spresetDecisions = SPresetEntryDecisions(mapOf("worldInfoAfter" to false)))
        val turn = plan(request)
        assertTrue(turn.messages.none { it.origin.stage == "world-book" })
        assertTrue(turn.contextNotes.any { "前置" in it.title && "关闭" in it.text })
        assertTrue(turn.contextNotes.any { "后置" in it.title && "条件" in it.text })
        val forced = plan(request.copy(worldBookState = ConversationWorldBookState(playerOverrides = mapOf(
            book.id to mapOf(before.id to WorldBookEntryOverride(WorldBookEntryMode.FORCED))))))
        assertTrue(forced.messages.single { "north" in it.content }.required)
        assertFalse(forced.contextNotes.any { "前置" in it.title })
    }

    @Test fun explicitGenerationTypeAndDepthAreHonored() {
        val filtered = preset.copy(prompts = preset.prompts.map {
            if (it.identifier == "worldInfoBefore") it.copy(triggers = setOf(PresetGenerationTrigger.REGENERATE),
                injectionPosition = InjectionPosition.ABSOLUTE, injectionDepth = 0, role = ContentRole.USER) else it
        })
        val normal = plan(input.copy(preset = filtered))
        assertTrue(normal.contextNotes.any { "前置" in it.title && "生成类型" in it.text })
        val retry = plan(input.copy(preset = filtered, runtimeState = input.runtimeState.copy(lastGenerationType = "regenerate")))
        val lore = retry.messages.single { "north" in it.content }
        assertEquals(MessageRole.USER, lore.role)
        assertEquals(lore, retry.messages.last())
    }

    @Test fun formatWithoutBodyPreservesLiteralButDoesNotClaimTheEntriesWereSent() {
        val changed = preset.copy(controlSettings = preset.controlSettings.copy(worldInfoFormat = "static wrapper"))
        val turn = plan(input.copy(preset = changed))
        assertEquals(2, turn.messages.count { it.content == "static wrapper" })
        assertTrue(turn.worldBookInjections!!.getValue(book.id).values.all { it == WorldBookInjectionStatus.NOT_INCLUDED })
        assertEquals(2, turn.contextNotes.count { "wi_format" in it.text && "{0}" in it.text })
        assertTrue(turn.diagnostics.any { it.code == "WORLD_INFO_FORMAT_MISSING_PLACEHOLDER" })
    }

    @Test fun emptyTextMissingHistoryAndDisabledExamplesHaveDistinctReasons() {
        val entries = listOf(before.copy(content = "{{setvar::flag::yes}}"),
            after.copy(position = WorldBookPosition.AT_DEPTH),
            before.copy(id = "example", comment = "示例", position = WorldBookPosition.EXAMPLES_TOP))
        val partial = preset.copy(promptOrder = preset.promptOrder.filterNot { it.identifier == "chatHistory" }.map {
            if (it.identifier == "dialogueExamples") it.copy(enabled = false) else it
        })
        val turn = plan(input.copy(character = card.copy(worldBooks = listOf(book.copy(entries = entries))), preset = partial))
        assertTrue(turn.contextNotes.any { "前置" in it.title && "正文为空" in it.text })
        assertTrue(turn.contextNotes.any { "后置" in it.title && "chatHistory" in it.text && "缺少" in it.text })
        assertTrue(turn.contextNotes.any { "示例" in it.title && "dialogueExamples" in it.text && "关闭" in it.text })
    }
}
