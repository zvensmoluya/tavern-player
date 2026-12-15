package io.github.zvensmoluya.tavernplayer.conversation.reading

import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class ReadingDocxTest {
    private val word = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

    @Test
    fun `editable document contains only formatted preview text and a local package relationship`() {
        val book = ReadingBook("夜色 & <海>", "角色", listOf(
            ReadingEntry("旅人", true, listOf(listOf(ReadingRun("灯亮了。")))),
            ReadingEntry("守灯人", false, listOf(
                listOf(ReadingRun("别 "), ReadingRun("回头\r\n\t慢走", bold = true, italic = true)),
                listOf(ReadingRun("<w:object/>\u0000🌙")),
            )),
        ))
        val output = ByteArrayOutputStream()
        book.writeDocx(output)
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        val parts = mutableMapOf<String, Element>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                parts[entry.name] = parser.parse(zip.readBytes().inputStream()).documentElement
            }
        }
        assertEquals(setOf("[Content_Types].xml", "_rels/.rels", "word/document.xml"), parts.keys)
        val relationship = parts.getValue("_rels/.rels").getElementsByTagName("Relationship")
        assertEquals(1, relationship.length)
        val target = (relationship.item(0) as Element).getAttribute("Target")
        val documentType = parts.getValue("[Content_Types].xml").getElementsByTagName("Override").item(0) as Element
        assertEquals("/$target", documentType.getAttribute("PartName"))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml",
            documentType.getAttribute("ContentType"))
        val document = parts.getValue(target)
        val paragraphs = document.getElementsByTagNameNS(word, "p")
        assertEquals(listOf(book.title, "旅人", "灯亮了。", "守灯人", "别 回头慢走", "<w:object/>�🌙"),
            (0 until paragraphs.length).map { paragraphs.item(it).textContent })
        val reply = paragraphs.item(4) as Element
        val text = reply.getElementsByTagNameNS(word, "t")
        assertEquals("preserve", (text.item(0) as Element).getAttribute("xml:space"))
        val emphasis = reply.getElementsByTagNameNS(word, "r").item(1) as Element
        for (tag in listOf("b", "i", "br", "tab")) assertEquals(1, emphasis.getElementsByTagNameNS(word, tag).length)
        assertEquals(0, document.getElementsByTagNameNS(word, "object").length)
    }
}
