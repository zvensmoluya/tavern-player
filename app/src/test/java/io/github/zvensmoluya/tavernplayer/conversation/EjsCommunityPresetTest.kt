package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.modelgateway.anthropic.toJson
import io.github.zvensmoluya.modelgateway.chat.toJson
import io.github.zvensmoluya.modelgateway.gemini.toJson
import io.github.zvensmoluya.modelgateway.responses.toJson
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookPosition
import io.github.zvensmoluya.tavernplayer.conversation.ejs.QuickJsEjsRuntime
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the pinned preset templates run in QuickJS. No page scripts, network or player saves. */
class EjsCommunityPresetTest {
    private val cases = mapOf<String, List<List<Int>>>(
        "e5f18f99d2cf646564bf7031db7873c81330acb082091fd986e0ea1f8d4f2a81" to emptyList(),
        "2c3a24a50aec709ca754478f26244f5650b2614e3d6f9da131c21c9a354bfc73" to emptyList(),
        "914f62ad4543747f3395542e032c6c8b9f8282505c0abcfef6c3c049398c195f" to listOf(
            listOf(183, 184, 185, 186), listOf(115), listOf(116), listOf(117), listOf(130), listOf(187)),
        "efbf48b25b2f11a872f0f1254c57e2c1681428b98cc593b9afb30dc0c4888e45" to listOf(listOf(66), listOf(67)),
    )

