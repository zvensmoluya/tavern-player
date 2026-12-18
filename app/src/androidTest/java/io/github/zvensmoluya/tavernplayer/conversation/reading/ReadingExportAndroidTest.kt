package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zvensmoluya.tavernplayer.app.AppGraph
import io.github.zvensmoluya.tavernplayer.characters.CharacterCover
import io.github.zvensmoluya.tavernplayer.conversation.*
import io.github.zvensmoluya.tavernplayer.conversation.web.BrowserEnvironment
import io.github.zvensmoluya.tavernplayer.ui.theme.TavernPlayerTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadingExportAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val title = "别开门"
    private val state = ChatUiState(conversationId = "sample", character = DemoConversationContent.character.snapshot(),
        messages = listOf(
            entry("1", MessageRole.ASSISTANT, "雨落在窗沿。"),
            entry("2", MessageRole.USER, "我把信放在桌上。"),
            entry("3", MessageRole.ASSISTANT, "她摇摇头。\n\n**原话**。").copy(displayChanges = mapOf("原话" to "别回头")),
            entry("4", MessageRole.SYSTEM, "系统提示"),
            entry("5", MessageRole.USER, "隐藏发言").copy(hidden = true),
        ))

    private fun entry(id: String, role: MessageRole, display: String) = ChatMessageState(
        ConversationMessage(id, role, display, if (role == MessageRole.USER) "旅人" else "守灯人", sourceText = "内部原文"),
        displayContent = "<script>渲染模板</script>", displayReasoning = listOf("内部思考"))

    @Test fun exportedFileContainsOnlyPreviewAndCanBeReadThroughContentUri() = runBlocking {
        val book = prepareReadingBook(context, title, "守灯人", state.messages)
        assertEquals(3, book.entries.size)
        assertEquals("她摇摇头。\n\n别回头。", book.entries.last().plainText())
        val file = book.cachedFile(context, ReadingFormat.EPUB)
        try {
            ZipFile(file).use { zip ->
                assertEquals("mimetype", zip.entries().nextElement().name)
                val body = zip.getInputStream(zip.getEntry("EPUB/part0.xhtml")).bufferedReader().readText()
                assertTrue(body.contains("<strong>别回头</strong>"))
                assertFalse(listOf("渲染模板", "内部原文", "内部思考", "系统提示", "隐藏发言").any(body::contains))
            }
            val intent = readerIntent(context, file, book.filename(ReadingFormat.EPUB))
            assertEquals(ReadingFormat.EPUB.mime, intent.type)
            assertEquals("content", intent.data!!.scheme)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertArrayEquals(file.readBytes(), context.contentResolver.openInputStream(intent.data!!)!!.use { it.readBytes() })
            val options = InstrumentationRegistry.getArguments()
            if (options.getString("keepReadingSample") == "true")
                file.copyTo(File(context.cacheDir, "reading-sample.epub"), overwrite = true)
            options.getString("readingSampleViewer")?.let { viewer ->
                val copy = book.cachedFile(context, ReadingFormat.EPUB)
                val open = readerIntent(context, copy, book.filename(ReadingFormat.EPUB)).setPackage(viewer)
                compose.runOnIdle { compose.activity.startActivity(open) }
            }
        } finally { file.delete() }
        Unit
    }

    private fun saveTo(target: File, verify: (Intent) -> Unit) =
        object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    val intent = input as Intent
                    assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
                    verify(intent)
                    val destination: Uri = readerIntent(context, target, "sample.tmp").data!!
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(destination))
                }
            }
        }

    @Test fun epubUsesSelectedCustomCoverUntilDisabledOrAnonymized() {
        val target = File.createTempFile("test-", ".epub", File(context.cacheDir, "reading").apply { mkdirs() })
        val card = File.createTempFile("art-", ".png", context.cacheDir)
        val owner = saveTo(target) { assertEquals(ReadingFormat.EPUB.mime, it.type) }
        val browser = AppGraph(context).browserEnvironment
        val cover = CharacterCover(customPath = card.path, useCustom = true)
        val environment = BrowserEnvironment(context, browser.images, browser.resources,
            assetFile = { _, _ -> null }, avatarFile = { null },
            characterCovers = MutableStateFlow(mapOf(state.character.assetId to cover)))
        val label = "EPUB 用角色卡面作封面"
        fun saveAndCheck(illustrated: Boolean) {
            compose.onAllNodesWithText("电子书 · EPUB").onLast().performClick()
            compose.onNodeWithText("保存文件").performClick()
            waitFor("EPUB 已保存")
            ZipFile(target).use { zip ->
                val image = zip.getInputStream(zip.getEntry("EPUB/cover.jpg")).use { BitmapFactory.decodeStream(it)!! }
                try { assertEquals(illustrated, Color.red(image.getPixel(300, 320)) < 40) }
                finally { image.recycle() }
            }
        }
        try {
            val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.BLUE)
            card.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    TavernPlayerTheme {
                        ChatScreen(state.copy(readOnlyReason = "测试"), ChatScreenActions({}, {}, {}, {}, { _, _ -> }, {}, {}),
                            browserEnvironment = environment, conversationTitle = title)
                    }
                }
            }
            compose.onNodeWithTag("chatMore").performClick()
            compose.onNodeWithText("导出对话").performClick()
            waitFor("完整对话")
            compose.onNodeWithContentDescription("选择格式").performClick()
            compose.onNodeWithText(label).assertIsOn()
            saveAndCheck(true)
            compose.onNodeWithContentDescription("选择格式").performClick()
            compose.onNodeWithText(label).performClick().assertIsOff()
            saveAndCheck(false)
            compose.onNodeWithContentDescription("选择格式").performClick()
            compose.onNodeWithText(label).performClick().assertIsOn()
            compose.onAllNodesWithText("电子书 · EPUB").onLast().performClick()
            compose.onNodeWithText("替换名字").performClick()
            compose.onNodeWithText("应用到预览").performClick()
            waitFor("化名 · 玩家")
            compose.onNodeWithContentDescription("选择格式").performClick()
            compose.onNodeWithText(label).assertIsOff()
            saveAndCheck(false)
        } finally { card.delete(); target.delete() }
    }

    @Test fun menuPreviewCopyAndFilesUseTheSameAnonymizedExcerpt() {
        val target = File.createTempFile("test-", ".tmp", File(context.cacheDir, "reading").apply { mkdirs() })
        var format = ReadingFormat.DOCX
        val owner = saveTo(target) { intent ->
            assertEquals(format.mime, intent.type)
            assertEquals("给星辰.${format.name.lowercase()}", intent.getStringExtra(Intent.EXTRA_TITLE))
        }
        try {
            val sample = state.copy(messages = state.messages + entry("6", MessageRole.ASSISTANT, "旅人，{{user}}，小旅，**别回头**。"))
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    TavernPlayerTheme {
                        ChatScreen(sample, ChatScreenActions({}, {}, {}, {}, { _, _ -> }, {}, {}), conversationTitle = "给旅人")
                    }
                }
            }
            compose.onNodeWithTag("chatMore").performClick()
            compose.onNodeWithText("导出对话").performClick()
            waitFor("完整对话")
            compose.onNodeWithText("旅人，旅人，小旅，别回头。").assertExists()
            compose.onNodeWithText("4 条 · ", substring = true).assertIsDisplayed()
            if (InstrumentationRegistry.getArguments().getString("keepReadingSample") == "true") {
                val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                File(context.cacheDir, "reading-preview.png").outputStream().use {
                    screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                screen.recycle()
            }
            compose.onNodeWithText("截取片段").performClick()
            compose.onAllNodesWithText("从这条开始")[1].performClick()
            compose.onNodeWithText("3 条 · ", substring = true).assertIsDisplayed()
            compose.onNodeWithText("完成截取").performClick()
            compose.onNodeWithText("替换名字").performClick()
            compose.onNode(hasSetTextAction() and hasText("化名")).performTextReplacement("星辰")
            compose.onNode(hasSetTextAction() and hasText("其他称呼（可选）")).performTextReplacement("小旅")
            compose.onNodeWithText("应用到预览").performClick()
            waitFor("给星辰")
            compose.onNodeWithText("复制文本").performClick()
            val clip = compose.runOnIdle { context.getSystemService(ClipboardManager::class.java).primaryClip }
            val text = "星辰\n我把信放在桌上。\n\n守灯人\n她摇摇头。\n\n别回头。\n\n守灯人\n星辰，星辰，星辰，别回头。"
            assertEquals(text, clip!!.getItemAt(0).text.toString())
            assertEquals("给星辰", clip.description.label.toString())
            for (choice in ReadingFormat.entries) {
                format = choice
                compose.onNodeWithContentDescription("选择格式").performClick()
                compose.onNodeWithText("EPUB 用角色卡面作封面").assertDoesNotExist()
                compose.onAllNodesWithText("${choice.label} · $choice").onLast().performClick()
                compose.onNodeWithText("保存文件").performClick()
                waitFor("$choice 已保存")
                if (choice == ReadingFormat.TXT) {
                    assertEquals("给星辰\n\n$text", target.readText())
                } else ZipFile(target).use { zip ->
                    val xml = zip.entries().asSequence().filterNot { it.name.endsWith(".jpg") }.joinToString("") {
                        zip.getInputStream(it).bufferedReader().use { input -> input.readText() }
                    }
                    assertTrue("给星辰" in xml && "我把信放在桌上。" in xml && "别回头" in xml)
                    assertFalse(listOf("雨落在窗沿", "旅人", "小旅", "{{user}}", "内部原文", "内部思考").any(xml::contains))
                }
            }
            compose.onNodeWithText("截取片段").performClick()
            compose.onAllNodesWithText("到这条结束").onFirst().performClick()
            compose.onNodeWithText("1 条 · ", substring = true).assertIsDisplayed()
            compose.onNodeWithText("恢复全文").performClick()
            compose.onNodeWithText("化名 · 星辰").performClick()
            compose.onNodeWithText("恢复原名").performClick()
            waitFor("给旅人")
            compose.onNodeWithText("4 条 · ", substring = true).assertIsDisplayed()
        } finally { target.delete() }
    }

    private fun waitFor(label: String) {
        compose.waitUntil(20_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun repliesOnlyRemovesInstructionsAndAutoTitleButKeepsNameReplacement() {
        val messages = listOf(
            entry("1", MessageRole.USER, "用第三人称续写"),
            entry("2", MessageRole.ASSISTANT, "<now_plot>旅人敲了敲门。"),
            entry("3", MessageRole.USER, "增加环境描写"),
            entry("4", MessageRole.ASSISTANT, "门外下起了雨。"),
        )
        compose.setContent { ReadingExportDialog("用第三人称续写", "守灯人", "旅人", messages) {} }
        waitFor("完整对话")
        compose.onNodeWithText("仅角色回复").performClick()
        waitFor("守灯人 · 正文")
        compose.onNodeWithText("用第三人称续写").assertDoesNotExist()
        compose.onNodeWithText("增加环境描写").assertDoesNotExist()
        compose.onNodeWithText("替换名字").performClick()
        compose.onNode(hasSetTextAction() and hasText("化名")).performTextReplacement("星辰")
        compose.onNodeWithText("应用到预览").performClick()
        waitFor("星辰敲了敲门。")
        compose.onNodeWithText("复制文本").performClick()
        val clip = compose.runOnIdle { context.getSystemService(ClipboardManager::class.java).primaryClip!! }
        assertEquals("星辰敲了敲门。\n\n门外下起了雨。", clip.getItemAt(0).text.toString())
        assertEquals("守灯人 · 正文", clip.description.label.toString())
        compose.onNodeWithContentDescription("修改导出标题").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("雨夜")
        compose.onNodeWithText("应用到预览").performClick()
        waitFor("雨夜")
    }

    @Test fun emptyPageCanBeSkippedOrFilledWithoutChangingTheConversation() {
        val messages = List(20) { entry("$it", MessageRole.ASSISTANT, "第 $it 段。") } +
            entry("last", MessageRole.ASSISTANT, "~~~html\n<html><body><button>操作</button></body></html>\n~~~")
        compose.setContent { ReadingExportDialog(title, "角色", "旅人", messages) {} }
        waitFor("1 条没有可读文字，导出时跳过 · 查看")
        compose.onNodeWithText("1 条没有可读文字，导出时跳过 · 查看").performClick()
        compose.onNodeWithText("补写正文").assertIsDisplayed()
        compose.onNodeWithText("复制文本").performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = compose.runOnIdle { clipboard.primaryClip!!.getItemAt(0).text.toString() }
        assertTrue(text.endsWith("第 19 段。"))
        assertFalse("互动内容" in text || "操作" in text)
        compose.onNodeWithText("看开头").performClick()
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText("看末尾").performClick()
        compose.onNodeWithText("第 21 条 · 无可读文字").assertIsDisplayed()
        compose.onNodeWithText("补写正文").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("灯熄了。")
        compose.onNodeWithText("应用到预览").performClick()
        waitFor("完整对话")
        compose.onNodeWithText("21 条 · ", substring = true).assertIsDisplayed()
        compose.onNodeWithText("复制文本").performClick()
        assertTrue(compose.runOnIdle { clipboard.primaryClip!!.getItemAt(0).text.toString() }.endsWith("守灯人\n灯熄了。"))
        assertFalse("灯熄了。" in messages.last().message.content)
    }
}

@RunWith(AndroidJUnit4::class)
class ReadingPreviewAndroidTest {
    @Test fun playerGuidanceStaysOutOfExportedText() = runBlocking {
        val player = ChatMessageState(ConversationMessage("1", MessageRole.USER, "我抬头看着他。", "旅人"),
            turnGuidance = "本轮请用短句")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = prepareReadingBook(context, "测试", "角色", listOf(player))
        assertEquals("旅人\n我抬头看着他。", book.plainText())
    }

    @Test fun recentReaderPageKeepsTheSameStoryAsEarlierMessages() = runBlocking {
        val messages = List(95) { index ->
            if (index % 2 == 1) return@List ChatMessageState(ConversationMessage("$index", MessageRole.USER, "谁？", "旅人"))
            val story = "第 ${index + 1} 声。\n\n**别回头**。"
            val body = if (index == 94) "<now_plot>\n$story" else "<now_plot>\n$story\n</now_plot>"
            val display = if (index < 84) body else
                "<style>.box{display:none}</style><div class='box'>秘密</div>\n\n" +
                    "~~~html\n<html><head><link rel='stylesheet' href='theme.css'></head>" +
                    "<body><div>\n${story.replace("声", "")}\n</div><button>下一步</button><script>private()</script></body></html>\n~~~"
            ChatMessageState(ConversationMessage("$index", MessageRole.ASSISTANT, body, "角色"), displayContent = display)
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = prepareReadingBook(context, "测试", "角色", messages)
        assertEquals(messages.size, book.entries.size)
        for ((index, entry) in book.entries.withIndex()) {
            if (entry.player) continue
            assertEquals("第 ${index + 1} 声。\n\n别回头。", entry.plainText())
            assertTrue(entry.paragraphs.last().first().bold)
        }
        val file = book.cachedFile(context, ReadingFormat.EPUB)
        try {
            ZipFile(file).use { zip ->
                val last = zip.getInputStream(zip.getEntry("EPUB/part2.xhtml")).bufferedReader().use { it.readText() }
                for (number in 85..95 step 2) assertTrue("第 $number 声。" in last)
                assertFalse(listOf("秘密", "下一步", "private", "〔互动内容〕").any(last::contains))
            }
        } finally { file.delete() }
        Unit
    }

    @Test fun deeplyNestedMarkupLeavesFollowingMessagesReadable() = runBlocking {
        val nested = "<div>".repeat(3000) + "正文" + "</div>".repeat(3000)
        val messages = listOf(nested, "后续").mapIndexed { index, text ->
            ChatMessageState(ConversationMessage(index.toString(), MessageRole.USER, text, "玩家"), displayContent = text)
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = prepareReadingBook(context, "测试", "角色", messages)
        assertEquals(listOf("〔内容嵌套过深〕", "后续"), book.entries.map { it.plainText() })
    }

    @Test fun formattedBlocksAndNestedSpansSurviveQuickJsAndEpubExport() = runBlocking {
        val display = "<div>开场</div>\n\n~~~html\n<html><body><p>页内正文</p></body></html>\n~~~\n\n" +
            "雨声 <span title=\"注\"><em>渐远</em></span>。"
        val message = ChatMessageState(ConversationMessage("1", MessageRole.ASSISTANT, display, "角色"),
            displayContent = display)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val book = prepareReadingBook(context, "测试", "角色", listOf(message))
        assertEquals("开场\n\n页内正文\n\n雨声 渐远。", book.entries.single().plainText())
        val file = book.cachedFile(context, ReadingFormat.EPUB)
        try {
            ZipFile(file).use { zip ->
                val body = zip.getInputStream(zip.getEntry("EPUB/part0.xhtml")).bufferedReader().use { it.readText() }
                assertTrue("页内正文" in body && "<em>渐远</em>" in body)
            }
        } finally { file.delete() }
    }
}
