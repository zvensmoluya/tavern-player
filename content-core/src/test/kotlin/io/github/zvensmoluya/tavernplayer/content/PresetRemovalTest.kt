package io.github.zvensmoluya.tavernplayer.content

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetRemovalTest {
    private val importer = PresetImporter { "test" }
    private fun load(json: String) = (importer.import(json.encodeToByteArray()) as PresetImportResult.Ready).preset
    private fun roundTrip(preset: PresetAsset) = load(PresetExporter.export(preset).decodeToString())

    @Test fun deleteConditionalAndUnusedDefinitionsFromAllBucketsWithoutRecreatingLegacyPrompts() {
        val source = load("""
            {"prompts":[{"identifier":"main","spreset_condition_enabled":true},
                {"identifier":"unused"},{"identifier":"chatHistory"},
                {"identifier":"special","marker":true},{"identifier":"SPresetSettings","content":"{}"},
                {"identifier":"regexes-bindings","content":"[]"}],
             "prompt_order":[
                {"character_id":100000,"order":[{"identifier":" main "},{"identifier":"chatHistory"}]},
                {"character_id":42,"order":[{"identifier":"unused"}],"preserve":8},
                {"character_id":100001,"order":[{"identifier":"main"},{"identifier":"chatHistory"}]}],
             "main_prompt":"old main","jailbreak_prompt":"old jailbreak","nsfw_prompt":"old nsfw",
             "extensions":{"other":{"main":"must stay"}}}
        """)
        val current = source.copy(initialState = PresetInitialState(source.source))
        val plan = current.planRemoval(current.prompts.mapTo(mutableSetOf()) { it.identifier })
        assertEquals(setOf("main", "unused", "jailbreak", "nsfw"), plan.promptIds)
        assertEquals(4, plan.count)
        val edited = current.remove(plan)
        assertEquals(current.contentSha256, edited.contentSha256)
        assertSame(current.initialState, edited.initialState)
        assertTrue("main_prompt" in edited.initialState!!.source)
        assertEquals(current.source["extensions"], edited.source["extensions"])
        val exported = roundTrip(edited)
        assertEquals(listOf("chatHistory", "special", "SPresetSettings", "regexes-bindings"),
            exported.prompts.map { it.identifier })
        assertTrue(PresetImporter.LEGACY_PROMPT_FIELDS.keys.none { it in exported.source })
        val buckets = exported.source.getValue("prompt_order").jsonArray
        assertEquals(JsonPrimitive(8), buckets[1].jsonObject["preserve"])
        for (bucket in buckets) {
            assertTrue(bucket.jsonObject.getValue("order").jsonArray.all {
                it.jsonObject["identifier"] == JsonPrimitive("chatHistory")
            })
        }
        assertEquals(exported.source, roundTrip(exported).source)
    }

    @Test fun refuseToEmptyTheOnlyOrderAndIgnoreUnknownSelections() {
        val asset = load("""{"prompts":[{"identifier":"only"}],
            "prompt_order":[{"character_id":100001,"order":[{"identifier":"only"}]}]}""")
        val blocked = asset.planRemoval(setOf("only"))
        assertTrue(blocked.isEmpty)
        assertTrue(blocked.warnings.isNotEmpty())
        assertSame(asset, asset.remove(blocked))
        assertSame(asset, asset.remove(asset.planRemoval(setOf("unknown"))))
    }

    @Test fun removeSplitExampleInEitherDirectionAndPreserveTheOtherParallelPair() {
        val config = """{
            "ToolBindings":{"call":{"code":"remove()"},"r1":{"code":"remove1()"},"r2":{"code":"keep()"}},
            "MessageInjections":{
              "call":{"enabled":true,"reasoning":"kept","toolCalls":[{"name":"a","id":"1"},{"name":"b","id":"2"}],"toolResults":[]},
              "r1":{"enabled":true,"toolCalls":[],"toolResults":[{"tool_call_id":"1","content":"first"}]},
              "r2":{"enabled":true,"toolCalls":[],"toolResults":[{"toolCallId":"2","content":"second"}]}},
            "FinalRequestProcessing":{"enabled":false,"script":"use('call')"},"future":{"call":1}}"""
        val preset = load("""
            {"prompts":[{"identifier":"call"},{"identifier":"r1"},{"identifier":"r2"},
              {"identifier":"chatHistory","marker":true},{"identifier":"SPresetSettings","content":${JsonPrimitive(config)}}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"call"},{"identifier":"r1"},
                {"identifier":"r2"},{"identifier":"chatHistory"}]}],"extensions":{"SPreset":$config}}
        """)
        val plan = preset.planRemoval(setOf("r1"))
        assertTrue(plan.warnings.any { "工具" in it })
        assertTrue(plan.warnings.any { "结构化" in it })
        val edited = preset.remove(plan)
        assertEquals(setOf("call", "r2"), edited.sPreset.toolBindings.keys)
        assertFalse("r1" in edited.sPreset.messageInjections)
        assertEquals(listOf("2"), edited.sPreset.messageInjections.getValue("call").toolCalls.map { it.id })
        assertEquals("kept", edited.sPreset.messageInjections.getValue("call").reasoning)
        val next = roundTrip(edited.remove(edited.planRemoval(setOf("call"))))
        assertTrue(next.sPreset.messageInjections.getValue("r2").toolResults.isEmpty())
        assertEquals(setOf("r2"), next.sPreset.toolBindings.keys)
        val legacy = next.prompts.single { it.identifier == "SPresetSettings" }
        val settings = next.source.getValue("extensions").jsonObject["SPreset"]!!.jsonObject
        assertEquals(settings, Json.parseToJsonElement(legacy.content))
        assertEquals(JsonPrimitive(1), settings.getValue("future").jsonObject["call"])
        assertEquals("use('call')", next.sPreset.finalRequestProcessing.script)
        assertEquals(legacy.content, legacy.raw["content"]?.let { (it as JsonPrimitive).content })
    }

    @Test fun consecutiveRemovalsKeepIdlessLegacyRulesAlignedAcrossExports() {
        val preset = load("""
            {"prompts":[{"identifier":"chatHistory"}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory"}]}],
             "regex_scripts":[{"scriptName":"First"},{"scriptName":"Second"},{"scriptName":"Third"}]}
        """)
        val once = roundTrip(preset.remove(preset.planRemoval(regexIds = setOf("preset-regex-0"))))
        val twice = roundTrip(once.remove(once.planRemoval(regexIds = setOf("preset-regex-1"))))
        assertEquals("Third", twice.regexScripts.single().name)
        assertEquals(JsonPrimitive("Third"), twice.source.getValue("regex_scripts").jsonArray.single().jsonObject["scriptName"])
    }

    @Test fun ambiguousRegexIdsStayIntactWhenDeletingOtherRules() {
        val preset = load("""
            {"prompts":[{"identifier":"chatHistory"}],
             "prompt_order":[{"character_id":100001,"order":[{"identifier":"chatHistory"}]}],
             "regex_scripts":[{"id":"a","scriptName":"First"},{"id":"a","scriptName":"Second"},{"id":"b"}]}
        """)
        val plan = preset.planRemoval(regexIds = setOf("a", "b"))
        assertEquals(setOf("b"), plan.regexIds)
        assertEquals(listOf("First", "Second"), roundTrip(preset.remove(plan)).regexScripts.map { it.name })
    }

    @Test fun partialAndCompleteRegexRemovalAlsoCleansEveryFallbackSourceAndGroupIndex() {
        val rules = """[{"id":"a","scriptName":"A"},{"id":"b","scriptName":"B"}]"""
        val config = """{"RegexBinding":{"regexes":$rules,"other":1}}"""
        val bucket = """"xiaobai_ext":{"regexBindings":{"scripts":$rules}}"""
        val preset = load("""
            {"prompts":[{"identifier":"chatHistory"},{"identifier":"SPresetSettings","content":${JsonPrimitive(config)}},
                {"identifier":"regexes-bindings","content":${JsonPrimitive(rules)}}],
             "prompt_order":[{"character_id":100000,"order":[], $bucket},
                {"character_id":100001,"order":[{"identifier":"chatHistory"}], $bucket}],
             "regex_scripts":$rules,"extensions":{"SPreset":$config,"regex_scripts":$rules,
                "baibaiToolkit":{"regexGroups":{"scripts":{"a":{"order":1},"b":{"order":2}},"version":3}}}}
        """)
        val partial = roundTrip(preset.remove(preset.planRemoval(regexIds = setOf("a"))))
        assertEquals(listOf("b"), partial.regexScripts.map { it.id })
        val second = Json.parseToJsonElement("""[{"id":"b","scriptName":"B"}]""")
        assertEquals(second, partial.source["regex_scripts"])
        for (bucketValue in partial.source.getValue("prompt_order").jsonArray) {
            assertEquals(second, bucketValue.jsonObject.getValue("xiaobai_ext").jsonObject.getValue("regexBindings").jsonObject["scripts"])
        }
        val extensions = partial.source.getValue("extensions").jsonObject
        assertEquals(second, extensions.getValue("SPreset").jsonObject.getValue("RegexBinding").jsonObject["regexes"])
        val group = extensions.getValue("baibaiToolkit").jsonObject.getValue("regexGroups").jsonObject
        assertEquals(setOf("b"), group.getValue("scripts").jsonObject.keys)
        assertEquals(JsonPrimitive(3), group["version"])
        assertEquals(second, Json.parseToJsonElement(partial.prompts.last().content))
        assertEquals(extensions["SPreset"], Json.parseToJsonElement(partial.prompts[1].content))
        val cleared = partial.remove(partial.planRemoval(regexIds = setOf("b")))
        assertTrue(roundTrip(cleared).regexScripts.isEmpty())
        assertTrue(importer.restoreLegacyRegex(cleared).regexScripts.isEmpty())
        assertEquals(cleared.source, roundTrip(cleared).source)
        assertEquals(JsonObject(emptyMap()), cleared.source.getValue("extensions").jsonObject
            .getValue("baibaiToolkit").jsonObject.getValue("regexGroups").jsonObject["scripts"])
    }
}
