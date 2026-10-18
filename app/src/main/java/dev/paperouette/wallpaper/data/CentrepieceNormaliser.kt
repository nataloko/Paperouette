package dev.paperouette.wallpaper.data

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns whatever the user picked into a square PNG with a transparent surround, ready to sit at the
 * centre of rotation.
 *
 * A picture with transparency is a logo, and is kept whole: shrunk to fit and centred on a square
 * canvas, never cropped. An opaque one is a photograph, and is cut to the circle inscribed in its
 * centre square. `Bitmap.hasAlpha()` cannot tell the two apart, being true for every ARGB_8888
 * bitmap, so the pixels themselves are scanned.
 */
internal object CentrepieceNormaliser {
    const val DECODE_EDGE = 2048
    const val MAX_EDGE = 1024

    /** The PNG, or null when the bytes are not a picture this device can decode. */
    fun normalise(raw: ByteArray): ByteArray? {
        val decoded = decode(raw) ?: return null
        var square: Bitmap? = null
        try {
            square = if (hasTransparency(decoded)) pad(decoded) else circle(decoded)
            val output = ByteArrayOutputStream()
            if (!square.compress(Bitmap.CompressFormat.PNG, 100, output)) return null
            return output.toByteArray()
        } catch (_: OutOfMemoryError) {
            return null
        } finally {
            square?.recycle()
            decoded.recycle()
        }
    }

    private fun decode(raw: ByteArray): Bitmap? = try {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(raw))
        val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
            val longer = max(info.size.width, info.size.height)
            if (longer > DECODE_EDGE) {
                val scale = DECODE_EDGE.toFloat() / longer
                decoder.setTargetSize(
                    max(1, (info.size.width * scale).roundToInt()),
                    max(1, (info.size.height * scale).roundToInt()),
                )
            }
        }
        if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun hasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { (it ushr 24) < 255 }) return true
        }
        return false
    }

    private fun pad(source: Bitmap): Bitmap {
        val longer = max(source.width, source.height)
        val scale = min(1f, MAX_EDGE.toFloat() / longer)
        val width = max(1, (source.width * scale).roundToInt())
        val height = max(1, (source.height * scale).roundToInt())
        val side = max(width, height)
        val canvasBitmap = createBitmap(side, side)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val left = (side - width) / 2
        val top = (side - height) / 2
        Canvas(canvasBitmap).drawBitmap(source, null, Rect(left, top, left + width, top + height), paint)
        return canvasBitmap
    }

    private fun circle(source: Bitmap): Bitmap {
        val shorter = min(source.width, source.height)
        val side = min(shorter, MAX_EDGE)
        val matrix = Matrix().apply {
            postTranslate(-((source.width - shorter) / 2f), -((source.height - shorter) / 2f))
            postScale(side.toFloat() / shorter, side.toFloat() / shorter)
        }
        val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
        val output = createBitmap(side, side)
        Canvas(output).drawCircle(side / 2f, side / 2f, side / 2f, paint)
        return output
    }
}
