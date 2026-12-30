package io.github.zvensmoluya.tavernplayer.app

import android.graphics.Bitmap
import androidx.compose.runtime.*
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import io.github.zvensmoluya.tavernplayer.conversation.ConversationRepository
import io.github.zvensmoluya.tavernplayer.conversation.PromptCompiler
import org.junit.rules.TemporaryFolder
import io.github.zvensmoluya.tavernplayer.characters.*
import io.github.zvensmoluya.tavernplayer.content.CharacterAsset
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.conversation.storage.ConversationSummary
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeScreensTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()
    private lateinit var rootView: View
    private val characters = listOf(
        CharacterAsset("a", name = "角色样本 A", tags = listOf("旅行", "日常")),
        CharacterAsset("b", name = "角色样本 B", creator = "作者样本"),
        CharacterAsset("c", name = "这是一位名字比较长的角色样本 C"),
        CharacterAsset("d", name = "角色样本 D", tags = listOf("探索")),
    )

    @Test fun `character views share search results and open the same detail`() {
        var state by mutableStateOf(CharacterLibraryUiState(characters = characters))
        var selected: String? = null
        var imports = 0
        var scans = 0
        compose.setContent { TavernPlayerTheme {
            rootView = LocalView.current
            HomeScaffold(AppSurface.CHARACTER_LIBRARY, onNavigate = {}) {
                CharacterLibraryScreen(state, { null }, { imports++ }, { scans++ }, { selected = it }, { state = state.copy(layout = it) })
            }
        } }
        capture("characters-grid")
        compose.onNodeWithContentDescription("搜索角色").performClick()
        compose.onNodeWithTag("characterSearch").performTextInput("旅行")
        compose.onNodeWithTag("character-a").assertIsDisplayed()
        compose.onNodeWithTag("character-b").assertDoesNotExist()
        compose.onNodeWithTag("switchCharacterLayout").performClick()
        compose.onNodeWithTag("characterList").assertIsDisplayed()
        compose.onNodeWithTag("character-a").performClick()
        assertEquals("a", selected)
        compose.onNodeWithTag("character-b").assertDoesNotExist()
        compose.onNodeWithContentDescription("清空搜索").performClick()
        compose.onNodeWithContentDescription("搜索角色").performClick()
        capture("characters-list")
        compose.onNodeWithTag("addCharacter").performClick()
        compose.onNodeWithTag("importCharacter").performClick()
        compose.onNodeWithTag("addCharacter").performClick()
        compose.onNodeWithTag("importFromShelf").performClick()
        assertEquals(1, imports)
        assertEquals(1, scans)
    }

    @Test fun `global history preserves separate stories including missing character assets`() {
        val summaries = listOf(
            ConversationSummary("old", "a", 0, 10, 2, "较早的一场故事", "BROWSER", 1, "收起那封信"),
            ConversationSummary("new", "a", 0, 30, 5, "<b>最新的故事</b>", "BROWSER", 2),
            ConversationSummary("missing", "removed", 0, 20, 1, "保留的聊天", "BROWSER", 1),
        )
        var selected: String? = null
        compose.setContent { TavernPlayerTheme {
            rootView = LocalView.current
            HomeScaffold(AppSurface.CONVERSATIONS, onNavigate = {}) {
                ConversationLibraryScreen(CharacterLibraryUiState(characters = characters, conversations = summaries),
                    { null }, { selected = it }, {}, generatingId = "old")
            }
        } }
        compose.onNodeWithText("收起那封信").assertIsDisplayed()
        compose.onNodeWithText("正在生成回复…").assertIsDisplayed()
        compose.onNodeWithText("较早的一场故事").assertDoesNotExist()
        compose.onNodeWithText("角色样本 A · 第 2 场").assertIsDisplayed()
        compose.onNodeWithText("最新的故事").assertIsDisplayed()
        assertTrue(compose.onNodeWithTag("recent-new").fetchSemanticsNode().boundsInRoot.top <
            compose.onNodeWithTag("recent-old").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("recent-missing").performClick()
        assertEquals("missing", selected)
        compose.onNodeWithTag("recent-old").performClick()
        assertEquals("old", selected)
        capture("conversations")
    }

    @Test fun `my screen exposes persona presets and world books`() {
        var persona = 0; var presets = 0; var books = 0
        var rewrite = 0
        var showAvatars by mutableStateOf(false)
        var appearance by mutableStateOf(ReadingAppearance())
        compose.setContent { TavernPlayerTheme {
            rootView = LocalView.current
            HomeScaffold(AppSurface.MY, onNavigate = {}) {
                MyScreen(CharacterLibraryUiState().persona, { persona++ }, { presets++ }, { books++ }, showAvatars,
                    { showAvatars = it }, appearance, saveAppearance = { appearance = it },
                    onOpenRewritePrompt = { rewrite++ })
            }
        } }
        compose.onNodeWithTag("openPersona").performClick()
        compose.onNodeWithTag("openPresetsFromMy").performClick()
        compose.onNodeWithTag("openGlobalWorldBooks").performClick()
        compose.onNodeWithText("改写提示词").performClick()
        assertEquals(listOf(1, 1, 1, 1), listOf(persona, presets, books, rewrite))
        compose.onNodeWithText("显示聊天头像").assertIsOff().performClick()
        compose.onNodeWithText("显示聊天头像").assertIsOn()
        compose.onNodeWithTag("openReadingTheme").performClick()
        compose.onNodeWithText("纸色").performClick()
        compose.onNodeWithText("自定义").performClick()
        compose.onNodeWithTag("themeHex").assertTextContains("#F4ECD8").performTextReplacement("#123")
        compose.onNodeWithTag("applyTheme").assertIsNotEnabled()
        compose.onNodeWithContentDescription("底色 #DFE9E1").performClick()
        compose.onNodeWithTag("applyTheme").performClick()
        compose.runOnIdle { assertEquals(ReadingTheme.CUSTOM, appearance.theme) }
        compose.onNodeWithText("自定义").assertIsDisplayed()
        capture("my")
    }

    @Test fun storageShowsIndependentCategoriesAndSupportsCompaction() {
        val root = folder.newFolder()
        File(root, "tavern/web-resources/blob").apply { parentFile!!.mkdirs(); writeText("resource") }
        ConversationRepository(root, PromptCompiler(), context = ApplicationProvider.getApplicationContext()).use { repo ->
            compose.setContent { TavernPlayerTheme {
                MyScreen(CharacterLibraryUiState().persona, {}, {}, {}, true, {}, ReadingAppearance(), {},
                    onOpenRewritePrompt = {}, storage = { repo })
            } }
            compose.onNodeWithTag("mySettings").performScrollToNode(hasTestTag("openStorage"))
            compose.onNodeWithTag("openStorage").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("对话数据库").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("网页资源").assertIsDisplayed()
            compose.onNodeWithTag("compactStorage").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("storageResult").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("storageResult").assertTextContains("整理完成", substring = true)
            compose.onNodeWithText("关闭").performClick()
            assertEquals("resource", File(root, "tavern/web-resources/blob").readText())
        }
    }

    @Test fun `rewrite prompt fills its own screen and can retry loading`() {
        var attempts = 0
        compose.setContent { TavernPlayerTheme {
            rootView = LocalView.current
            HomeScaffold(AppSurface.REWRITE_PROMPT, onNavigate = {}) {
                RewritePromptScreen(read = {
                    if (attempts++ == 0) throw java.io.IOException()
                    DEFAULT_REWRITE_PROMPT
                }, save = {}, onBack = {})
            }
        } }
        compose.onNodeWithTag("homeNavigation").assertDoesNotExist()
        compose.onNodeWithText("重试").performClick()
        compose.onNodeWithTag("rewritePromptInput").assertTextContains(DEFAULT_REWRITE_PROMPT)
        compose.onNodeWithText("保存").assertIsNotEnabled()
        capture("rewrite-prompt")
    }

    @Test fun `empty history provides a route to characters`() {
        var opens = 0
        compose.setContent { TavernPlayerTheme {
            rootView = LocalView.current
            ConversationLibraryScreen(CharacterLibraryUiState(), { null }, {}, { opens++ })
        } }
        compose.onNodeWithText("去看看角色").performClick()
        assertEquals(1, opens)
    }

    private fun capture(name: String) {
        val bitmap = compose.runOnIdle {
            Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888).also { rootView.draw(Canvas(it)) }
        }
        val file = File("build/reports/home-preview/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
