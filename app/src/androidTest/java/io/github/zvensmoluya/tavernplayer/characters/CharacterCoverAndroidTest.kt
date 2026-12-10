package io.github.zvensmoluya.tavernplayer.characters

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacterCoverAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private fun image(color: Int): File {
        val bitmap = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888)
        return temp.newFile().also { file ->
            bitmap.eraseColor(color)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun pickerSwitchesAndReplacesOnlyTheLocalCover() {
        val repo = CharacterRepository(temp.root)
        val icon = Base64.getEncoder().encodeToString(image(Color.RED).readBytes())
        val source = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Sample","assets":[
            {"type":"icon","uri":"data:image/png;base64,$icon","name":"main","ext":"png"}]}}""".toByteArray()
        val id = (runBlocking { repo.import(source, "sample.json") } as CharacterSaveResult.Saved).character.id
        val original = requireNotNull(repo.avatarFile(id)).readBytes()
        var picked = image(Color.BLUE)
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(picked)))
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                CharacterCoverMenu(id, "Sample", repo.covers.collectAsState().value.getValue(id),
                    { repo.replaceCover(id, it) }, { repo.selectCover(id, it) })
            }
        }
        fun current() = repo.covers.value.getValue(id)
        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("卡面").performClick()
        compose.onNodeWithText("自定义卡面").performClick()
        compose.waitUntil(10_000) { current().useCustom }
        val first = File(requireNotNull(current().customPath))
        picked.delete()
        assertTrue(first.isFile)
        compose.onNodeWithText("原始卡面").performClick()
        compose.waitUntil(10_000) { !current().useCustom }
        assertEquals(repo.avatarFile(id)?.path, current().displayPath)
        assertTrue(first.isFile)
        compose.onNodeWithText("自定义卡面").performClick()
        compose.waitUntil(10_000) { current().displayPath == first.path }
        picked = temp.newFile().also { it.writeText("invalid") }
        compose.onNodeWithText("更换自定义图片").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("无法识别所选图片").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(first.path, current().displayPath)
        picked = image(Color.GREEN)
        compose.onNodeWithText("更换自定义图片").performClick()
        compose.waitUntil(10_000) { current().useCustom && current().customPath != first.path && !first.exists() }
        val restored = CharacterRepository(temp.root)
        assertEquals(current(), restored.covers.value[id])
        assertArrayEquals(original, requireNotNull(restored.avatarFile(id)).readBytes())
        assertArrayEquals(source, requireNotNull(restored.sourceFile(id)).readBytes())
    }

    @Test fun cardWithoutOriginalCanSwitchBackToPlaceholder() = runBlocking {
        val repo = CharacterRepository(temp.root)
        val source = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Sample"}}""".toByteArray()
        val id = (repo.import(source, "sample.json") as CharacterSaveResult.Saved).character.id
        assertNull(repo.covers.value.getValue(id).displayPath)
        val picked = image(Color.BLUE)
        repo.replaceCover(id, picked::inputStream)
        val custom = repo.covers.value.getValue(id).displayPath
        assertNotNull(custom)
        repo.selectCover(id, false)
        val restored = CharacterRepository(temp.root)
        assertNull(restored.covers.value.getValue(id).displayPath)
        restored.selectCover(id, true)
        assertEquals(custom, restored.covers.value.getValue(id).displayPath)
    }
}
