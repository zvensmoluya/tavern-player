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

    @Test fun missingTraditionalFieldsReturnBetweenWorldEntriesWithoutChangingThePreset() {
        val fields = setOf("charDescription", "charPersonality", "scenario")
        val settings = preset.controlSettings.copy(
            personalityFormat = "Traits: {{personality}}", scenarioFormat = "Place: {{scenario}}", newChatPrompt = "",
        )
        for (missing in fields.map { setOf(it) } + listOf(fields, fields + setOf("worldInfoBefore", "worldInfoAfter"))) {
            val partial = preset.copy(
                prompts = preset.prompts.filterNot { it.identifier in missing },
                promptOrder = preset.promptOrder.filterNot { it.identifier in missing },
                controlSettings = settings,
            )
            val original = PresetExporter.exportToJson(partial)
            val turn = plan(input.copy(preset = partial))
            assertEquals(missing.toString(), listOf("north Reader", "portrait", "Traits: quiet", "Place: port", "south", "Continue."),
                turn.messages.filterNot { it.origin.sourceIds == listOf("main") }.map { it.content })
            assertEquals(original, PresetExporter.exportToJson(partial))
        }
    }

    @Test fun explicitCharacterFieldOrderAndDisabledPositionsSurviveMissingDefinitionsOnImport() {
        val source = """
            {"new_chat_prompt":"","prompts":[{"identifier":"chatHistory","marker":true}],
             "prompt_order":[{"character_id":100001,"order":[
               {"identifier":"scenario","enabled":true},{"identifier":"charDescription","enabled":false},
               {"identifier":"charPersonality","enabled":true},{"identifier":"chatHistory","enabled":true}
             ]}]}
        """.trimIndent()
        val imported = (PresetImporter().import(source.encodeToByteArray()) as PresetImportResult.Ready).preset
        val turn = plan(input.copy(preset = imported))
        assertEquals(listOf("north Reader", "port", "quiet", "south", "Continue."), turn.messages.map { it.content })
    }

    @Test fun customMacrosCanPlaceCharacterFieldsWithoutDuplicateFallbacks() {
        val order = listOf(PromptOrderEntry("main"), PromptOrderEntry("chatHistory"))
        for (template in listOf(
            "{{scenario}} / {{description}} / {{personality}}",
            "{{charScenario}} / {{charDescription}} / {{charPersonality}}",
        )) {
            val custom = preset.copy(
                promptOrder = order,
                prompts = preset.prompts.map { if (it.identifier == "main") it.copy(content = template) else it },
                controlSettings = preset.controlSettings.copy(newChatPrompt = ""),
            )
            val turn = plan(input.copy(preset = custom, character = card.copy(worldBooks = emptyList())))
            assertEquals(listOf("port / portrait / quiet", "Continue."), turn.messages.map { it.content })
        }
    }

    @Test fun characterFallbackFollowsEffectiveOverridesAndOriginalReferences() {
        val profile = card.copy(worldBooks = emptyList(), personality = "", scenario = "")
        for (marker in listOf("main", "jailbreak")) {
            val custom = preset.copy(
                promptOrder = preset.promptOrder.filter { it.identifier == marker || it.identifier == "chatHistory" },
                controlSettings = preset.controlSettings.copy(newChatPrompt = ""),
            )
            for ((template, overrideText, expected) in listOf(
                Triple("Profile: {{description}}", "Card rules", listOf("Card rules", "portrait")),
                Triple("Profile", "Card {{charDescription}}", listOf("Card portrait")),
                Triple("Profile: {{description}}", "Card {{original}}", listOf("Card Profile: portrait")),
            )) {
                val character = if (marker == "main") profile.copy(systemPrompt = overrideText)
                    else profile.copy(postHistoryInstructions = overrideText)
                val active = custom.copy(prompts = preset.prompts.map {
                    if (it.identifier == marker) it.copy(content = template) else it
                })
                val turn = plan(input.copy(character = character, preset = active))
                val rules = turn.messages.filter { it.role == MessageRole.SYSTEM }.map { it.content }
                assertEquals("$marker $overrideText", expected.sorted(), rules.sorted())
            }
        }
    }

    @Test fun skippedMainCannotActivateACardOverrideOrSuppressMissingDescription() {
        val profile = card.copy(worldBooks = emptyList(), personality = "", scenario = "", systemPrompt = "Card: {{description}}")
        val custom = preset.copy(
            promptOrder = listOf(PromptOrderEntry("main"), PromptOrderEntry("chatHistory")),
            prompts = preset.prompts.map {
                if (it.identifier == "main") it.copy(triggers = setOf(PresetGenerationTrigger.REGENERATE)) else it
            },
            controlSettings = preset.controlSettings.copy(newChatPrompt = ""),
        )
        val request = input.copy(character = profile, preset = custom)
        assertEquals(listOf("portrait", "Continue."), plan(request).messages.map { it.content })
        val retry = plan(request.copy(runtimeState = input.runtimeState.copy(lastGenerationType = "regenerate")))
        assertEquals(listOf("Card: portrait", "Continue."), retry.messages.map { it.content })
    }

    @Test fun conditionalCharacterFieldsAndUnusedMacrosAreNotTreatedAsActiveDefinitions() {
        val custom = preset.copy(
            promptOrder = preset.promptOrder.filterNot { it.identifier == "scenario" }.map {
                if (it.identifier == "charDescription") it.copy(enabled = false) else it
            },
            prompts = preset.prompts.map {
                when (it.identifier) {
                    "charPersonality" -> it.copy(raw = buildJsonObject { put("spreset_condition_enabled", true) })
                    "enhanceDefinitions" -> it.copy(content = "Unused: {{scenario}}")
                    else -> it
                }
            },
        )
        val turn = plan(input.copy(preset = custom, spresetDecisions = SPresetEntryDecisions(mapOf("charPersonality" to false))))
        val texts = turn.messages.map { it.content }
        assertEquals(1, texts.count { it == "port" })
        assertFalse(texts.any { it in setOf("portrait", "quiet", "Unused: port") })
    }

    @Test fun fallbackBeforeHistoryIncludesConstantAndManualEntriesEvenWithZeroBookBudget() {
        val minimal = preset.copy(promptOrder = listOf(PromptOrderEntry("chatHistory")),
            controlSettings = preset.controlSettings.copy(newChatPrompt = "", squashSystemMessages = true))
        val forced = before.copy(id = "forced", content = "required text")
        val request = input.copy(
            preset = minimal,
            character = card.copy(description = "", personality = "", scenario = "",
                worldBooks = listOf(book.copy(entries = listOf(before, forced), tokenBudget = 0))),
            modelContextTokens = 1,
            worldBookState = ConversationWorldBookState(playerOverrides = mapOf(
                book.id to mapOf(forced.id to WorldBookEntryOverride(WorldBookEntryMode.FORCED)))),
        )
        val full = plan(request)
        assertEquals(listOf("north Reader\n\nrequired text", "Continue."), full.messages.map { it.content })
        assertTrue(full.messages.first().required)
        assertEquals(mapOf(before.id to WorldBookInjectionStatus.INCLUDED, forced.id to WorldBookInjectionStatus.INCLUDED),
            full.worldBookInjections?.get(book.id))
        assertFalse(full.contextNotes.any { it.title.startsWith("世界书") })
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