    @Test fun localPresetOutputsReachAllRequestFormats() = runBlocking {
        val found = mutableSetOf<String>()
        val compiler = PromptCompiler()
        val assets = File(requireNotNull(System.getProperty("mvuProbeAssets")))
        val bundle by lazy { File(assets.parentFile, "app-assets/ejs/runtime.js").readText() }
        val source = assets.toPath().resolve("../../../..").normalize().resolve("source").toFile()
        for (file in source.listFiles().orEmpty()) {
            if (!file.isFile || file.extension != "json" || file.length() > 32L * 1024 * 1024) continue
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val casesForPreset = cases[hash] ?: continue
            if (!found.add(hash)) continue
            val original = (PresetImporter().import(bytes) as PresetImportResult.Ready).preset
            for (active in listOf(emptyList<Int>()) + casesForPreset) {
                val label = "${hash.take(8)} $active"
                val ids = active.map { original.prompts[it].identifier }
                val preset = original.copy(promptOrder = original.promptOrder.map { entry ->
                    if (entry.identifier in ids) entry.copy(enabled = true) else entry
                })
                val probes = listOf("lore-before-718", "lore-after-718", "personality-718", "scenario-718", "description-718")
                val card = CharacterAsset("card", "A", description = probes[4], personality = probes[2], scenario = probes[3]).copy(
                    worldBooks = listOf(WorldBookDefinition("book", tokenBudget = 0, entries = listOf(
                        WorldBookEntryDefinition("before", constant = true, content = probes[0]),
                        WorldBookEntryDefinition("after", constant = true, content = probes[1], position = WorldBookPosition.AFTER_CHARACTER),
                    ))),
                )
                val input = NormalGenerationInput(
                    card.snapshot(), Persona("player", "U"),
                    listOf(ConversationMessage("a", MessageRole.ASSISTANT, "hello", "A"),
                        ConversationMessage("u", MessageRole.USER, "read", "U")), preset,
                )
                val cache = mutableMapOf<EjsTemplateRequest, EjsResult>()
                var evaluations = 0
                val runtime = QuickJsEjsRuntime(loadBundle = { evaluations++; bundle })
                suspend fun compile(request: NormalGenerationInput): GenerationPlan =
                    when (val result = runtime.compile(compiler, request, cache)) {
                        is CompilationResult.Success -> result.plan
                        is CompilationResult.Failure -> error("$label ${result.diagnostics.map { it.code }}")
                    }
                val plan = compile(input.copy(modelContextTokens = 32))
                assertEquals(label, active.size, evaluations)
                val outputs = ids.mapIndexedNotNull { index, id ->
                    val text = cache.entries.single { it.key.sourceId == "prompt:$id" }.value.text.trim()
                    val included = plan.messages.filter { id in it.origin.sourceIds }
                    if (active[index] == 187) {
                        assertTrue(label, text.isEmpty() && included.isEmpty())
                        null
                    } else {
                        assertTrue(label, text.isNotEmpty() && included.any { text in it.content })
                        text
                    }
                }
                // P-02 uses a broad fallback if even one variable lookup throws. Prove that
                // an actual state transition reaches the author's conditional block.
                fun withScene(status: String) = input.copy(runtimeState = input.runtimeState.copy(
                    browserChatVariables = buildJsonObject {
                        putJsonObject("stat_data") {
                            putJsonObject("主角") { put("当前状态", status) }
                            putJsonObject("世界") { put("主调", "scene-probe-718") }
                        }
                    },
                ))
                val scenes = if (active == listOf(115)) {
                    val ordinary = compile(withScene("日常"))
                    val combat = compile(withScene("战斗"))
                    fun rendered(scene: GenerationPlan) = scene.messages
                        .filter { ids.single() in it.origin.sourceIds }.joinToString("") { it.content }
                    assertTrue(label, "scene-probe-718" in rendered(ordinary))
                    assertTrue(label, rendered(combat).length > rendered(ordinary).length + 100)
                    listOf(ordinary, combat)
                } else emptyList()
                for (protocol in ModelProtocol.entries) {
                    val mapped = GenerationRequestMapper.map(connection(protocol), plan)
                    val sent = plan.requestSnapshot(mapped.preview, confirmed = true)
                    val statuses = sent.worldBookInjections!!.getValue("book")
                    for (entry in listOf("before", "after")) {
                        assertEquals("$label $protocol $entry", WorldBookInjectionStatus.INCLUDED, statuses[entry])
                    }
                    val preview = listOfNotNull(mapped.preview.systemInstruction) + mapped.preview.messages.map { it.content }
                    assertTrue("$label $protocol", preview.none { "<%" in it } &&
                        outputs.all { output -> preview.any { output in it } })
                    val body = mapped.body()
                    assertTrue("$label $protocol", "<%" !in body)
                    for (probe in probes) {
                        assertEquals("$label $protocol $probe", 1, body.split(probe).size - 1)
                        assertTrue("$label $protocol $probe", preview.any { probe in it })
                    }
                    if (scenes.isNotEmpty()) {
                        val bodies = scenes.map { GenerationRequestMapper.map(connection(protocol), it).body() }
                        assertTrue("$label $protocol", bodies.all { "scene-probe-718" in it && "<%" !in it })
                        assertTrue("$label $protocol", bodies.last().length > bodies.first().length + 100)
                    }
                }
            }
        }
        assumeTrue("Local fixtures unavailable", found == cases.keys)
    }

    private fun PreparedGenerationRequest.body() = when (this) {
        is PreparedGenerationRequest.Chat -> request.toJson()
        is PreparedGenerationRequest.Responses -> request.toJson()
        is PreparedGenerationRequest.Anthropic -> request.toJson()
        is PreparedGenerationRequest.GenerateContent -> request.toJson()
        is PreparedGenerationRequest.Interactions -> request.toJson()
    }.toString()

    private fun connection(protocol: ModelProtocol) = StoredConnection(
        id = protocol.name, name = protocol.name, templateId = protocol.name, protocol = protocol,
        apiAddress = "https://example.invalid", streamEndpoint = "https://example.invalid/stream",
        catalogEndpoint = null, authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
        selectedModel = when (protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES -> "gpt-4o"
            ModelProtocol.ANTHROPIC_MESSAGES -> "claude-sonnet-4-5-20250929"
            ModelProtocol.GEMINI_GENERATE_CONTENT, ModelProtocol.GEMINI_INTERACTIONS -> "gemini-3-flash-preview"
        },
    )
}
