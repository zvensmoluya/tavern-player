package io.github.zvensmoluya.tavernplayer.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.characters.CharacterLibraryUiState
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
import io.github.zvensmoluya.tavernplayer.ui.theme.ReadingAppearance
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RewritePromptAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun preserveFailedEditsAndApplyChangesAndDefaultsOnlyOnSave() {
        var prompt = DEFAULT_REWRITE_PROMPT
        var failSave = true
        val custom = "保留每句对白。\n让动作更自然。"
        compose.setContent { TavernPlayerTheme {
            MyScreen(CharacterLibraryUiState().persona, {}, {}, {}, false, {}, ReadingAppearance(), {},
                readRewritePrompt = { prompt }, saveRewritePrompt = {
                    if (failSave) throw java.io.IOException()
                    prompt = it
                })
        } }
        val entry = compose.onNodeWithTag("openRewritePrompt")
        val input = compose.onNodeWithTag("rewritePromptInput")
        val save = compose.onNodeWithText("保存")
        entry.performScrollTo().performClick()
        input.assertTextContains(DEFAULT_REWRITE_PROMPT).performTextReplacement("  ")
        save.assertIsNotEnabled()
        input.performTextReplacement(custom)
        save.performClick()
        compose.onNodeWithText("保存失败，请重试。").assertExists()
        input.assertTextContains(custom)
        compose.runOnIdle { failSave = false }
        save.performClick()
        compose.runOnIdle { assertEquals(custom, prompt) }
        entry.performScrollTo().performClick()
        input.assertTextContains(custom)
        compose.onNodeWithText("恢复默认").performScrollTo().performClick()
        input.assertTextContains(DEFAULT_REWRITE_PROMPT)
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(custom, prompt) }
        entry.performScrollTo().performClick()
        compose.onNodeWithText("恢复默认").performScrollTo().performClick()
        save.performClick()
        compose.runOnIdle { assertEquals(DEFAULT_REWRITE_PROMPT, prompt) }
    }
}
