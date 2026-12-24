/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import app.penable.core.PdfRef
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil

/**
 * The pictures of the PDF pages on screen, under the text and ink. Each page has
 * one picture at about screen width, always ready for scrolling; when zoomed in,
 * the visible part is painted again sharply once movement stops. All methods are
 * called on the UI thread.
 */
class PdfLayer(private val onReady: () -> Unit) {
    private class Sharp(val ref: PdfRef, val area: RectF, val scale: Float, val bitmap: Bitmap)

    private val painter = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val pages = HashMap<PdfRef, Bitmap>()
    private val asked = HashSet<PdfRef>()
    private var wanted = emptySet<PdfRef>()
    private val sharp = HashMap<PdfRef, Sharp>()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var settle: Runnable? = null

    /** Keeps pictures for [refs] only, painting any not yet there at [width] pixels. */
    fun keep(refs: Set<PdfRef>, width: Int) {
        wanted = refs
        pages.keys.retainAll(refs)
        sharp.keys.retainAll(refs)
        if (width <= 0) return
        for (ref in refs) {
            val pixels = ref.pixelsAcross(minOf(width, MAX_WIDTH))
            if (pages[ref]?.width == pixels || !asked.add(ref)) continue
            painter.execute {
                val scale = pixels / ref.width
                val bitmap = Bitmap.createBitmap(pixels, ceil(ref.height * scale).toInt(), Bitmap.Config.ARGB_8888)
                val ok = Pdf.render(ref, bitmap, Matrix().apply { setScale(scale, scale) })
                ui.post {
                    asked.remove(ref)
                    if (ok && ref in wanted) {
                        pages[ref] = bitmap
                        onReady()
                    }
                }
            }
        }
    }

    /**
     * The view moved: [visible] is what can be seen of each page, in its own
     * points, and [scale] is pixels per point.
     */
    fun sharpen(visible: List<Pair<PdfRef, RectF>>, scale: Float) {
        settle?.let { ui.removeCallbacks(it) }
        val needed = visible.filter { (ref, area) ->
            val base = pages[ref]?.let { it.width / ref.width } ?: (MAX_WIDTH / ref.width)
            val have = sharp[ref]
            scale > base * 1.1f && !area.isEmpty &&
                (have == null || abs(have.scale / scale - 1) > 0.02f || !have.area.contains(area))
        }
        if (needed.isEmpty()) return
        settle = Runnable {
            for ((ref, area) in needed) {
                val region = RectF(area)
                painter.execute {
                    val bitmap = Bitmap.createBitmap(
                        maxOf(1, ceil(region.width() * scale).toInt()),
                        maxOf(1, ceil(region.height() * scale).toInt()),
                        Bitmap.Config.ARGB_8888,
                    )
                    val toBitmap = Matrix().apply {
                        setTranslate(-region.left, -region.top)
                        postScale(scale, scale)
                    }
                    if (Pdf.render(ref, bitmap, toBitmap)) {
                        ui.post {
                            if (ref in wanted) {
                                sharp[ref] = Sharp(ref, region, scale, bitmap)
                                onReady()
                            }
                        }
                    }
                }
            }
        }.also { ui.postDelayed(it, 120) }
    }

    /** Draws the page at the origin of [canvas], which is in page points. */
    fun draw(canvas: Canvas, ref: PdfRef) {
        val whole = pages[ref] ?: return
        canvas.drawBitmap(whole, null, RectF(0f, 0f, ref.width, ref.height), paint)
        sharp[ref]?.let { canvas.drawBitmap(it.bitmap, null, it.area, paint) }
    }

    private companion object {
        const val MAX_WIDTH = 1700
    }
}
