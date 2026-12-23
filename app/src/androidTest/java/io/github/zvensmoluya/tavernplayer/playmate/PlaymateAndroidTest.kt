package io.github.zvensmoluya.tavernplayer.playmate

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryUiState
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.presets.PresetRepository
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaymateAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsRestoreAndSwitchingPresetLibrariesLeavesMainPresetAlone() {
        val context = compose.activity.application
        val folder = File(context.cacheDir, UUID.randomUUID().toString())
        val main = PresetRepository(folder)
        val original = main.captureActive()
        val model = PlaymateViewModel(context, { main }, { error("Unexpected model call") }, folder)
        compose.setContent { TavernPlayerTheme {
            PlaymateSettingsRoute(model, CharacterLibraryUiState(), emptyList()) {}
        } }
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("playmateEnable").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("playmateEnable").assertIsOff().performClick()
        compose.onNodeWithText("剧情范围").performScrollTo().performClick()
        compose.onNodeWithTag("playmateRecent").performTextReplacement("0")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithTag("playmateRecent").performTextReplacement("12")
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("最近 12 楼").assertExists()
        compose.onNodeWithText("玩伴预设").performScrollTo().performClick()
        compose.onNodeWithTag("copyFromMainPreset").performClick()
        compose.onNodeWithTag("copy-preset-${original.id}").performClick()
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("cancelPresetEdit").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("cancelPresetEdit").performClick()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithTag("playmateEnable").assertIsOn()
        assertEquals(original, main.captureActive())
        assertNotEquals(original.id, model.presets.captureActive().id)
        assertEquals(PlaymateSettings(enabled = true, recent = 12), runBlocking { PlaymateStore(folder).settings() })
    }

    @Test fun readsBothSpeakersWhileMainIsStreamingAndPersistsOnlySideChat() {
        val context = compose.activity.application
        val folder = File(context.cacheDir, UUID.randomUUID().toString())
        val requests = CopyOnWriteArrayList<String>()
        val fake = object : ConversationGenerator {
            override fun stream(connection: StoredConnection, plan: GenerationPlan) = flow {
                requests.add(plan.messages.joinToString("\n") { it.content })
                emit(GenerationEvent.RequestPrepared(GenerationRequestMapper.map(connection, plan).preview))
                emit(GenerationEvent.TextDelta("窗外还下着雨呢。"))
                emit(GenerationEvent.Finished("stop"))
            }
        }
        val model = PlaymateViewModel(context, { PresetRepository(folder) }, { PlaymateGenerator(fake) }, folder)
        val connection = StoredConnection("service", "测试", "custom", ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            "https://example.org", "https://example.org/mock", null, AuthScheme.NONE, null, emptySet(), "mock")
        val chat = ChatUiState(
            conversationId = "scene", input = "还没写完", generationPhase = GenerationPhase.ACTIVE,
            selectedConnectionId = connection.id, readyConnections = listOf(connection),
            character = CharacterAsset("scene", "店员", description = "店员今天值班", scenario = "隐藏设定").snapshot(),
            messages = listOf(
                ChatMessageState(ConversationMessage("a", MessageRole.ASSISTANT,
                    "<think>隐藏推理</think>门铃响了。", "店员")),
                ChatMessageState(ConversationMessage("b", MessageRole.USER, "我带了伞。", "客人"), turnGuidance = "本轮写作要求"),
                ChatMessageState(ConversationMessage("c", MessageRole.ASSISTANT, "未完成片段", "店员"),
                    status = ChatMessageStatus.STREAMING),
            ),
        )
        compose.setContent { TavernPlayerTheme { PlaymateLauncher(model, CharacterLibraryUiState(), chat) } }
        compose.waitUntil(5_000) { model.settings != null }
        compose.onNodeWithTag("openPlaymate").assertDoesNotExist()
        compose.runOnIdle { model.configure(PlaymateSettings(
            enabled = true, whiteName = "阿雪", whitePersona = "{{char}}喜欢猜谜。", chatInstructions = "简短一点。",
        )) }
        compose.onNodeWithTag("openPlaymate").performClick()
        compose.waitUntil(8_000) { compose.onAllNodes(hasTestTag("playmateBooks") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("playmateBooks").performClick()
        compose.onNodeWithTag("share-setting:DESCRIPTION").performClick()
        compose.onNodeWithTag("applyPlaymateBooks").performClick()
        assertTrue(requests.isEmpty())
        compose.onNodeWithTag("playmateShortcut0").performClick()
        compose.waitUntil(12_000) { compose.onAllNodesWithText("窗外还下着雨呢。").fetchSemanticsNodes().isNotEmpty() }
        val prompt = requests.single()
        for (text in listOf("店员今天值班", "门铃响了", "我带了伞", "你看这个！", "阿雪喜欢猜谜。", "简短一点。")) assertTrue(text, text in prompt)
        for (text in listOf("隐藏设定", "隐藏推理", "本轮写作要求", "未完成片段", "还没写完")) assertFalse(text, text in prompt)
        compose.onNodeWithTag("playmateMore").performClick()
        compose.onNodeWithText("玩伴上下文").performClick()
        compose.onNodeWithTag("playmateContextSearch").performTextReplacement("聊天要求")
        compose.onNodeWithText("玩伴 · 聊天要求").assertExists()
        compose.onNodeWithText("简短一点。", substring = true).assertExists()
        compose.onNodeWithTag("playmateContextSearch").performTextReplacement("门铃")
        compose.onNodeWithText("共同阅读 · 剧情").assertExists()
        compose.onNodeWithText("玩伴 · 聊天要求").assertDoesNotExist()
        compose.onNodeWithText("返回").performClick()
        assertEquals(1, requests.size)
        compose.onNodeWithContentDescription("关闭玩伴聊天").performClick()
        val store = PlaymateStore(folder)
        val key = PlaymateKey("scene", null)
        compose.waitUntil(5_000) { runBlocking { store.read(key) }.messages.size == 2 }
        val saved = runBlocking { store.read(key) }
        assertEquals("阿雪", saved.messages.last().authorName)
        assertFalse(folder.resolve("tavern/playmates/${key.id}.json").readText().contains("门铃"))
        assertEquals(listOf("你看这个！", "窗外还下着雨呢。"), saved.messages.map { it.content })
        assertEquals(setOf("setting:DESCRIPTION"), saved.shared)
        assertEquals("还没写完", chat.input)
    }
}
