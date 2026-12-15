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
        assertSame(book, book.withPlayerName("Ann+", " "))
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
