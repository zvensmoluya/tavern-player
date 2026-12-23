package io.github.zvensmoluya.tavernplayer.playmate

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.modelgateway.AuthScheme
import io.github.zvensmoluya.modelgateway.ModelProtocol
import io.github.zvensmoluya.tavernplayer.connections.StoredConnection
import io.github.zvensmoluya.tavernplayer.conversation.Persona
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp")
class PlaymateUiTest {
    @get:Rule val compose = createComposeRule()

    private var draft by mutableStateOf("没写完的消息")
    private var running by mutableStateOf(false)
    private var unsaved by mutableStateOf(false)
    private var shared by mutableStateOf(emptySet<String>())
    private var clearCount = 0
    private val sent = mutableListOf<String>()
    private val shortcuts = mutableListOf<String>()

    private fun openChat() {
        compose.setContent {
            TavernPlayerTheme {
                PlaymateSheet(
                    character = PlaymateOption("", "小白"),
                    settings = PlaymateSettings(enabled = true, shareShortcut = "快看这里"),
                    modelName = "测试模型", presetName = "默认玩伴",
                    lines = listOf(PlaymateLine(false, "我也看到了。")),
                    running = running, ready = true, error = null,
                    entries = listOf(PlaymateEntry("one", "世界背景", "背景介绍"), PlaymateEntry("two", "秘密", "伏笔")),
                    shared = shared, draft = draft, onDraft = { draft = it },
                    onSend = { sent.add(it) }, onStop = { running = false }, onClear = { clearCount++ },
                    onShare = { shared = it }, onSettings = {}, onDismiss = {},
                    onRetrySave = if (unsaved) ({ unsaved = false }) else null,
                    onShortcut = { shortcuts.add(it) },
                )
            }
        }
    }

    @Config(sdk = [35], qualifiers = "w320dp-h480dp")
    @Test fun `opening does not send or focus and shortcuts keep the draft on a small screen`() {
        openChat()
        compose.onNodeWithTag("playmateInput").assertIsNotFocused()
        assertTrue(sent.isEmpty())
        compose.onNodeWithText("快看这里").assertIsDisplayed().performClick()
        assertEquals(listOf("快看这里"), shortcuts)
        assertTrue(sent.isEmpty())
        assertEquals("没写完的消息", draft)
        compose.runOnIdle { running = true }
        compose.onNodeWithTag("playmateSend").assertDoesNotExist()
        compose.onNodeWithTag("playmateStop").assertIsDisplayed().performClick()
        compose.onNodeWithTag("playmateSend").assertIsDisplayed().performClick()
        assertEquals(listOf("没写完的消息"), sent)
    }

    @Test fun `retry save pauses writes without losing drafts or sending a duplicate`() {
        unsaved = true
        openChat()
        compose.onNodeWithTag("playmateSend").assertIsNotEnabled()
        compose.onNodeWithTag("playmateBooks").assertIsNotEnabled()
        compose.onNodeWithTag("playmateInput").performTextReplacement("快看这里")
        compose.onNodeWithTag("playmateRetrySave").performClick()
        compose.onNodeWithTag("playmateSend").assertIsEnabled()
        compose.onNodeWithTag("playmateShortcut0").performClick()
        assertEquals(listOf("快看这里"), shortcuts)
        assertEquals("快看这里", draft)
        assertTrue(sent.isEmpty())
    }

    @Test fun `only confirmed entries are shared and clearing the chat requires confirmation`() {
        openChat()
        compose.onNodeWithTag("playmateBooks").performClick()
        compose.onNodeWithTag("share-one").performClick()
        compose.onNodeWithText("取消").performClick()
        assertTrue(shared.isEmpty())
        compose.onNodeWithTag("playmateBooks").performClick()
        compose.onNodeWithTag("share-two").performClick()
        compose.onNodeWithTag("applyPlaymateBooks").performClick()
        assertEquals(setOf("two"), shared)
        assertTrue(sent.isEmpty())
        compose.onNodeWithTag("playmateMore").performClick()
        compose.onNodeWithText("清空玩伴聊天").performClick()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, clearCount)
        compose.onNodeWithTag("playmateMore").performClick()
        compose.onNodeWithText("清空玩伴聊天").performClick()
        compose.onNodeWithTag("confirmClearPlaymate").performClick()
        assertEquals(1, clearCount)
    }

    @Test fun `opt in and choose a separate model without changing the main selection`() {
        val connection = StoredConnection(
            id = "first", name = "测试连接", templateId = "test", protocol = ModelProtocol.OPENAI_RESPONSES,
            apiAddress = "https://example.com/v1", streamEndpoint = "https://example.com/v1/responses",
            catalogEndpoint = null, authScheme = AuthScheme.NONE, credentialRef = null, approvedOrigins = emptySet(),
            selectedModel = "story", commonModels = listOf("story", "buddy"),
        )
        var settings by mutableStateOf(PlaymateSettings())
        compose.setContent {
            TavernPlayerTheme {
                PlaymateSettingsScreen(settings, listOf(PlaymateOption("a", "角色 A")), listOf(connection),
                    Persona("test", "我"), "默认玩伴", { settings = it }, {}, {})
            }
        }
        compose.onNodeWithTag("playmateEnable").assertIsOff().performClick()
        compose.onNodeWithText("玩伴角色").performScrollTo().performClick()
        compose.onNodeWithText("角色 A").performClick()
        assertEquals("a", settings.characterId)
        compose.onNodeWithText("玩伴模型").performScrollTo().performClick()
        compose.onNodeWithText("buddy").performClick()
        assertEquals("first", settings.connectionId)
        assertEquals("buddy", settings.modelId)
        assertEquals("story", connection.selectedModel)
        compose.onNodeWithText("玩伴模型").performScrollTo().performClick()
        compose.onNodeWithText("跟随主模型").performClick()
        assertNull(settings.connectionId)
        assertNull(settings.modelId)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `the reading window accepts positive floor counts only`() {
        var settings by mutableStateOf(PlaymateSettings(enabled = true))
        compose.setContent {
            TavernPlayerTheme {
                PlaymateSettingsScreen(settings, emptyList(), emptyList(),
                    Persona("test", "我"), "默认玩伴", { settings = it }, {}, {})
            }
        }
        compose.onNodeWithText("剧情范围").performScrollTo().performClick()
        compose.onNodeWithTag("playmateRecent").performTextReplacement("0")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithTag("playmateRecent").performTextReplacement("12")
        compose.onNodeWithText("保存").performClick()
        assertEquals(12, settings.recent)
        compose.onNodeWithText("最近 12 楼").assertExists()
    }
}
