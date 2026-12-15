package io.github.zvensmoluya.tavernplayer.conversation.reading

import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Test

class ReadingNamesTest {
    private val book = ReadingBook("给小雨和 Ann+ 的信", "小雨的朋友", listOf(
        ReadingEntry("小雨", true, listOf(listOf(ReadingRun("我是Ann+。")))),
        ReadingEntry("小雨的朋友", false, listOf(
            listOf(ReadingRun("等一等，小", bold = true), ReadingRun("雨。", italic = true)),
            listOf(ReadingRun("{{ user }}、{{USER}}、{{username}}、ANN+、小雨点、阿雨。")),
        )),
    ))

    @Test fun `replace all signatures names and macros once including across emphasis`() {
        val renamed = book.withPlayerName("Ann+", "星\$1", "小雨点，阿雨")
        assertEquals("给星\$1和 星\$1 的信", renamed.title)
        assertEquals("星\$1的朋友", renamed.character)
        assertEquals("星\$1\n我是星\$1。\n\n星\$1的朋友\n等一等，星\$1。\n\n星\$1、星\$1、星\$1、星\$1、星\$1、星\$1。", renamed.plainText())
        assertEquals(ReadingRun("星\$1", bold = true), renamed.entries.last().paragraphs.first()[1])
        assertEquals(ReadingRun("。", italic = true), renamed.entries.last().paragraphs.first().last())
        assertTrue(book.plainText().contains("小雨"))
        assertTrue("Ann+、Ann+、Ann+、ANN+" in book.withPlayerName("Ann+", " ").plainText())
    }

    @Test fun `replies keep aliases for literal names and macros after skipping instructions and unfilled pages`() {
        val input = ReadingBook("{{char}} · 正文", "守灯人", listOf(
            ReadingEntry("Rin", true, listOf(listOf(ReadingRun("请继续")))),
            ReadingEntry("守灯人", false, listOf(listOf(ReadingRun("{{char}}看着 rin 和 {{user}}。")))),
            ReadingEntry("守灯人", false, emptyList()),
            ReadingEntry("守灯人", false, listOf(listOf(ReadingRun("未选中。")))),
        ))
        assertTrue("守灯人看着 rin 和 Rin。" in input.withPlayerName("Rin", "").plainText())
        val selected = ReadingSelection(input.withPlayerName("旅人", "星辰"), 0, 2, repliesOnly = true)
        assertEquals(listOf(1, 2), selected.indices)
        assertEquals(1, selected.skipped)
        assertEquals("守灯人 · 正文", selected.output.title)
        assertEquals("守灯人看着 星辰 和 星辰。", selected.output.plainText())
        val docx = ByteArrayOutputStream().also { selected.output.writeTo(ReadingFormat.DOCX, it) }
        val xml = ZipInputStream(docx.toByteArray().inputStream()).use { zip ->
            buildString { while (zip.nextEntry != null) append(zip.readBytes().decodeToString()) }
        }
        val text = xml.replace(Regex("<[^>]+>"), "")
        assertTrue(selected.output.plainText() in text)
        assertFalse(listOf("请继续", "rin", "未选中", "{{", "互动内容").any { it in text })
    }

    @Test fun `file names and editable files only use the redacted excerpt`() {
        val redacted = book.withPlayerName("Ann+", "旅人", "小雨点、阿雨")
        val excerpt = redacted.copy(entries = redacted.entries.takeLast(1))
        for (format in ReadingFormat.entries) {
            assertEquals("给旅人和 旅人 的信." + format.name.lowercase(), excerpt.filename(format))
        }
        val txt = ByteArrayOutputStream().also { excerpt.writeTo(ReadingFormat.TXT, it) }.toByteArray().decodeToString()
        assertEquals(excerpt.title + "\n\n" + excerpt.plainText(), txt)
        val docx = ByteArrayOutputStream().also { excerpt.writeTo(ReadingFormat.DOCX, it) }
        val xml = ZipInputStream(docx.toByteArray().inputStream()).use { zip ->
            buildString { while (zip.nextEntry != null) append(zip.readBytes().decodeToString()) }
        }
        for (file in listOf(txt, xml)) {
            assertTrue("旅人" in file)
            assertFalse(listOf("小雨", "阿雨", "Ann+", "{{", "我是").any { file.contains(it, ignoreCase = true) })
        }
    }

    @Test fun `an opening can be anonymized even before the player speaks`() {
        val opening = book.copy(entries = listOf(ReadingEntry("角色", false, listOf(listOf(ReadingRun("小雨小雨！"))))))
        assertEquals("角色\n小雨点小雨点！", opening.withPlayerName("小雨", "小雨点").plainText())
        assertEquals("阅读稿.txt", opening.copy(title = "...").filename(ReadingFormat.TXT))
    }
}
