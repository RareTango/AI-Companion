package com.raretango.aicompanion.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import com.raretango.aicompanion.core.ImageInput
import java.io.ByteArrayOutputStream
import java.io.File

object Images {
    /**
     * Decodes [uri], shrinks it so its longest side is at most [maxSide] px and re-encodes it
     * as JPEG. A 768 px photo costs roughly 600 input tokens instead of ~1,600 at full size.
     */
    fun prepare(context: Context, uri: Uri, maxSide: Int): Pair<ImageInput, File> {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1.0, maxSide.toDouble() / maxOf(w, h))
            decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        }
        val dir = File(context.filesDir, "photos").apply { mkdirs() }
        val file = File(dir, "photo_${System.currentTimeMillis()}.jpg")
        file.writeBytes(bytes)
        return ImageInput(Base64.encodeToString(bytes, Base64.NO_WRAP), "image/jpeg") to file
    }
}
