package io.github.zvensmoluya.tavernplayer.conversation.reading

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadingCoverAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val book = ReadingBook("雨夜", "守灯人", listOf(
        ReadingEntry("守灯人", false, listOf(listOf(ReadingRun("灯亮了。")))),
    ))
    private val marker = "private-card-metadata"

    @Test fun portraitAndLandscapeKeepAllCornersAndAspectRatio() {
        val file = File.createTempFile("private-cover-", ".png", context.cacheDir)
        try {
            for ((width, height) in listOf(200 to 500, 500 to 200)) {
                writeCard(file, width, height)
                val jpeg = export(file)
                val image = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
                try {
                    assertEquals(600, image.width)
                    assertEquals(860, image.height)
                    // Locate the artwork independently of the title panel and page margins.
                    val pixels = IntArray(image.width * image.height)
                    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                    val art = Rect()
                    pixels.forEachIndexed { i, pixel ->
                        if (Color.red(pixel) > 200 && Color.green(pixel) < 60) {
                            val x = i % image.width
                            val y = i / image.width
                            art.union(x, y, x + 1, y + 1)
                        }
                    }
                    assertFalse(art.isEmpty)
                    assertEquals(width.toDouble() / height, art.width().toDouble() / art.height(), 0.06)
                    assertEquals(image.width / 2f, art.exactCenterX(), 4f)
                    assertTrue(Color.blue(image.getPixel(art.centerX(), art.centerY())) > 200)
                    for (x in listOf(.05f, .95f)) for (y in listOf(.05f, .95f)) {
                        val pixel = image.getPixel(art.left + (art.width() * x).toInt(), art.top + (art.height() * y).toInt())
                        assertTrue(Color.red(pixel) > 200 && Color.green(pixel) < 60)
                    }
                } finally { image.recycle() }
            }
        } finally { file.delete() }
    }

    @Test fun missingAndDamagedImagesUseTheSameTextCoverAsNoSelection() {
        val plain = export(null)
        val file = File.createTempFile("broken-", ".png", context.cacheDir)
        try {
            file.writeText(marker)
            assertArrayEquals(plain, export(file))
        } finally { file.delete() }
        assertArrayEquals(plain, export(file))
    }

    private fun export(source: File?): ByteArray {
        val file = book.cachedFile(context, ReadingFormat.EPUB, coverPath = source?.absolutePath)
        try {
            return ZipFile(file).use { zip ->
                val parts = zip.entries().asSequence().associate { entry ->
                    entry.name to zip.getInputStream(entry).use { it.readBytes() }
                }
                for ((name, data) in parts) {
                    val raw = data.toString(Charsets.ISO_8859_1)
                    assertFalse(marker in raw)
                    if (source != null) assertFalse(source.name in name || source.name in raw)
                }
                assertEquals(listOf("EPUB/cover.jpg"), parts.keys.filter { it.endsWith(".jpg") || it.endsWith(".png") })
                assertTrue("cover-image" in parts.getValue("EPUB/book.opf").decodeToString())
                assertTrue("cover.jpg" in parts.getValue("EPUB/cover.xhtml").decodeToString())
                parts.getValue("EPUB/cover.jpg").also { assertTrue(it[0] == 0xff.toByte() && it[1] == 0xd8.toByte()) }
            }
        } finally { file.delete() }
    }

    private fun writeCard(file: File, width: Int, height: Int) {
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream()
        try {
            image.eraseColor(Color.BLUE)
            val canvas = Canvas(image)
            val paint = Paint().apply { color = Color.RED }
            for (x in listOf(0f, width * .9f)) for (y in listOf(0f, height * .9f)) {
                canvas.drawRect(x, y, x + width * .1f, y + height * .1f, paint)
            }
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        } finally { image.recycle() }
        // Insert a valid private tEXt chunk just before IEND.
        val png = bytes.toByteArray()
        val chunk = "tEXtComment\u0000$marker".encodeToByteArray()
        DataOutputStream(file.outputStream()).use {
            it.write(png, 0, png.size - 12)
            it.writeInt(chunk.size - 4)
            it.write(chunk)
            it.writeInt(CRC32().apply { update(chunk) }.value.toInt())
            it.write(png, png.size - 12, 12)
        }
    }
}
