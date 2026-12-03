/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import app.reanotes.core.pdf.Name
import app.reanotes.core.pdf.PdfFile
import app.reanotes.core.pdf.PdfWriter
import app.reanotes.core.pdf.Stream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * Smaller copies of large PDFs. Only JPEG pictures finer than the choice's
 * resolution are re-made; text, drawings, fonts and every other kind of picture
 * are copied as they are.
 */
object Shrink {
    enum class Level(val dpi: Int, val quality: Int) { HIGH(220, 85), COMPACT(150, 75) }

    private const val MB = 1024L * 1024

    /** Whether a file is large enough to ask about. */
    fun worthAsking(bytes: Long, pages: Int) = bytes > 25 * MB || bytes > 10 * MB && bytes / maxOf(pages, 1) > MB

    /** Writes the reduced copy of [from] to [to]; [longSide] is the longest page side in points. */
    fun write(from: File, to: File, longSide: Float, level: Level) {
        val source = PdfFile.open(from)
        // A picture as long as this fills the largest page at the chosen resolution.
        val limit = (level.dpi * longSide / 72).roundToInt()
        to.outputStream().buffered().use { out ->
            PdfWriter(out).writeCopy(source) { picture -> reduced(source, picture, limit, level.quality) }
        }
    }

    private fun reduced(pdf: PdfFile, picture: Stream, limit: Int, quality: Int): Stream? {
        val dict = picture.dict
        // A JPEG may be wrapped in further filters, which come off first.
        val filter = pdf.resolve(dict["Filter"])
        val filters = if (filter is List<*>) filter else listOfNotNull(filter)
        if (filters.lastOrNull() != Name("DCTDecode") || dict["Decode"] != null || pdf.resolve(dict["Mask"]) is List<*>) return null
        // Grey and RGB only: print colours would not survive the round trip.
        val space = pdf.resolve(dict["ColorSpace"])
        val profile = (space as? List<*>)?.takeIf { it.firstOrNull() == Name("ICCBased") }
            ?.let { (pdf.dict(it[1])?.get("N") as? Number)?.toInt() }
        if (space != Name("DeviceRGB") && space != Name("DeviceGray") && profile != 3 && profile != 1) return null
        val width = (pdf.resolve(dict["Width"]) as? Number)?.toInt() ?: return null
        val height = (pdf.resolve(dict["Height"]) as? Number)?.toInt() ?: return null
        val longest = maxOf(width, height)
        // Close to the limit already: re-making it would lose more than it saves.
        if (longest <= limit * 1.1f) return null
        return try {
            val jpeg = if (filters.size == 1) picture.data else runCatching {
                pdf.decode(Stream(mapOf("Filter" to filters.dropLast(1)), picture.data))
            }.getOrNull() ?: return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (longest / (inSampleSize * 2) >= limit) inSampleSize *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
            val scale = limit.toFloat() / longest
            val scaled = Bitmap.createScaledBitmap(
                decoded, maxOf(1, (width * scale).roundToInt()), maxOf(1, (height * scale).roundToInt()), true,
            )
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== decoded) decoded.recycle()
            val result = Stream(
                dict - "DecodeParms" - "Length" + mapOf(
                    "Width" to scaled.width, "Height" to scaled.height, "BitsPerComponent" to 8,
                    "Filter" to Name("DCTDecode"),
                    // JPEG written here is always three colours.
                    "ColorSpace" to if (profile == 3) dict["ColorSpace"] else Name("DeviceRGB"),
                ),
                out.toByteArray(),
            )
            scaled.recycle()
            result.takeIf { it.data.size < picture.data.size * 0.8 }
        } catch (e: OutOfMemoryError) {
            Log.w("ReaNotes", "picture too large to reduce")
            null
        }
    }
}
