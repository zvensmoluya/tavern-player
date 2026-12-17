package io.github.zvensmoluya.tavernplayer.conversation

import io.github.zvensmoluya.tavernplayer.content.PresetImportResult
import io.github.zvensmoluya.tavernplayer.content.PresetImporter
import io.github.zvensmoluya.tavernplayer.content.WorldBookDefinition
import io.github.zvensmoluya.tavernplayer.content.WorldBookEntryDefinition
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun toolHostSource(): String =
    File(requireNotNull(System.getProperty("webRuntimeAssets"))).resolveSibling("tool-host.js").readText()

internal fun presetWithBindings(vararg bindings: Pair<String, String>) = buildJsonObject {
    putJsonArray("prompts") {
        bindings.forEach { (id, _) -> addJsonObject { put("identifier", id); put("content", "Story rules") } }
        addJsonObject { put("identifier", "chatHistory"); put("marker", true) }
    }
    putJsonArray("prompt_order") {
        addJsonObject {
            put("character_id", 100001)
            putJsonArray("order") {
                (bindings.map { it.first } + "chatHistory").forEach { id ->
                    addJsonObject { put("identifier", id); put("enabled", true) }
                }
            }
        }
    }
    putJsonObject("extensions") {
        putJsonObject("SPreset") {
            putJsonObject("ToolBindings") {
                for ((id, code) in bindings) putJsonObject(id) {
                    put("enabled", true); put("valid", true); put("code", code); put("uuid", "uuid-$id")
                }
            }
        }
    }
}.toString().encodeToByteArray()

internal val purchaseTool = """
    const price = 3;
    return {
      name: "buy", displayName: "购买", description: "Spend credits",
      parameters: { type:"object", properties: {count:{type:"integer",minimum:1}}, required:["count"] },
      async formatMessage({count}) { return "买入 " + count; },
      async action({count}) {
        const vars = getVariables();
        vars.balance = (vars.balance ?? 10) - count * price;
        await TavernHelper.replaceVariables(vars);
        return {remaining:getVariables().balance, name:substitudeMacros("{{user}}"), user:SillyTavern.getContext().name1};
      }
    };
""".trimIndent()

class QuickJsSPresetToolsTest {
    private val character = CharacterAsset("test", name = "Guide", worldBooks = listOf(WorldBookDefinition("book",
        entries = listOf(WorldBookEntryDefinition("note", content = "Before"))))).snapshot()
    private val message = ConversationMessage("u", MessageRole.USER, "Go", "Traveler")
    private val record = ConversationRecord(id = "chat", character = character, persona = Persona("player", "Traveler"),
        turns = listOf(ConversationTurn("turn", MessageRole.USER, listOf(MessageVariant("v", message)))),
        executionMode = ConversationExecutionMode.BROWSER, createdAtEpochMillis = 1, updatedAtEpochMillis = 1)
    private val compiler = PromptCompiler()
    private val args = buildJsonObject { put("count", 2) }

    private fun input(vararg tools: Pair<String, String>) = NormalGenerationInput(
        character, record.persona, listOf(message),
        (PresetImporter().import(presetWithBindings(*tools)) as PresetImportResult.Ready).preset,
        conversationId = record.id,
    )

    private fun testTools(block: suspend (QuickJsSPresetTools) -> Unit) = runBlocking {
        val tools = QuickJsSPresetTools(::toolHostSource)
        try { block(tools) } finally { tools.close() }
    }

    private suspend fun prepare(tools: QuickJsSPresetTools, request: NormalGenerationInput) =
        tools.prepare(request, record.copy(presetToolsAuthorization = request.preset.toolKey()), compiler)

