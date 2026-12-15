package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.OutputStream

class ReadingFileProvider : FileProvider()

internal enum class ReadingFormat(val mime: String, val label: String, val description: String) {
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Word 文档", "用 Word 或 WPS 继续编辑，保留段落和强调"),
    TXT("text/plain", "纯文本", "用任意文本编辑器修改，UTF-8 编码"),
    EPUB("application/epub+zip", "电子书", "带封面和目录，适合导入阅读器"),
}

private val invalidXml = Regex("[^\\x{9}\\x{a}\\x{d}\\x{20}-\\x{d7ff}\\x{e000}-\\x{fffd}\\x{10000}-\\x{10ffff}]")
internal fun xml(value: String) = invalidXml.replace(value, "�").replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;")

internal fun ReadingBook.filename(format: ReadingFormat): String {
    val stem = title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim(' ', '.')
    return stem.take(80).trimEnd { it.isHighSurrogate() }.ifBlank { "阅读稿" } + "." + format.name.lowercase()
}

internal fun ReadingBook.writeTo(format: ReadingFormat, output: OutputStream) {
    when (format) {
        ReadingFormat.EPUB -> writeEpub(output)
        ReadingFormat.DOCX -> writeDocx(output)
        ReadingFormat.TXT -> output.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write(title)
            for (entry in entries) {
                writer.write("\n\n" + entry.speaker + "\n")
                writer.write(entry.plainText())
            }
        }
    }
}

internal fun ReadingBook.cachedFile(context: Context, format: ReadingFormat): File {
    val dir = File(context.cacheDir, "reading").apply { mkdirs() }
    val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
    dir.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
    val file = File.createTempFile("book-", "." + format.name.lowercase(), dir)
    try {
        file.outputStream().buffered().use { writeTo(format, it) }
        return file
    } catch (error: Exception) { file.delete(); throw error }
}

internal fun readerIntent(context: Context, file: File, displayName: String): Intent {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".reading", file, displayName)
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, ReadingFormat.EPUB.mime)
        clipData = ClipData.newRawUri(displayName, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
