package io.github.zvensmoluya.tavernplayer.characters

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

private const val MAX_COVER_BYTES = 32L * 1024 * 1024
private const val MAX_COVER_EDGE = 1024

internal fun writeCharacterCover(destination: File, openImage: () -> InputStream?) {
    val source = File.createTempFile(".cover-", ".tmp", destination.parentFile)
    try {
        val stream = openImage() ?: throw IOException("无法打开所选图片")
        stream.use { input ->
            source.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_COVER_BYTES) { "请选择 32 MiB 以内的图片" }
                    output.write(buffer, 0, count)
                }
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "无法识别所选图片" }
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_COVER_EDGE) {
            options.inSampleSize *= 2
        }
        val decoded = BitmapFactory.decodeFile(source.path, options) ?: throw IOException("无法读取所选图片")
        try {
            val transform = Matrix()
            // The platform decoder leaves camera orientation in EXIF metadata.
            val exif = try { ExifInterface(source.path) } catch (_: IOException) { null }
            val orientation = exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
                ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f)
                ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE -> {
                    transform.setScale(-1f, 1f)
                    transform.postRotate(if (orientation == ExifInterface.ORIENTATION_TRANSPOSE) 270f else 90f)
                }
            }
            val image = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
            try {
                FileOutputStream(destination).use { output ->
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) { "无法保存卡面" }
                    output.fd.sync()
                }
            } finally {
                if (image !== decoded) image.recycle()
            }
        } finally {
            decoded.recycle()
        }
    } finally {
        source.delete()
    }
}
