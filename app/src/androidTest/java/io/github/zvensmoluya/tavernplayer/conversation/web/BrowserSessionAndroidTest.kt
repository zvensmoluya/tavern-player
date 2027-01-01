package io.github.zvensmoluya.tavernplayer.conversation.web

import io.github.zvensmoluya.tavernplayer.conversation.blockingGet

import android.webkit.WebView
import androidx.core.view.allViews
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zvensmoluya.tavernplayer.app.AppGraph
import io.github.zvensmoluya.tavernplayer.characters.CharacterCover
import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.content.BrowserProgram
import io.github.zvensmoluya.tavernplayer.content.BrowserProgramReader
import io.github.zvensmoluya.tavernplayer.content.BrowserScriptSource
import io.github.zvensmoluya.tavernplayer.content.BuiltInPresets
import io.github.zvensmoluya.tavernplayer.presets.PresetLibraryState
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingTheme
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class BrowserSessionAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun openSavedAndNewChatsWithDefaultPreset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = AppGraph(context)
        val root = File(context.cacheDir, "chat-open-${UUID.randomUUID()}")
        val presets = PresetRepository(root)
        fun repository() = ConversationRepository(root, graph.promptCompiler, prepareBrowser = graph.browserEnvironment::prepare)
        fun create(store: ConversationRepository, name: String) = runBlocking {
            store.create(CharacterAsset(name, name = name, firstMessage = "Hello"), Persona("p", "User"), presets.captureActive()).id
        }
        try {
            val saved = repository().use { create(it, "Saved") }
            repository().use { store ->
                val session = compose.runOnUiThread {
                    ConversationSession(graph.connectionRepository, graph.promptCompiler, graph.conversationGenerator,
                        store, presets, browserEnvironment = graph.browserEnvironment)
                }
                try {
                    compose.setContent {
                        TavernPlayerTheme {
                            ChatScreen(session.uiState.collectAsState().value, ChatScreenActions(
                                updateInput = session::updateInput, send = {}, cancel = {}, retry = {},
                                selectModel = { _, _ -> }, reset = {}, openModels = {}),
                                browserEnvironment = graph.browserEnvironment, browserInvoke = session::invokeBrowser)
                        }
                    }
                    fun open(id: String, name: String) {
                        compose.runOnUiThread { session.loadConversation(id) }
                        compose.waitUntil(15_000) { session.uiState.value.let { it.conversationId == id && !it.busy } }
                        compose.onNodeWithText(name).assertIsDisplayed()
                        compose.onNodeWithTag("chatInput").assertIsDisplayed()
                    }
                    open(saved, "Saved")
                    open(create(store, "New"), "New")
                } finally {
                    val closed = compose.runOnUiThread { session.close() }
                    runBlocking { closed.join() }
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun rapidSelectionLoadsTheLastPresetScriptWithTheUpdatedLibrary() {
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val character = CharacterAsset("preset-switch", name = "Actor").snapshot()
        val record = ConversationRecord(id = "switch", character = character, persona = Persona("p", "User"),
            turns = emptyList(), createdAtEpochMillis = 1, updatedAtEpochMillis = 1, executionMode = ConversationExecutionMode.BROWSER)
        val presets = listOf("A", "B", "C").map { BuiltInPresets.default.copy(id = it, name = "Preset $it", builtIn = false) }
        var library = PresetLibraryState(presets, "A")
        val programs = presets.associate { preset ->
            val script = "/*" + "x".repeat(120_000) + "*/replaceVariables({source:'${preset.id}', selected:getLoadedPresetName()});"
            val source = BrowserScriptSource("preset:shared", "/scripts/0", script, BrowserProgramReader.sha256(script), true)
            preset.id to Json.encodeToJsonElement(BrowserProgram.serializer(), BrowserProgram(sources = listOf(source)))
        }
        fun state() = ChatUiState(conversationId = record.id, character = character, executionMode = record.executionMode,
            loadingConnections = false, browserSnapshot = buildJsonObject {
                BrowserConversation.snapshot(record).forEach { (key, value) -> put(key, value) }
                put("presetLibrary", library.browserView)
                put("presetId", library.activePresetId)
                put("presetProgram", programs.getValue(library.activePresetId))
            })
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val starts = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var web: WebView
        lateinit var session: BrowserSession
        fun waitFor(id: String) {
            compose.waitUntil(30_000) { starts.lastOrNull() == "$id/Preset $id" || errors.isNotEmpty() }
            assertTrue(errors.joinToString(), errors.isEmpty())
        }
        try {
            compose.runOnUiThread {
                web = WebView(compose.activity)
                compose.activity.setContentView(web)
                session = BrowserSession(web, graph.browserEnvironment, state(), { _, _, method, args ->
                    check(method == "variables.replace")
                    val data = args.getValue("data").jsonObject
                    starts.add(data.getValue("source").jsonPrimitive.content + "/" + data.getValue("selected").jsonPrimitive.content)
                    buildJsonObject { put("value", JsonNull) }
                }, { _, _ -> }, errors::add)
                session.start()
            }
            waitFor("A")
            compose.runOnUiThread {
                for (id in listOf("B", "A", "B", "C")) {
                    library = library.withActive(id)
                    session.update(state())
                }
            }
            waitFor("C")
            compose.runOnUiThread {
                library = library.withActive("B")
                session.update(state())
            }
            waitFor("B")
        } finally {
            compose.runOnUiThread { session.release(); web.destroy() }
        }
    }

    @Test fun authorPagesShareObjectsAndSynchronousEventsThroughProductionSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = AppGraph(context)
        val root = File(context.cacheDir, "web-session-${UUID.randomUUID()}")
        val repository = ConversationRepository(root, graph.promptCompiler, prepareBrowser = graph.browserEnvironment::prepare)
        val pages = """<div>Scene time</div>
```html
<body><p>Provider</p><script>
initializeGlobal('Shared', {count:0, increment(){this.count++}});
eventOn('shared-event', value => {Shared.increment(); value.provider=true});
</script></body>
```

> ```html
> <head><title>Consumer</title></head><script>
> (async()=>{await waitGlobalInitialized('Shared');
> const value={};eventEmitAndWait('shared-event',value);
> let isolated=false;try{parent.parent.document.title}catch(e){isolated=true}
> replaceVariables({count:Shared.count,provider:value.provider,same:Shared===parent.Shared,isolated});
> })().catch(error=>toastr.error(error.message));
> </script>
> ```"""
        val saved = AtomicReference(runBlocking { repository.create(CharacterAsset("session-audit", name = "Actor", firstMessage = pages),
            Persona("p", "User"), BuiltInPresets.default) })
        val failures = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var web: WebView
        lateinit var session: BrowserSession
        fun state() = saved.get().let { record -> ChatUiState(conversationId = record.id, character = record.character,
            executionMode = record.executionMode, loadingConnections = false,
            browserSnapshot = JsonObject(BrowserConversation.snapshot(record) +
                ("program" to Json.encodeToJsonElement(BrowserProgram.serializer(), record.character.browserProgram!!)))) }
        try {
            compose.runOnUiThread {
                web = WebView(compose.activity); compose.activity.setContentView(web)
                session = BrowserSession(web, graph.browserEnvironment, state(), { actor, revision, method, args ->
                    BrowserConversation.authorize(saved.get(), actor, revision)
                    saved.set(repository.save(BrowserConversation.apply(saved.get(), actor, method, args)))
                    session.update(state())
                    buildJsonObject { put("snapshot", BrowserConversation.snapshot(saved.get())); put("value", JsonNull) }
                }, { _, _ -> }, failures::add)
                session.start()
            }
            compose.waitUntil(30_000) { saved.get().runtimeState.browserChatVariables["count"] == JsonPrimitive(1) || failures.isNotEmpty() }
            assertTrue(failures.joinToString(), failures.isEmpty())
            val variables = saved.get().runtimeState.browserChatVariables
            assertEquals(JsonPrimitive(1), variables["count"])
            listOf("provider", "same", "isolated").forEach { assertEquals(it, JsonPrimitive(true), variables[it]) }
        } finally {
            compose.runOnUiThread { session.release(); web.destroy() }
            root.deleteRecursively()
        }
    }
    @Test fun originalPageSavesThroughProductionBridgeAndReopensFromDurableState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = AppGraph(context)
        val root = File(context.cacheDir, "web-audit-${UUID.randomUUID()}")
        val repository = ConversationRepository(root, graph.promptCompiler, prepareBrowser = graph.browserEnvironment::prepare)
        val page = """```html
<body><input id="field" style="width:220px;height:42px" oninput="replaceVariables({...getVariables(),input:this.value})"><p id="ready">Browser runtime</p><img id="image" style="width:80px;height:1px" src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9H0AAAAASUVORK5CYII="><script>
setTimeout(()=>document.getElementById('image').style.height='180px',300);
let isolated=false;try{parent.parent.document.title}catch(e){isolated=true}
const previous=getVariables();replaceVariables({...previous,boots:(previous.boots||0)+1,isolated,bridge:typeof PlayerBridge});
</script></body>
```"""
        val initial = runBlocking { repository.create(CharacterAsset("web-audit", name = "Actor", firstMessage = page),
            Persona("p", "User"), BuiltInPresets.default) }
        val saved = AtomicReference(initial)
        val failures = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var web: WebView
        lateinit var session: BrowserSession
        fun state(record: ConversationRecord) = ChatUiState(conversationId = record.id, character = record.character,
            executionMode = record.executionMode, loadingConnections = false,
            browserSnapshot = JsonObject(BrowserConversation.snapshot(record) + ("program" to Json.encodeToJsonElement(BrowserProgram.serializer(), record.character.browserProgram!!))))
        fun mount() = compose.runOnUiThread {
            web = WebView(compose.activity)
            compose.activity.setContentView(web)
            session = BrowserSession(web, graph.browserEnvironment, state(saved.get()), { actor, revision, method, args ->
                BrowserConversation.authorize(saved.get(), actor, revision)
                val next = repository.save(BrowserConversation.apply(saved.get(), actor, method, args))
                saved.set(next)
                session.update(state(next))
                buildJsonObject { put("snapshot", BrowserConversation.snapshot(next)); put("value", JsonNull) }
            }, { _, _ -> }, failures::add)
            session.start()
        }
        try {
            mount()
            compose.waitUntil(30_000) { saved.get().runtimeState.browserChatVariables["boots"] == JsonPrimitive(1) || failures.isNotEmpty() }
            assertTrue(failures.joinToString(), failures.isEmpty())
            assertEquals(JsonPrimitive(true), saved.get().runtimeState.browserChatVariables["isolated"])
            assertEquals(JsonPrimitive("undefined"), saved.get().runtimeState.browserChatVariables["bridge"])
            val coordinates = AtomicReference<JsonArray>()
            val coordinateReady = java.util.concurrent.CountDownLatch(1)
            compose.runOnUiThread {
                web.evaluateJavascript("JSON.stringify((()=>{const r=document.querySelector('article iframe').getBoundingClientRect();return [r.x,r.y,r.height,window.innerWidth]})())") {
                    coordinates.set(Json.parseToJsonElement(Json.parseToJsonElement(it).jsonPrimitive.content).jsonArray)
                    coordinateReady.countDown()
                }
            }
            assertTrue(coordinateReady.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val location = IntArray(2)
            compose.runOnUiThread { web.getLocationOnScreen(location); web.requestFocus() }
            val scale = web.width / coordinates.get()[3].jsonPrimitive.float
            val x = (coordinates.get()[0].jsonPrimitive.float + 20) * scale + location[0]
            val y = (coordinates.get()[1].jsonPrimitive.float + 20) * scale + location[1]
            val instrument = InstrumentationRegistry.getInstrumentation()
            val time = android.os.SystemClock.uptimeMillis()
            instrument.sendPointerSync(android.view.MotionEvent.obtain(time, time, android.view.MotionEvent.ACTION_DOWN, x, y, 0))
            instrument.sendPointerSync(android.view.MotionEvent.obtain(time, time + 50, android.view.MotionEvent.ACTION_UP, x, y, 0))
            instrument.waitForIdleSync()
            instrument.sendStringSync("hello")
            compose.waitUntil(15_000) { saved.get().runtimeState.browserChatVariables["input"] == JsonPrimitive("hello") || failures.isNotEmpty() }
            assertTrue(failures.toString(), failures.isEmpty())
            val heightReady = java.util.concurrent.CountDownLatch(1)
            val frameHeight = AtomicReference(0f)
            compose.runOnUiThread { web.evaluateJavascript("document.querySelector('article iframe').getBoundingClientRect().height") {
                frameHeight.set(Json.parseToJsonElement(it).jsonPrimitive.float); heightReady.countDown()
            } }
            assertTrue(heightReady.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Image resize must expand its containing frame", frameHeight.get() > 180)
            repeat(3) { compose.runOnUiThread { session.update(state(saved.get())) } }
            compose.runOnUiThread { session.release(); web.destroy() }
            val reopened = ConversationRepository(root, graph.promptCompiler).blockingGet(initial.id)!!
            // A web asset update changes the fingerprint between the two mounts.
            saved.set(reopened.copy(character = reopened.character.copy(browserProgram =
                reopened.character.browserProgram!!.copy(runtimeFingerprint = "previous-build"))))
            assertEquals(JsonPrimitive(1), saved.get().runtimeState.browserChatVariables["boots"])
            mount()
            compose.waitUntil(30_000) { saved.get().runtimeState.browserChatVariables["boots"] == JsonPrimitive(2) || failures.isNotEmpty() }
            assertTrue(failures.joinToString(), failures.isEmpty())
            assertEquals(JsonPrimitive(2), saved.get().runtimeState.browserChatVariables["boots"])
        } finally {
            compose.runOnUiThread { session.release(); web.destroy() }
            root.deleteRecursively()
        }
    }
    @Test fun processRecoveryWithExternalTermination() {
        val phase = InstrumentationRegistry.getArguments().getString("webRecoveryPhase")
        org.junit.Assume.assumeTrue("Run in two instrumentation processes with webRecoveryPhase prepare/recover", phase != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.filesDir, "web-process-audit")
        val repository = ConversationRepository(root, PromptCompiler(), idFactory = { "process-record" })
        val pid = File(root, "pid.txt")
        if (phase == "prepare") {
            runBlocking {
                val record = repository.create(CharacterAsset("sample", name = "Actor", firstMessage = "Opening"),
                    Persona("p", "User"), BuiltInPresets.default)
                repository.save(BrowserConversation.apply(record, BrowserActor("page"), "variables.replace",
                    buildJsonObject { put("type", "chat"); putJsonObject("data") { put("checkpoint", 42) } }))
            }
            pid.writeText(android.os.Process.myPid().toString())
        } else {
            assertEquals("recover", phase)
            assertNotEquals(pid.readText().trim().toInt(), android.os.Process.myPid())
            val record = repository.blockingGet("process-record")!!
            assertEquals(ConversationExecutionMode.BROWSER, record.executionMode)
            assertEquals(JsonPrimitive(42), record.runtimeState.browserChatVariables["checkpoint"])
            assertEquals(record.runtimeState.browserChatVariables, record.turns.last().selected.nativeHead()!!.browserChatVariables)
            root.deleteRecursively()
        }
    }

    @Test fun messagePencilOpensEditorAndSavesLongTextWithKeyboardVisible() {
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val message = ConversationMessage("reply", MessageRole.ASSISTANT, "门外有人。\n\n".repeat(60), "守灯人")
        val record = ConversationRecord(id = "editor", character = CharacterAsset("card", name = "守灯人").snapshot(),
            persona = Persona("p", "旅人"), turns = listOf(ConversationTurn("turn", message.role,
                listOf(MessageVariant("variant", message)))), createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            executionMode = ConversationExecutionMode.BROWSER)
        val state = ChatUiState(conversationId = record.id, character = record.character,
            messages = listOf(ChatMessageState(message)), browserSnapshot = BrowserConversation.snapshot(record))
        val saved = AtomicReference<String>()
        compose.setContent {
            ChatScreen(state, ChatScreenActions(updateInput = {}, send = {}, cancel = {}, retry = {},
                selectModel = { _, _ -> }, reset = {}, openModels = {}, editMessage = { id, text, mode ->
                    assertEquals(message.id, id)
                    assertEquals(MessageEditMode.TEXT_ONLY, mode)
                    saved.set(text)
                }), browserEnvironment = graph.browserEnvironment)
        }
        val web = compose.runOnIdle { compose.activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
        val tapped = java.util.concurrent.atomic.AtomicBoolean(false)
        compose.waitUntil(20_000) {
            if (!tapped.get()) compose.runOnUiThread {
                web.evaluateJavascript("(() => { const b=document.querySelector('button[aria-label=编辑消息]'); " +
                    "if (!b) return false; b.click(); return true; })()") { if (it == "true") tapped.set(true) }
            }
            tapped.get()
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("webMessageEditor").fetchSemanticsNodes().isNotEmpty() }
        val editor = compose.onNodeWithTag("webMessageEditor")
        editor.assertIsDisplayed()
        compose.onNodeWithText("保存文字").assertIsNotEnabled()
        editor.performClick()
        editor.performTextReplacement("门外的脚步停了。")
        compose.onNodeWithText("另开分支").assertIsDisplayed()
        compose.onNodeWithText("保存文字").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("门外的脚步停了。", saved.get()) }
        editor.assertDoesNotExist()
    }

    private fun useChatWindowInsets() {
        // 与 MainActivity 的键盘避让方式一致，避免测试窗口平移整个页面。
        compose.runOnUiThread {
            @Suppress("DEPRECATION")
            compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (android.os.Build.VERSION.SDK_INT >= 30) compose.activity.enableEdgeToEdge()
        }
    }

    @Test fun expandingAndCollapsingDraftKeepsReadingPositionAndInputFocus() {
        useChatWindowInsets()
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val passage = "暮色落在河面上。船夫把最后一捆芦苇搬上岸，解开了系在木桩上的缆绳。\n\n" +
            "见你走近，他停下手里的活，朝对岸指了指。\n\n「等那边的灯亮了，我就开船。」\n\n"
        val message = ConversationMessage("reply", MessageRole.ASSISTANT, passage.repeat(20), "船夫")
        val draft = "我提起行囊，沿着长满青苔的石阶走到岸边。船舱里空荡荡的，只有一只旧竹篓。\n\n" +
            "「要是一直等不到呢？」\n\n河面没有一丝风。我攥紧了口袋里那封信，望向对岸。"
        val record = androidx.compose.runtime.mutableStateOf(ConversationRecord(
            id = "composer", character = CharacterAsset("card", name = "船夫").snapshot(),
            persona = Persona("p", "旅人"), turns = listOf(ConversationTurn("turn", message.role,
                listOf(MessageVariant("variant", message)))), createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            draft = draft, executionMode = ConversationExecutionMode.BROWSER))
        compose.setContent {
            val chat = record.value
            val state = ChatUiState(conversationId = chat.id, character = chat.character, input = chat.draft,
                messages = listOf(ChatMessageState(message)), browserSnapshot = BrowserConversation.snapshot(chat))
            TavernPlayerTheme {
                ChatScreen(state, ChatScreenActions(updateInput = { record.value = record.value.withDraft(it) },
                    send = {}, cancel = {}, retry = {}, selectModel = { _, _ -> }, reset = {}, openModels = {},
                    back = { fail("全屏书写应先收起，不应离开对话") }),
                    browserEnvironment = graph.browserEnvironment, startAtOpening = true)
            }
        }
        fun currentWeb() = compose.runOnIdle { compose.activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
        val web = currentWeb()
        compose.waitUntil(20_000) { compose.runOnUiThread { web.height > 0 && web.contentHeight > web.height } }
        compose.runOnUiThread { web.evaluateJavascript("window.scrollTo(0, 300)", null) }
        compose.waitUntil(10_000) { compose.runOnUiThread { web.scrollY > 100 } }
        val reading = compose.runOnIdle { web.scrollY }

        val input = compose.onNodeWithTag("chatInput")
        input.performClick()
        input.performTextInputSelection(TextRange(draft.length))
        compose.onNodeWithTag("expandChatInput").assertIsDisplayed().performClick()
        assertSame(web, currentWeb())
        input.assertIsFocused().assertTextEquals(draft)
        input.performTextInput("灯亮了")
        compose.onNodeWithTag("collapseChatInput").assertIsDisplayed().performClick()
        input.assertIsFocused().assertTextEquals(draft + "灯亮了")
        input.performTextInput("。")
        compose.onNodeWithTag("expandChatInput").performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("collapseChatInput").assertDoesNotExist()
        compose.onNodeWithTag("webChatContent").assertIsDisplayed()
        assertSame(web, currentWeb())
        compose.runOnIdle {
            assertEquals(draft + "灯亮了。", record.value.draft)
            assertEquals(reading, web.scrollY)
        }
    }

    private fun WebView.evaluate(script: String): JsonElement {
        val ready = java.util.concurrent.CountDownLatch(1)
        val result = AtomicReference<String>()
        compose.runOnUiThread { evaluateJavascript(script) { result.set(it); ready.countDown() } }
        check(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
        return Json.parseToJsonElement(result.get())
    }

    @Test fun rewriteUsesSelectedReplyAndKeepsExtraInstructionsLocalToTheDialog() {
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val player = ConversationMessage("player", MessageRole.USER, "我望向门口。", "旅人")
        val reply = ConversationMessage("reply", MessageRole.ASSISTANT, "门外有人。", "守灯人")
        val chat = ConversationRecord(
            id = "rewrite", character = CharacterAsset("card", name = "守灯人").snapshot(),
            executionMode = ConversationExecutionMode.BROWSER,
            persona = Persona("p", "旅人"), createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            turns = listOf(
                ConversationTurn("u", player.role, listOf(MessageVariant("u1", player))),
                ConversationTurn("a", reply.role, listOf(
                    MessageVariant("a1", reply.copy(id = "other", content = "另一稿", sourceText = "另一稿")),
                    MessageVariant("a2", reply),
                ), selectedVariantIndex = 1),
            ),
        )
        val state = ChatUiState(conversationId = chat.id, character = chat.character, input = "下一轮草稿",
            messages = chat.turns.map { ChatMessageState(it.selected.message) }, regenerateAvailable = true,
            variantNavigationAvailable = true, browserSnapshot = BrowserConversation.snapshot(chat))
        var prompt = "精简文字"
        val requests = mutableListOf<List<String>>()
        compose.setContent {
            ChatScreen(state, ChatScreenActions({}, {}, {}, {}, { _, _ -> }, {}, {},
                readRewritePrompt = { prompt },
                rewrite = { id, text, extra -> requests.add(listOf(id, text, extra)) }),
                browserEnvironment = graph.browserEnvironment)
        }
        val web = compose.runOnIdle { compose.activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
        fun open() {
            val button = "[...document.querySelectorAll('#actions button')].find(b => b.textContent === '改写')"
            compose.waitUntil(20_000) { web.evaluate("!!$button") == JsonPrimitive(true) }
            web.evaluate("$button.click(); true")
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("confirmRewrite").fetchSemanticsNodes().isNotEmpty() }
        }
        open()
        compose.onNodeWithTag("rewriteInstructions").performTextReplacement("不保留这条要求")
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
        open()
        compose.onNodeWithTag("confirmRewrite").performClick()
        compose.runOnIdle {
            assertEquals(listOf("reply", prompt, ""), requests.single())
            prompt = "修正设定"
        }
        open()
        compose.onNodeWithTag("rewriteInstructions").performTextReplacement("加上脚步声")
        compose.onNodeWithTag("confirmRewrite").performClick()
        compose.runOnIdle { assertEquals(listOf("reply", prompt, "加上脚步声"), requests.last()) }
        compose.onNodeWithTag("chatInput").assertTextEquals("下一轮草稿")
    }

    @Test fun nativeTurnGuidanceCanBeReviewedSeparatelyFromSentText() {
        useChatWindowInsets()
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val body = "我望向对岸。"
        val guidance = "放慢节奏。\n<em>只描写水面</em>"
        val record = androidx.compose.runtime.mutableStateOf(ConversationRecord(
            id = "guidance", character = CharacterAsset("card", name = "船夫").snapshot(),
            persona = Persona("p", "旅人"), turns = emptyList(), createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1, executionMode = ConversationExecutionMode.BROWSER))
        compose.setContent {
            val chat = record.value
            val state = ChatUiState(conversationId = chat.id, character = chat.character,
                input = chat.draft, turnGuidance = chat.draftGuidance, browserSnapshot = BrowserConversation.snapshot(chat),
                messages = chat.turns.map { ChatMessageState(it.selected.message, turnGuidance = it.selected.turnGuidance) })
            TavernPlayerTheme {
                ChatScreen(state, ChatScreenActions(
                    updateInput = { record.value = record.value.withDraft(it) },
                    updateTurnGuidance = { record.value = record.value.withDraft(record.value.draft, it) },
                    send = {
                        val message = ConversationMessage("user", MessageRole.USER, state.input, chat.persona.name)
                        val variant = MessageVariant("variant", message, turnGuidance = state.turnGuidance)
                        val turn = ConversationTurn("turn", message.role, listOf(variant))
                        record.value = chat.copy(turns = listOf(turn)).withDraft("", "")
                    }, cancel = {}, retry = {}, selectModel = { _, _ -> }, reset = {}, openModels = {}),
                    browserEnvironment = graph.browserEnvironment)
            }
        }
        val web = compose.runOnIdle { compose.activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
        fun evaluate(script: String) = web.evaluate(script)
        compose.onNodeWithTag("chatInput").performTextReplacement(body)
        compose.onNodeWithTag("turnGuidance").performClick()
        compose.onNodeWithTag("turnGuidanceInput").performTextReplacement(guidance)
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithTag("chatInput").assertTextEquals(body)
        compose.onNodeWithTag("sendMessage").performClick()
        compose.runOnIdle {
            assertEquals(body, record.value.turns.single().selected.message.content)
            assertFalse(BrowserConversation.snapshot(record.value).toString().contains("放慢节奏"))
        }
        val details = "document.querySelector('article[data-role=user] > .turn-guidance')"
        compose.waitUntil(20_000) { evaluate("!!$details") == JsonPrimitive(true) }
        assertEquals(JsonPrimitive(body), evaluate("document.querySelector('.message-segment').innerText"))
        assertEquals(JsonPrimitive("本轮提示"), evaluate("$details.querySelector('summary').textContent"))
        assertEquals(JsonPrimitive(false), evaluate("$details.open"))
        val toggle = "$details.querySelector('summary').click(); $details.open"
        assertEquals(JsonPrimitive(true), evaluate(toggle))
        assertEquals(JsonPrimitive(guidance), evaluate("$details.querySelector('div').innerText"))
        assertEquals(JsonPrimitive(0), evaluate("$details.querySelector('div').childElementCount"))
        assertEquals(JsonPrimitive(false), evaluate(toggle))
    }

    @Test fun chatMenuStartsAndStopsResourcePreparation() {
        val graph = AppGraph(InstrumentationRegistry.getInstrumentation().targetContext)
        val record = ConversationRecord(id = "menu", character = CharacterAsset("card", name = "Actor").snapshot(),
            persona = Persona("p", "Reader"), turns = emptyList(), createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
            executionMode = ConversationExecutionMode.BROWSER)
        val state = ChatUiState(conversationId = record.id, character = record.character,
            browserSnapshot = BrowserConversation.snapshot(record))
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        compose.setContent {
            ChatScreen(state, ChatScreenActions(updateInput = {}, send = {}, cancel = {}, retry = {},
                selectModel = { _, _ -> }, reset = {}, openModels = {}),
                browserEnvironment = graph.browserEnvironment,
                browserInvoke = { _, _, method, _ ->
                    check(method == "resources.reprepare")
                    try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
                })
        }
        compose.onNodeWithText("重新准备网页资源").assertDoesNotExist()
        compose.onNodeWithTag("chatMore").performClick()
        compose.onNodeWithText("重新准备网页资源").performClick()
        compose.onNodeWithText("正在重新准备网页资源…").assertIsDisplayed()
        compose.onNodeWithText("停止准备").performClick()
        compose.waitUntil(5_000) { cancelled.isCompleted }
        compose.onNodeWithText("准备已停止，原版本已保留").assertIsDisplayed()
        compose.onNodeWithText("重试加载网页").performClick()
        compose.onNodeWithText("准备已停止，原版本已保留").assertDoesNotExist()
        compose.onNodeWithText("重新准备网页资源").assertDoesNotExist()
    }

    @Test fun savedConversationDisplaysOptionalAvatarsByRole() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = AppGraph(context)
        val root = File(context.cacheDir, "chat-avatars-${UUID.randomUUID()}").apply { mkdirs() }
        fun portrait(name: String, color: Int, width: Int, height: Int): File {
            val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            return File(root, name).also { file ->
                file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        val characterImage = portrait("character.png", android.graphics.Color.RED, 200, 100)
        val userImage = portrait("user.png", android.graphics.Color.BLUE, 80, 180)
        val covers = MutableStateFlow(emptyMap<String, CharacterCover>())
        val environment = BrowserEnvironment(context, graph.browserEnvironment.images, graph.browserEnvironment.resources,
            assetFile = { _, _ -> null }, avatarFile = { characterImage }, characterCovers = covers)
        val record = ConversationRecord(id = "history", character = CharacterAsset("card", name = "Actor").snapshot(),
            persona = Persona("p", "Reader", avatar = userImage.toURI().toString()),
            turns = MessageRole.entries.map { role ->
                val id = role.name
                val text = if (role == MessageRole.USER) "一段需要换行的玩家发言。".repeat(20) else id
                ConversationTurn(id, role, listOf(MessageVariant(id, ConversationMessage(id, role, text, id))))
            }, createdAtEpochMillis = 1, updatedAtEpochMillis = 1, executionMode = ConversationExecutionMode.BROWSER)
        val show = androidx.compose.runtime.mutableStateOf(false)
        val appearance = androidx.compose.runtime.mutableStateOf(ReadingAppearance(ReadingTheme.NIGHT))
        val persona = androidx.compose.runtime.mutableStateOf(record.persona)
        val state = ChatUiState(conversationId = record.id, character = record.character,
            browserSnapshot = BrowserConversation.snapshot(record), executionMode = record.executionMode)
        try {
            compose.setContent {
                TavernPlayerTheme(appearance.value) {
                    WebMessageView(state.copy(persona = persona.value), environment,
                        invoke = { _, _, _, _ -> error("Unexpected author operation") },
                        onAction = { _, _ -> }, showChatAvatars = show.value)
                }
            }
            val web = compose.runOnIdle { compose.activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
            fun evaluate(script: String): String {
                val latch = java.util.concurrent.CountDownLatch(1)
                val result = AtomicReference("")
                compose.runOnUiThread { web.evaluateJavascript(script) { result.set(it); latch.countDown() } }
                check(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return result.get()
            }
            compose.waitUntil(20_000) { evaluate("document.querySelectorAll('article').length") == "3" }
            val pageColor = "getComputedStyle(document.documentElement).backgroundColor"
            assertEquals("true", evaluate("$pageColor === 'rgb(64, 58, 55)'"))
            evaluate("window.sameReadingPage = true")
            compose.runOnIdle { appearance.value = ReadingAppearance(ReadingTheme.SEPIA) }
            compose.waitUntil(10_000) { evaluate("$pageColor === 'rgb(244, 236, 216)'") == "true" }
            assertEquals("true", evaluate("window.sameReadingPage && getComputedStyle(document.body).color === 'rgb(91, 70, 54)'"))
            val widthScript = "document.querySelector('article[data-role=user] .message-segment').getBoundingClientRect().width"
            val width = evaluate(widthScript)
            assertEquals("0", evaluate("document.querySelectorAll('header img').length"))
            val opening = "document.querySelector('#opening-cover img')"
            compose.waitUntil(10_000) { evaluate("$opening?.naturalWidth === 200 && $opening.classList.contains('landscape')") == "true" }
            assertEquals("true", evaluate("$opening.getBoundingClientRect().height >= 90"))
            compose.runOnIdle { show.value = true }
            compose.waitUntil(10_000) { evaluate("Array.from(document.querySelectorAll('header img')).filter(i => i.naturalWidth > 0).length") == "2" }
            val avatar = "role => document.querySelector('article[data-role=' + role + '] header img')"
            assertEquals("true", evaluate("((img) => !img('system') && img('assistant').src !== img('user').src && img('user').width === 24)($avatar)"))
            assertEquals(width, evaluate(widthScript))
            val original = evaluate("($avatar)('assistant').src")
            val cover = CharacterCover(characterImage.path, userImage.path, true)
            covers.value = mapOf("card" to cover)
            compose.waitUntil(10_000) { evaluate("$opening?.naturalWidth === 80 && $opening.naturalHeight === 180") == "true" }
            assertEquals("true", evaluate("$opening.getBoundingClientRect().height >= 90 && !$opening.classList.contains('landscape')"))
            compose.waitUntil(10_000) { evaluate("((img) => img('assistant')?.naturalWidth > 0 && img('assistant').src === img('user')?.src)($avatar)") == "true" }
            assertEquals(characterImage, environment.avatarFile("card"))
            covers.value = mapOf("card" to cover.copy(useCustom = false))
            compose.waitUntil(10_000) { evaluate("($avatar)('assistant')?.src") == original }
            compose.runOnIdle { persona.value = record.persona.copy(avatar = File(root, "missing.png").path) }
            compose.waitUntil(10_000) { evaluate("((img) => !!img('assistant') && !img('user'))($avatar)") == "true" }
            assertEquals("true", evaluate("document.querySelector('article[data-role=user] header').textContent.includes('USER')"))
            compose.runOnIdle { show.value = false }
            compose.waitUntil(10_000) { evaluate("document.querySelectorAll('header img').length") == "0" }
            assertEquals("200", evaluate("$opening.naturalWidth"))
        } finally { root.deleteRecursively() }
    }

    @Test fun longHistoryMaintainsReadingPositionAndAppendsStreamingText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = AppGraph(context)
        val character = CharacterAsset("scroll-audit", name = "Actor").snapshot()
        var record = ConversationRecord(id = "scroll-audit", character = character, persona = Persona("p", "User"), turns = (0..124).map { n ->
            ConversationTurn("turn-$n", MessageRole.ASSISTANT, listOf(MessageVariant("v-$n",
                ConversationMessage("m-$n", MessageRole.ASSISTANT, "Message $n\n\n" + "Readable text. ".repeat(40), "Actor"))))
        }, createdAtEpochMillis = 1, updatedAtEpochMillis = 1, executionMode = ConversationExecutionMode.BROWSER)
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val taps = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        lateinit var web: WebView
        lateinit var session: BrowserSession
        // Exercise the same coalesced tail path as a live session, then change the prefix on append.
        var prefix = Any()
        fun state(running: Boolean = false) = ChatUiState(conversationId = record.id, character = character,
            messagePrefixKey = prefix,
            messages = record.turns.map { ChatMessageState(it.selected.message,
                ChatMessageStatus.valueOf(it.selected.status.name), turnId = it.id) },
            executionMode = ConversationExecutionMode.BROWSER, browserSnapshot = BrowserConversation.snapshot(record),
            generationPhase = if (running) GenerationPhase.ACTIVE else GenerationPhase.IDLE, loadingConnections = false)
        fun evaluate(script: String): String {
            val ready = java.util.concurrent.CountDownLatch(1)
            val result = AtomicReference("")
            compose.runOnUiThread { web.evaluateJavascript(script) { result.set(it); ready.countDown() } }
            check(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
            return result.get()
        }
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            compose.runOnUiThread {
                web = WebView(compose.activity); compose.activity.setContentView(web)
                session = BrowserSession(web, graph.browserEnvironment, state(), { _, _, _, _ -> error("No script mutations") }, { action, id -> taps.add(action to id) }, errors::add)
                session.start()
            }
            compose.waitUntil(30_000) { evaluate("document.querySelectorAll('article').length") == "50" }
            val firstPaintMillis = android.os.SystemClock.elapsedRealtime() - started
            evaluate("document.getElementById('earlier').click()")
            compose.waitUntil(15_000) { evaluate("document.querySelectorAll('article').length") == "100" }
            evaluate("window.scrollTo(0,0);window.dispatchEvent(new Event('scroll'))")
            val last = record.turns.last()
            record = record.copy(turns = record.turns.dropLast(1) + last.copy(variants = listOf(last.selected.copy(status = PersistedMessageStatus.STREAMING))))
            repeat(10) { n ->
                val turn = record.turns.last()
                record = record.copy(turns = record.turns.dropLast(1) + turn.copy(variants = listOf(turn.selected.copy(message = turn.selected.message.copy(content = "Streaming $n")))))
                compose.runOnUiThread { session.update(state(true)) }
            }
            compose.waitUntil(15_000) { evaluate("document.body.innerText.includes('Streaming 9')") == "true" }
            assertEquals("0", evaluate("Math.round(window.scrollY)"))
            evaluate("window.scrollTo(0,document.documentElement.scrollHeight);window.dispatchEvent(new Event('scroll'))")
            val turn = record.turns.last()
            record = record.copy(turns = record.turns.dropLast(1) + turn.copy(variants = listOf(turn.selected.copy(status = PersistedMessageStatus.COMPLETE))))
            compose.runOnUiThread { session.update(state()) }
            compose.waitUntil(15_000) { evaluate("document.documentElement.scrollHeight-window.scrollY-window.innerHeight < 100") == "true" }
            assertEquals("100", evaluate("document.querySelectorAll('article').length"))
            assertTrue(errors.toString(), errors.isEmpty())
            val origin = io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationBranch(
                "root", "parent", "other-turn", "turn-5", true, null, 5)
            val summary = io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationSummary(record.id,
                character.assetId, 1, 2, 125, "", "BROWSER", 2, branch = origin)
            val child = summary.copy(id = "child", branch = origin.copy(parentId = record.id, parentTurnId = "turn-5"))
            compose.runOnUiThread { session.update(state(), branchLinks = BranchLinks(summary, "雨夜来客", listOf(child), "turn-5")) }
            compose.waitUntil(15_000) { evaluate("document.querySelector('article .branch-link')?.textContent.includes('雨夜来客')") == "true" }
            assertEquals("true", evaluate("(() => { const a=document.querySelector('article:has(.branch-link)'); " +
                "return Math.abs(a.getBoundingClientRect().top)<3 && a.firstElementChild.textContent.includes('查看原处') " +
                "&& a.lastElementChild.textContent.includes('另有 1 种走法') })()"))
            assertTrue(evaluate("document.querySelectorAll('article').length").toInt() <= 50)
            evaluate("document.querySelector('article .branch-link').click()")
            compose.waitUntil(5_000) { ("origin" to "turn-5") in taps }
            evaluate("document.querySelector('article:has(.branch-link) .message-edit').click()")
            compose.waitUntil(5_000) { ("edit" to "m-5") in taps }
            evaluate("document.querySelector('article:has(.branch-link) .branch-link:last-child').click()")
            compose.waitUntil(5_000) { ("paths" to "turn-5") in taps }
            evaluate("document.getElementById('later').click()")
            compose.waitUntil(10_000) { evaluate("document.querySelectorAll('article').length").toInt() > 50 }
            evaluate("document.getElementById('bottom').click()")
            compose.waitUntil(10_000) { evaluate("document.querySelector('article:last-child').textContent.includes('Streaming 9')") == "true" }
            val atEnd = "document.documentElement.scrollHeight - window.scrollY - window.innerHeight < 2"
            val atStart = "Math.abs(document.querySelector('article:last-child').getBoundingClientRect().top - 12) < 2"
            compose.waitUntil(10_000) { evaluate(atEnd) == "true" }
            val text = "Long answer. ".repeat(500)
            val reply = MessageVariant("v-long", ConversationMessage("m-long", MessageRole.ASSISTANT, text, "Actor"),
                status = PersistedMessageStatus.STREAMING)
            val next = ConversationTurn("turn-long", MessageRole.ASSISTANT, listOf(reply))
            record = record.copy(turns = record.turns + next)
            prefix = Any()
            val live = state(true)
            compose.runOnUiThread { session.update(live, branchLinks = BranchLinks()) }
            compose.waitUntil(10_000) { evaluate("document.body.innerText.includes('Long answer') && $atStart") == "true" }
            assertEquals("false", evaluate("document.getElementById('bottom').hidden"))
            val reading = evaluate("window.scrollBy(0, 180); window.dispatchEvent(new Event('scroll')); Math.round(scrollY)")
            val done = reply.copy(message = reply.message.copy(content = text + "End of reply"), status = PersistedMessageStatus.COMPLETE)
            record = record.copy(turns = record.turns.dropLast(1) + next.copy(variants = listOf(done)))
            compose.runOnUiThread { session.update(state()) }
            compose.waitUntil(10_000) { evaluate("document.body.innerText.includes('End of reply')") == "true" }
            assertEquals(reading, evaluate("Math.round(scrollY)"))
            compose.runOnUiThread { session.update(state(), branchLinks = BranchLinks(replyEntry = 1)) }
            compose.waitUntil(10_000) { evaluate(atStart) == "true" }
            evaluate("document.getElementById('bottom').click()")
            compose.waitUntil(10_000) { evaluate(atEnd) == "true" }
            assertTrue(errors.toString(), errors.isEmpty())
            // Reopen the live reply, then finish it before the shell can send ready.
            compose.runOnUiThread {
                session.release()
                web.destroy()
                web = WebView(compose.activity)
                compose.activity.setContentView(web)
                session = BrowserSession(web, graph.browserEnvironment, live, { _, _, _, _ -> error("No script mutations") },
                    { _, _ -> }, errors::add)
                session.start()
                session.update(state())
            }
            compose.waitUntil(20_000) { evaluate("document.body?.innerText.includes('End of reply') && $atStart") == "true" }
            assertTrue(errors.toString(), errors.isEmpty())
            val metrics = File(context.filesDir, "web-scroll-audit.json")
            metrics.writeText(buildJsonObject { put("initialVisible", 50); put("loadedVisible", 100); put("firstPaintMillis", firstPaintMillis);
                put("appPssKiB", android.os.Debug.getPss()); put("readingPositionRetained", true) }.toString())
        } finally { compose.runOnUiThread { session.release(); web.destroy() } }
    }

}
