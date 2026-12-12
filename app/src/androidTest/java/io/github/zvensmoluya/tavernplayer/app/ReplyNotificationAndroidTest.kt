package io.github.zvensmoluya.tavernplayer.app

import android.app.Notification
import android.app.NotificationManager
import android.webkit.WebView
import androidx.core.view.allViews
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zvensmoluya.tavernplayer.conversation.DemoConversationContent
import io.github.zvensmoluya.tavernplayer.conversation.ReplyResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyNotificationAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    // Writes a synthetic chat to the app library. Run on a disposable emulator with notifications allowed.
    @Test fun backgroundOnlyRedactedAndOpensSavedConversation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedDevice") == "true")
        val activity = compose.activity
        val manager = activity.getSystemService(NotificationManager::class.java)
        val notifications = compose.runOnUiThread { ViewModelProvider(activity)[ReplyNotifications::class.java] }
        val name = "后台提醒测试样本"
        val id = AppGraph(activity).conversationRepository.use { repo ->
            runBlocking { repo.create(DemoConversationContent.character.copy(name = name, firstMessage = "一段用于测试阅读位置的长文字。".repeat(240)),
                DemoConversationContent.persona, DemoConversationContent.preset).id }
        }
        compose.waitUntil(60000) { compose.onAllNodesWithTag("tab-MY").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(notifications.visible)
        compose.onNodeWithTag("tab-MY").performClick()
        if (!notifications.enabled) compose.onNodeWithTag("backgroundReplyNotifications").performScrollTo().performClick()
        compose.waitUntil(10000) { notifications.enabled }
        assertTrue(notifications.allowed())
        fun complete(result: ReplyResult?) = compose.runOnUiThread {
            notifications.tracker.begin(id)
            notifications.tracker.end(result)
        }
        fun posted() = manager.activeNotifications.firstOrNull { it.tag == id }
        complete(ReplyResult.COMPLETE)
        assertEquals(null, posted())
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse(notifications.visible)
        complete(null)
        assertEquals(null, posted())
        complete(ReplyResult.PARTIAL)
        compose.waitUntil(10000) { posted() != null }
        val message = checkNotNull(posted()).notification
        assertEquals("本次回复未完整生成，点击查看", message.extras.getString(Notification.EXTRA_TEXT))
        assertFalse(message.extras.getString(Notification.EXTRA_TITLE).orEmpty().contains(name))
        scenario.moveToState(Lifecycle.State.RESUMED)
        message.contentIntent.send()
        compose.waitUntil(30000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(activity.isDestroyed)
        compose.waitUntil(30000) { compose.onAllNodesWithTag("webChatContent").fetchSemanticsNodes().isNotEmpty() }
        val web = compose.runOnIdle { activity.window.decorView.allViews.filterIsInstance<WebView>().single() }
        compose.waitUntil(30000) { compose.runOnUiThread { web.height > 0 && web.contentHeight > web.height } }
        // A second tap must also work when this chat is already mounted and away from the top.
        compose.runOnUiThread { web.evaluateJavascript("window.scrollBy(0, 300)", null) }
        compose.waitUntil(10000) { compose.runOnUiThread { web.scrollY > 100 } }
        message.contentIntent.send()
        compose.waitUntil(10000) { compose.runOnUiThread { web.scrollY < 10 } }
        compose.runOnUiThread { notifications.enable(false) }
    }
}
