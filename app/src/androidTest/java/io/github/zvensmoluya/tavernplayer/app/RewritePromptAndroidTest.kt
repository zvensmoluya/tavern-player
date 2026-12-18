package io.github.zvensmoluya.tavernplayer.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.runtime.mutableStateOf
import io.github.zvensmoluya.tavernplayer.conversation.DEFAULT_REWRITE_PROMPT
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
        val open = mutableStateOf(true)
        compose.setContent { TavernPlayerTheme {
            if (open.value) RewritePromptScreen(
                read = { prompt }, save = {
                    if (failSave) throw java.io.IOException()
                    prompt = it
                }, onBack = { open.value = false })
        } }
        val input = compose.onNodeWithTag("rewritePromptInput")
        val save = compose.onNodeWithText("保存")
        save.assertIsNotEnabled()
        input.assertTextContains(DEFAULT_REWRITE_PROMPT).performTextReplacement("  ")
        save.assertIsNotEnabled()
        input.performTextReplacement(custom)
        save.performClick()
        compose.onNodeWithText("保存失败，请重试。").assertExists()
        input.assertTextContains(custom)
        compose.runOnIdle { failSave = false }
        save.performClick()
        compose.runOnIdle { assertEquals(custom, prompt) }
        input.assertDoesNotExist()
        compose.runOnIdle { open.value = true }
        input.assertTextContains(custom)
        compose.onNodeWithText("恢复默认").performClick()
        input.assertTextContains(DEFAULT_REWRITE_PROMPT)
        compose.onNodeWithText("撤销恢复").performClick()
        input.assertTextContains(custom)
        save.assertIsNotEnabled()
        input.performTextReplacement("尚未保存的修改")
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("继续编辑").performClick()
        input.assertTextContains("尚未保存的修改")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("放弃修改").performClick()
        input.assertDoesNotExist()
        compose.runOnIdle { assertEquals(custom, prompt) }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithText("恢复默认").performClick()
        save.performClick()
        compose.runOnIdle { assertEquals(DEFAULT_REWRITE_PROMPT, prompt) }
    }
}
