/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import androidx.ink.geometry.MutableVec
import androidx.ink.strokes.Stroke
import app.reanotes.core.StrokeData
import java.util.concurrent.Executors
import kotlin.math.ceil

/** A finished stroke ready to paint: its data and its filled outline in page coordinates. */
class Item(val data: StrokeData, ink: Stroke) {
    val path = Path()
    val bounds = RectF(data.left - 2, data.top - 2, data.right + 2, data.bottom + 2)

    init {
        val shape = ink.shape
        val v = MutableVec()
        for (group in 0 until shape.getRenderGroupCount()) {
            for (outline in 0 until shape.getOutlineCount(group)) {
                for (i in 0 until shape.getOutlineVertexCount(group, outline)) {
                    shape.populateOutlinePosition(group, outline, i, v)
                    if (i == 0) path.moveTo(v.x, v.y) else path.lineTo(v.x, v.y)
                }
                path.close()
            }
        }
    }
}

/**
 * Finished ink painted once into a bitmap a little larger than the view.
 * A change repaints only its own area; panning and zooming move the bitmap
 * while a sharp one is painted in the background. All methods are called on
 * the UI thread.
 */
class StrokeCache(private val snapshot: () -> List<Item>, private val onReady: () -> Unit) {
    private class Frame(val bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val pageToBitmap = Matrix()
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var front: Frame? = null
    private val spare = ArrayDeque<Frame>()
    private var width = 0
    private var height = 0
    private var marginX = 0
    private var marginY = 0
    private val wanted = Matrix()
    private var stale = false
    private var rendering = false
    /** Areas changed while a background paint was running. */
    private val missed = mutableListOf<RectF>()

    fun resize(viewWidth: Int, viewHeight: Int) {
        marginX = ceil(viewWidth * MARGIN).toInt()
        marginY = ceil(viewHeight * MARGIN).toInt()
        width = viewWidth + 2 * marginX
        height = viewHeight + 2 * marginY
        front = null
        spare.clear()
    }

    /** The page moved or was reloaded. */
    fun invalidate(pageToView: Matrix) {
        wanted.set(pageToView)
        wanted.postTranslate(marginX.toFloat(), marginY.toFloat())
        stale = true
        render()
    }

    /** Strokes were added or removed within [area] (page coordinates). */
    fun changed(area: RectF) {
        if (rendering) missed += RectF(area)
        front?.let { repaint(it, area, snapshot()) }
    }

    fun draw(canvas: Canvas, pageToView: Matrix) {
        val frame = front ?: return
        val toView = Matrix()
        if (!frame.pageToBitmap.invert(toView)) return
        toView.postConcat(pageToView)
        canvas.drawBitmap(frame.bitmap, toView, bitmapPaint)
    }

    private fun render() {
        if (rendering || !stale || width == 0) return
        stale = false
        rendering = true
        // Three bitmaps rotate, so the one being painted is never on screen.
        val frame = if (spare.size >= 2) spare.removeFirst()
        else Frame(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
        frame.pageToBitmap.set(wanted)
        val items = snapshot()
        val size = width to height
        worker.execute {
            repaint(frame, null, items)
            ui.post {
                rendering = false
                if (size == width to height) {
                    val now = snapshot()
                    missed.forEach { repaint(frame, it, now) }
                    front?.let { spare.addLast(it) }
                    front = frame
                    onReady()
                } else {
                    stale = true
                }
                missed.clear()
                render()
            }
        }
    }

    /** Repaints [area], or everything if null. Strokes are drawn oldest first. */
    private fun repaint(frame: Frame, area: RectF?, items: List<Item>) {
        val canvas = frame.canvas
        val visible = RectF(0f, 0f, frame.bitmap.width.toFloat(), frame.bitmap.height.toFloat())
        val toPage = Matrix()
        if (!frame.pageToBitmap.invert(toPage)) return
        toPage.mapRect(visible)
        if (area != null && !visible.intersect(area)) return
        canvas.save()
        canvas.setMatrix(frame.pageToBitmap)
        canvas.clipRect(visible)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        // Local paint: the UI thread and the worker may both be here.
        val ink = Paint(paint)
        for (item in items) {
            if (!RectF.intersects(item.bounds, visible)) continue
            ink.color = item.data.color
            canvas.drawPath(item.path, ink)
        }
        canvas.restore()
    }

    private companion object {
        const val MARGIN = 0.2f
    }
}
