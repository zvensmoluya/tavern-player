package io.github.zvensmoluya.tavernplayer.content

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SPresetTest {
    private val importer = PresetImporter { "preset" }

    private fun preset(
        extensions: String = "{}",
        settings: String = "",
        bindings: String = "",
        xiaobai: String = "[]",
    ): PresetAsset {
        val json = """
            {
                "prompts":[
                    {"identifier":"main","role":"model","content":"hello",
                     "spreset_condition_enabled":true,"spreset_condition_script":"({model}) => !!model"},
                    {"identifier":"SPresetSettings","content":${JsonPrimitive(settings)}},
                    {"identifier":"regexes-bindings","content":${JsonPrimitive(bindings)}}
                ],
                "prompt_order":[{},{"character_id":100001,"order":[{"identifier":"main","enabled":true}],
                    "xiaobai_ext":{"regexBindings":{"scripts":$xiaobai}}}],
                "extensions":$extensions
            }
        """
        return (importer.import(json.encodeToByteArray()) as PresetImportResult.Ready).preset
    }

    private fun roundTrip(preset: PresetAsset) = (importer.import(PresetExporter.export(preset)) as PresetImportResult.Ready).preset

    @Test
    fun localCommunityPresetsKeepTheirNativeRuleOrderWithoutActivatingOptionalFeatures() {
        val expected = mapOf(
            "e5f18f99d2cf646564bf7031db7873c81330acb082091fd986e0ea1f8d4f2a81" to 29,
            "2c3a24a50aec709ca754478f26244f5650b2614e3d6f9da131c21c9a354bfc73" to 9,
            "914f62ad4543747f3395542e032c6c8b9f8282505c0abcfef6c3c049398c195f" to 43,
            "efbf48b25b2f11a872f0f1254c57e2c1681428b98cc593b9afb30dc0c4888e45" to 15,
        )
        val found = mutableSetOf<String>()
        for (file in File("../source").listFiles().orEmpty()) {
            if (!file.isFile || file.extension != "json" || file.length() > 32L * 1024 * 1024) continue
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val count = expected[hash] ?: continue
            found += hash
            val preset = (importer.import(bytes) as PresetImportResult.Ready).preset
            val source = Json.parseToJsonElement(bytes.decodeToString().removePrefix("\uFEFF")).jsonObject
            val native = source.getValue("extensions").jsonObject.getValue("regex_scripts").jsonArray
            assertEquals(hash, count, preset.regexScripts.size)
            assertEquals(hash, native.map { it.jsonObject["id"] }, roundTrip(preset).regexScripts.map { JsonPrimitive(it.id) })
            assertFalse(preset.sPreset.chatSquash.enabled || preset.sPreset.macroNest)
            assertFalse(preset.sPreset.chatSquash.squashedPostScriptEnable)
            assertFalse(preset.sPreset.finalRequestProcessing.enabled || preset.sPreset.outputPreprocessing.enabled)
            assertTrue(preset.sPreset.forcedPostProcessing.isNullOrEmpty())
            assertTrue(preset.prompts.none { it.spresetConditionEnabled })
            assertTrue(preset.diagnostics.none { it.code == "UNSUPPORTED_SPRESET_FEATURE" })
        }
        assumeTrue("Local fixtures unavailable", found == expected.keys)
    }

    @Test
    fun readsCurrentExtensionBeforeLegacyPromptAndKeepsOpaqueSettings() {
        val source = preset(
            extensions = """
                {"SPreset":{"MacroNest":true,"future":42,"ChatSquash":{
                    "enabled":true,"role":"follow","separate_chat_history":true,"conditional_enabled":true,
                    "conditional_tag":"#merge","parse_clewd":false,"re_split":true,"user_prefix":"player:",
                    "enable_stop_string":true,"stop_string":"[\"a\",\"a\",\"b\",\"\"]"}}}
            """,
            settings = """{"MacroNest":false,"ChatSquash":{"enabled":false}}""",
        )
        val restored = roundTrip(source)
        assertTrue(restored.sPreset.macroNest)
        assertEquals(
            ChatSquashSettings(
                enabled = true, role = "follow", separateChatHistory = true, conditionalEnabled = true,
                conditionalTag = "#merge", parseClewd = false, reSplit = true, userPrefix = "player:",
                enableStopString = true, stopString = """["a","a","b",""]""",
            ),
            restored.sPreset.chatSquash,
        )
        assertEquals(listOf("a", "b"), restored.sPreset.stopStrings)
        assertEquals(JsonPrimitive(42), restored.source["extensions"]!!.jsonObject["SPreset"]!!.jsonObject["future"])
        val main = restored.prompts.first()
        assertTrue(main.spresetConditionEnabled)
        assertEquals("({model}) => !!model", main.spresetConditionScript)
        assertEquals(ContentRole.ASSISTANT, main.role)
        assertEquals(source.contentSha256, restored.contentSha256)
    }

    @Test
    fun legacyConfigRecomputesOnPromptChangeAndDisabledSquashDoesNotStopGeneration() {
        val original = preset(settings = """{"MacroNest":true,"ChatSquash":{"enable_stop_string":true}}""")
        assertTrue(original.sPreset.macroNest)
        assertTrue(original.sPreset.stopStrings.isEmpty())
        val edited = original.copy(prompts = original.prompts.map {
            if (it.identifier == "SPresetSettings") it.copy(
                content = """{"ChatSquash":{"enabled":true,"enable_stop_string":true,"stop_string":"End:"}}""",
            ) else it
        })
        assertFalse(edited.sPreset.macroNest)
        assertEquals(listOf("End:"), edited.sPreset.stopStrings)
        assertEquals(edited.sPreset, roundTrip(edited).sPreset)
    }

    @Test
    fun populatedNativeRulesAlwaysWinAndDeletingAllRemovesStaleCopiesButKeepsOtherFields() {
        val source = preset(
            extensions = """{"regex_scripts":[{"id":"n"}],"SPreset":{"RegexBinding":{"regexes":[{"id":"s"}],"future":7}}}""",
            settings = """{"RegexBinding":{"regexes":[{"id":"old"}]},"MacroNest":true}""",
            bindings = """[{"id":"older"}]""",
            xiaobai = """[{"id":"extra"}]""",
        )
        assertEquals("n", source.regexScripts.single().id)
        val cleared = roundTrip(source.copy(regexScripts = emptyList()))
        assertTrue(cleared.regexScripts.isEmpty())
        val binding = cleared.source["extensions"]!!.jsonObject["SPreset"]!!.jsonObject["RegexBinding"]!!.jsonObject
        assertTrue(binding["regexes"]!!.jsonArray.isEmpty())
        assertEquals(JsonPrimitive(7), binding["future"])
        assertTrue(cleared.prompts[1].content.contains("MacroNest"))
        assertEquals("[]", cleared.prompts[2].content)
    }

    @Test
    fun emptyNativeListFallsBackToBindingsAndOnlyAddsMissingHistoricalIds() {
        val source = preset(
            extensions = """{"regex_scripts":[],"SPreset":{"RegexBinding":{"regexes":[{"id":"r","disabled":true}]}}}""",
            bindings = """[{"id":"older"}]""",
            xiaobai = """[{"id":"r"},{"id":"x"},{"id":"x"}]""",
        )
        assertEquals(listOf("r", "x"), source.regexScripts.map { it.id })
        assertTrue(source.regexScripts.first().disabled)
        val edited = source.copy(regexScripts = listOf(source.regexScripts.first().copy(disabled = false)))
        val restored = roundTrip(edited)
        assertEquals("r", restored.regexScripts.single().id)
        assertFalse(restored.regexScripts.single().disabled)
        val oldest = preset(bindings = """[{"id":"older"}]""")
        assertEquals("older", roundTrip(oldest).regexScripts.single().id)
        assertTrue(roundTrip(oldest.copy(regexScripts = emptyList())).regexScripts.isEmpty())
    }

    @Test
    fun readsStructuredCallsAndResultsFromCurrentAndLegacySettings() {
        val config = """
            {"MessageInjections":{
                "main":{"enabled":true,"reasoning":"reason","signature":"signed","toolCalls":[
                    {"id":" a ","function":{"name":" roll ","arguments":"{\"size\":6}"},"signature":"call"},
                    {"id":"b","name":"count","arguments":{"max":9}}
                ],"toolResults":[]},
                "result":{"enabled":true,"toolCalls":[],"toolResults":[
                    {"tool_call_id":" a ","name":" roll ","content":{"number":4},"is_error":true},
                    {"toolCallId":"b","content":"two"}
                ]},
                "disabled":{"enabled":false}
            },
            "OutputPreprocessing":{"enabled":true,"consumeToolCalls":true,
                "toolCallFormatter":{"enabled":true,"script":"x => x.defaultText"}}}
        """
        val legacy = preset(settings = config)
        val asset = roundTrip(preset(extensions = """{"SPreset":$config}"""))
        assertEquals(legacy.sPreset, asset.sPreset)
        assertTrue(asset.diagnostics.none { it.code.endsWith("SPRESET_FEATURE") || it.code == "INVALID_SPRESET_SETTING" })
        val bindings = asset.sPreset.messageInjections
        assertEquals(setOf("main", "result"), bindings.keys)
        val main = bindings.getValue("main")
        assertEquals("reason", main.reasoning)
        assertEquals("signed", main.signature)
        assertEquals(PresetToolCall("a", "roll", Json.parseToJsonElement("""{"size":6}""").jsonObject, "call"), main.toolCalls[0])
        assertEquals(JsonPrimitive(9), main.toolCalls[1].arguments["max"])
        val results = bindings.getValue("result").toolResults
        assertEquals(PresetToolResult("a", "roll", Json.parseToJsonElement("""{"number":4}"""), true), results.first())
        assertEquals(PresetToolResult("b", content = JsonPrimitive("two")), results.last())
        assertEquals(SPresetScriptSettings(true, "x => x.defaultText"), asset.sPreset.outputPreprocessing.toolCallFormatter)
    }

    @Test
    fun rejectsOnlyBrokenInjectionBindingsAndRetainsTheirOriginalJson() {
        val source = """
            {"SPreset":{"MessageInjections":{
                "ok":{"enabled":true,"reasoning":"test","toolCalls":[],"toolResults":[]},
                "duplicate":{"enabled":true,"toolCalls":[{"name":"a","id":"x"},{"name":"b","id":"x"}],"toolResults":[]},
                "badJson":{"enabled":true,"toolCalls":[{"name":"a","id":"1","arguments":"[]"}],"toolResults":[]},
                "noId":{"enabled":true,"toolCalls":[],"toolResults":[{"name":"a"}]},
                "badShape":{"enabled":true,"toolCalls":{},"toolResults":[]}
            }}}
        """
        val asset = roundTrip(preset(extensions = source))
        assertEquals(setOf("ok"), asset.sPreset.messageInjections.keys)
        assertEquals(Json.parseToJsonElement(source), asset.source["extensions"])
        assertEquals(4, asset.diagnostics.count { it.code == "INVALID_SPRESET_SETTING" })
        assertEquals(asset.diagnostics, asset.currentCompatibilityDiagnostics())
    }

    @Test
    fun toolBindingsAreParsedButNeverEvaluatedOnImportAndRetainOpaqueFields() {
        val settings = """{"ToolBindings":{
            "z":{"code":"throw new Error('never run');","uuid":"id","enabled":true,"valid":true,"future":5},
            "a":{"code":"invalid JS","enabled":false,"valid":true},
            "unverified":{"code":"example","enabled":true},
            "stringFlag":{"code":"example","enabled":"true","valid":true},
            "bad":{"enabled":true,"valid":true,"code":[]}
        }}"""
        val current = preset(extensions = """{"SPreset":$settings}""")
        val legacy = preset(settings = settings)
        for (asset in listOf(current, legacy)) {
            val restored = roundTrip(asset)
            val bindings = restored.sPreset.toolBindings
            assertEquals(listOf("z", "a", "unverified", "stringFlag"), bindings.keys.toList())
            assertEquals(SPresetToolBinding("throw new Error('never run');", "id", enabled = true, valid = true), bindings["z"])
            assertFalse(bindings.getValue("a").enabled)
            assertFalse(bindings.getValue("unverified").valid)
            assertFalse(bindings.getValue("stringFlag").enabled)
            assertTrue(restored.diagnostics.none { it.code == "UNSUPPORTED_SPRESET_FEATURE" })
            assertTrue(restored.diagnostics.any { it.code == "INVALID_SPRESET_SETTING" && it.source == "SPreset.ToolBindings.bad" })
        }
        assertEquals(Json.parseToJsonElement(settings), roundTrip(current).source["extensions"]!!.jsonObject["SPreset"])
        assertEquals(settings, roundTrip(legacy).prompts.single { it.identifier == "SPresetSettings" }.content)
        assertTrue(preset(extensions = """{"SPreset":{}}""", settings = settings).sPreset.toolBindings.isEmpty())
    }

    @Test
    fun onlyTheOrderOfToolIdentifiersAffectsTheCanonicalObjectFingerprint() {
        fun asset(entries: String) = preset(extensions = """{"SPreset":{"ToolBindings":{$entries}}}""")
        val first = """"z":{"code":"return {};","enabled":true,"valid":true}"""
        val reordered = """"z":{"valid":true,"enabled":true,"code":"return {};"}"""
        val second = """"a":{"code":"return {};","enabled":true,"valid":true}"""
        val original = asset("$first,$second")
        assertEquals(original.contentSha256, roundTrip(original).contentSha256)
        assertEquals(original.contentSha256, asset("$reordered,$second").contentSha256)
        assertFalse(original.contentSha256 == asset("$second,$first").contentSha256)
        fun hash(value: String) = PresetExporter.fingerprint(Json.parseToJsonElement(value))
        assertEquals(hash("""{"ToolBindings":{"a":1,"z":2}}"""), hash("""{"ToolBindings":{"z":2,"a":1}}"""))
    }

    @Test
    fun malformedSettingsArePreservedAndOnlyEnabledUnsupportedProcessorsAreReported() {
        val broken = roundTrip(preset(settings = "{oops", bindings = "bad"))
        assertEquals("{oops", broken.prompts[1].content)
        assertEquals("bad", broken.prompts[2].content)
        assertTrue(broken.diagnostics.any { it.code == "INVALID_SPRESET_SETTING" })
        assertTrue(broken.diagnostics.any { it.code == "INVALID_SPRESET_REGEX" })
        assertEquals(SPresetSettings(), broken.sPreset)
        val partial = preset(extensions = """
            {"SPreset":{"ChatSquash":{"role":"bad","enabled":true},
            "ForcedPostProcessing":{"enabled":true,"mode":"strict"},
            "OutputPreprocessing":{"enabled":true,"script":"x => x.chunk","consumeToolCalls":true},
            "FinalRequestProcessing":{"enabled":true,"script":"x => x.request"}}}
        """)
        assertEquals("assistant", partial.sPreset.chatSquash.role)
        assertTrue(partial.sPreset.chatSquash.enabled)
        assertTrue(partial.diagnostics.none { it.code == "UNSUPPORTED_SPRESET_FEATURE" })
        val restored = roundTrip(partial).sPreset
        assertEquals("strict", restored.forcedPostProcessing)
        assertEquals(SPresetScriptSettings(true, "x => x.request"), restored.finalRequestProcessing)
        assertEquals(SPresetScriptSettings(true, "x => x.chunk", consumeToolCalls = true), restored.outputPreprocessing)
        val previous = partial.diagnostics.first().copy(
            code = "UNSUPPORTED_SPRESET_FEATURE", source = "SPreset.OutputPreprocessing.consumeToolCalls",
        )
        val stale = partial.copy(diagnostics = partial.diagnostics + previous)
        assertEquals(partial.diagnostics.toSet(), stale.currentCompatibilityDiagnostics().toSet())
    }
}
