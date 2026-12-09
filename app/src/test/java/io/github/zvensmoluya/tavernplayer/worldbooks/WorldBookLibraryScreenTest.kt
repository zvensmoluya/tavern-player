package io.github.zvensmoluya.tavernplayer.worldbooks

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WorldBookLibraryScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `import stays in the library and all conversation activation is a separate action`() {
        val library = WorldBookRepository(temporary.root)
        val source = temporary.newFile("atlas.json").apply {
            writeText("""{"name":"群岛图志","entries":[{"id":1,"comment":"灯塔","content":"港口的灯塔"}]}""")
        }
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(source)))
                }
            }
        }
        compose.setContent { TavernPlayerTheme {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { WorldBookLibraryScreen(library) {} }
        } }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("暂无藏书").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("导入").performClick()
        compose.waitUntil(10_000) { library.library.value.isNotEmpty() }
        assertFalse(library.library.value.single().enabled)
        compose.onNodeWithContentDescription("群岛图志的操作").performClick()
        compose.onNodeWithText("导出").assertDoesNotExist()
        compose.onNodeWithText("所有对话启用").performClick()
        compose.waitUntil(10_000) { library.library.value.single().enabled }
        compose.onNodeWithText("1 条 · 所有对话已启用").assertExists()
        compose.onNodeWithText("群岛图志").performClick()
        compose.onNodeWithText("灯塔").assertExists()
    }
}