    @Test fun authorizedClosuresUseTheActualHelperAndReturnTypedValues() = testTools { tools ->
        val request = input("shop" to purchaseTool, "duplicate" to purchaseTool,
            "broken" to "return {};", "fake" to purchaseTool.replace("\"buy\"", "\"player_roll_dice\""))
        val active = prepare(tools, request)
        assertEquals(active.toolDiagnostics.toString(), listOf("buy"), active.boundTools.map { it.name })
        assertEquals(listOf("duplicate", "broken", "fake"), active.toolDiagnostics.map { it.sourceId })
        val output = tools.execute("buy", args, request.runtimeState)
        assertEquals("购买", output.displayName)
        assertEquals("买入 2", output.formattedMessage)
        assertEquals(JsonPrimitive(4), output.result.jsonObject["remaining"])
        assertEquals(JsonPrimitive("Traveler"), output.result.jsonObject["name"])
        assertEquals(JsonPrimitive("Traveler"), output.result.jsonObject["user"])
        assertEquals(JsonPrimitive(4), tools.proposal!!.runtimeState.browserChatVariables["balance"])
        assertTrue(record.runtimeState.browserChatVariables.isEmpty())
        assertTrue(runCatching { tools.execute("buy", args, request.runtimeState) }.isFailure)
    }

    @Test fun inactiveOrChangedCodeNeedsNoInterpreter() = runBlocking {
        var loaded = 0
        val tools = QuickJsSPresetTools { loaded++; error("must not evaluate") }
        try {
            val original = input("shop" to purchaseTool)
            val changed = input("shop" to purchaseTool.replace("price = 3", "price = 5"))
            val approved = record.copy(presetToolsAuthorization = original.preset.toolKey())
            assertTrue(tools.prepare(original, record, compiler).boundTools.isEmpty())
            assertTrue(tools.prepare(changed, approved, compiler).boundTools.isEmpty())
            val disabled = original.copy(preset = original.preset.copy(
                promptOrder = original.preset.promptOrder.map { it.copy(enabled = false) }))
            assertEquals(approved.presetToolsAuthorization, disabled.preset.toolKey())
            assertTrue(tools.prepare(disabled, approved, compiler).boundTools.isEmpty())
            assertEquals(0, loaded)
        } finally { tools.close() }
    }

    @Test fun messageWorldBookAndVariableChangesShareOneStagedView() = testTools { tools ->
        val code = """
            return {name:"write",description:"Edit note",parameters:{type:"object"},
              async action() {
                if (typeof fetch !== "undefined" || typeof __playerToolRequest !== "undefined") throw Error();
                await setChatMessages([{message_id:0,message:"Updated"}]);
                await updateWorldbookWith("book", async es => es.map(e => ({...e,content:getChatMessages(-1)[0].message})));
                await insertOrAssignVariables({ready:true},{type:"message",message_id:0});
                return [(await getWorldbook("book"))[0].content, getVariables({type:"message"}).ready,
                  SillyTavern.getContext().chat[0].mes, typeof getLoadedPresetName()];
              }};
        """
        val active = prepare(tools, input("write" to code))
        assertEquals(active.toolDiagnostics.toString(), 1, active.boundTools.size)
        val output = tools.execute("write", args, active.runtimeState)
        assertFalse(output.stealth)
        assertEquals("""["Updated",true,"Updated","string"]""", output.result.toString())
        assertEquals("Updated", tools.proposal!!.turns.single().selected.message.content)
        assertEquals("Before", tools.proposal!!.worldBookState.editedContent["note"])
        assertEquals("Go", record.turns.single().selected.message.content)
        assertEquals("Before", record.character.worldBooks.single().entries.single().content)
    }

    @Test fun runawayDefinitionCannotHangTheTurnOrReachTheModel() = testTools { tools ->
        val active = prepare(tools, input("broken" to "while(true) {}"))
        assertTrue(active.boundTools.isEmpty())
        assertTrue(active.toolDiagnostics.isNotEmpty())
        assertNull(tools.proposal)
    }

    @Test fun actionFailureCannotPublishAnyPriorWrite() = testTools { tools ->
        val code = purchaseTool.replace("return {remaining", "throw Error('no'); return {remaining")
        val active = prepare(tools, input("bad" to code))
        assertEquals(active.toolDiagnostics.toString(), 1, active.boundTools.size)
        assertTrue(runCatching { tools.execute("buy", args, active.runtimeState) }.isFailure)
        assertNull(tools.proposal)
    }
}
