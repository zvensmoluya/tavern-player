package io.github.zvensmoluya.tavernplayer.conversation.reading

import java.io.OutputStream
import java.io.Writer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun ReadingBook.writeDocx(output: OutputStream) {
    require(entries.isNotEmpty())
    ZipOutputStream(output).use { zip ->
        fun part(path: String, content: String) {
            zip.putNextEntry(ZipEntry(path))
            zip.write(content.encodeToByteArray())
            zip.closeEntry()
        }
        part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
            <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
            <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>""")
        part("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
            <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
            </Relationships>""")

        zip.putNextEntry(ZipEntry("word/document.xml"))
        val writer = zip.bufferedWriter()
        writer.write("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
        writer.paragraph(listOf(ReadingRun(title, bold = true)), headingSize = 36)
        for (entry in entries) {
            if (entry.speaker.isNotBlank()) writer.paragraph(listOf(ReadingRun(entry.speaker, bold = true)), headingSize = 24)
            for (paragraph in entry.paragraphs) writer.paragraph(paragraph)
        }
        writer.write("</w:body></w:document>")
        writer.flush()
        zip.closeEntry()
    }
}

private fun Writer.paragraph(runs: List<ReadingRun>, headingSize: Int? = null) {
    write("<w:p>")
    if (headingSize != null) write("""<w:pPr><w:keepNext/><w:spacing w:before="240" w:after="80"/></w:pPr>""")
    for (run in runs) {
        write("<w:r><w:rPr>")
        if (run.bold) write("<w:b/>")
        if (run.italic) write("<w:i/>")
        if (headingSize != null) write("""<w:sz w:val="$headingSize"/>""")
        write("</w:rPr>")
        run.text.lineSequence().forEachIndexed { index, line ->
            if (index > 0) write("<w:br/>")
            write("""<w:t xml:space="preserve">""")
            write(xml(line).replace("\t", """</w:t><w:tab/><w:t xml:space="preserve">"""))
            write("</w:t>")
        }
        write("</w:r>")
    }
    write("</w:p>")
}
