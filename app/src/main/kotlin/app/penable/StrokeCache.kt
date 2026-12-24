/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import androidx.ink.geometry.MutableVec
import androidx.ink.strokes.Stroke
import app.penable.core.StrokeData
import app.penable.core.Tool
import java.util.concurrent.Executors
import kotlin.math.ceil

private const val FINE = 8f

/** A finished stroke ready to paint: its data and its filled outline in page coordinates. */
class Item(val data: StrokeData, ink: Stroke?) {
    val path = Path()
    val bounds = RectF(data.left - 2, data.top - 2, data.right + 2, data.bottom + 2)

    init {
        when {
            ink != null -> outline(ink)
            data.tool.isShape -> shape()
            else -> rectangles()
        }
    }

    private fun shape() {
        val line = FloatArray(data.count * 2) { if (it % 2 == 0) data.x(it / 2) else data.y(it / 2) }
        if (data.tool == Tool.SHAPE_FILL) {
            path.set(polyline(line))
            return
        }
        // The line's filled outline, so that it is drawn and shared like any ink.
        // Outlined at several times its size: at page size the curves come out coarse.
        val pen = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = data.size * FINE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            if (data.tool == Tool.SHAPE_DASHED) pathEffect = dashes(data.size * FINE)
        }
        val large = FloatArray(line.size) { line[it] * FINE }
        pen.getFillPath(polyline(large), path)
        path.transform(Matrix().apply { setScale(1 / FINE, 1 / FINE) })
    }

    /** A mark on text: the whole line of it, or a rule under or through it. */
    private fun rectangles() {
        for (i in 0 until data.count - 1 step 2) {
            val left = data.x(i)
            val top = data.y(i)
            val right = data.x(i + 1)
            val bottom = data.y(i + 1)
            val rule = maxOf(0.8f, (bottom - top) * 0.07f)
            val (from, to) = when (data.tool) {
                Tool.UNDERLINE -> bottom - rule to bottom
                Tool.STRIKE_OUT -> (top + bottom - rule) / 2 to (top + bottom + rule) / 2
                else -> top to bottom
            }
            path.addRect(left, from, right, to, Path.Direction.CW)
        }
    }

    private fun outline(ink: Stroke) {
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

fun polyline(line: FloatArray) = Path().apply {
    moveTo(line[0], line[1])
    for (i in 2 until line.size step 2) lineTo(line[i], line[i + 1])
    if (line.size > 4 && line[0] == line[line.size - 2] && line[1] == line[line.size - 1]) close()
}

fun dashes(width: Float) = DashPathEffect(floatArrayOf(width * 3, width * 2.5f), 0f)

/** Highlighting lies behind writing and typing; everything else is drawn over them. */
val Tool.behind get() = this == Tool.HIGHLIGHTER || this == Tool.TEXT_HIGHLIGHT

/** Blends highlighting into what is there, so that dark print under it stays dark. */
fun highlightPaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = BlendMode.MULTIPLY }

private fun paintHighlights(canvas: Canvas, items: Collection<Item>, paint: Paint) {
    for (item in items) {
        if (!item.data.tool.behind) continue
        paint.color = item.data.color
        canvas.drawPath(item.path, paint)
    }
}

/** Typed boxes and then ink, with the highlighting put back where a box's colour hid it. */
private fun paintFront(canvas: Canvas, texts: Collection<TextItem>, items: Collection<Item>, ink: Paint, highlight: Paint) {
    for (text in texts) text.draw(canvas) { paintHighlights(it, items, highlight) }
    for (item in items) {
        if (item.data.tool.behind) continue
        ink.color = item.data.color
        canvas.drawPath(item.path, ink)
    }
}

/** A whole page's contents onto [canvas], which already shows its paper. */
fun paintPage(canvas: Canvas, texts: List<TextItem>, items: List<Item>) {
    val highlight = highlightPaint()
    paintHighlights(canvas, items, highlight)
    paintFront(canvas, texts, items, Paint(Paint.ANTI_ALIAS_FLAG), highlight)
}

/** One page's ink and where the page sits in the column of pages. */
/** Text lies under the ink, so typed notes can be written over. */
/** [printed] is a PDF page: highlighting there has to blend with print below the tiles. */
class Layer(val area: RectF, val items: Collection<Item>, val texts: Collection<TextItem> = emptyList(), val printed: Boolean = false)

/**
 * Finished ink painted once into tiles covering a little more than the view.
 * A change repaints, and so re-uploads, only the tiles it touches; panning and
 * zooming move the tiles while sharp ones are painted in the background. All
 * methods are called on the UI thread. [live] gives the pages as they are, not a
 * copy, so that a pen lift does not pay for every stroke on them.
 */
class StrokeCache(private val live: () -> List<Layer>, private val onReady: () -> Unit) {
    private class Tile(val left: Int, val top: Int, val bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        /** Nothing is painted here, so it is neither drawn nor uploaded. */
        var blank = true

        /**
         * Highlighting, kept apart so that it can be blended into the paper or
         * PDF below the tiles. It is opaque, white where nothing is marked, so
         * that plain modulation blends it: far cheaper for the graphics chip
         * than a multiply mode, at half the memory. Made only where needed.
         */
        var under: Bitmap? = null
        var underCanvas: Canvas? = null
        var underBlank = true
    }

    private class Frame(width: Int, height: Int) {
        val pageToFrame = Matrix()
        val tiles = (0 until height step TILE).flatMap { top ->
            (0 until width step TILE).map { left ->
                Tile(left, top, Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888))
            }
        }
        val width = tiles.maxOf { it.left } + TILE
        val height = tiles.maxOf { it.top } + TILE
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    // No anti-aliasing: neighbouring tiles must meet exactly when scaled.
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val underPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.MODULATE }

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

    /** Strokes were added or removed within [area] (column coordinates). */
    fun changed(area: RectF) {
        if (rendering) missed += RectF(area)
        front?.let { repaint(it, area, live()) }
    }

    fun draw(canvas: Canvas, pageToView: Matrix) {
        val frame = front ?: return
        val toView = Matrix()
        if (!frame.pageToFrame.invert(toView)) return
        toView.postConcat(pageToView)
        canvas.save()
        canvas.concat(toView)
        for (tile in frame.tiles) {
            val under = tile.under ?: continue
            if (!tile.underBlank) canvas.drawBitmap(under, tile.left.toFloat(), tile.top.toFloat(), underPaint)
        }
        for (tile in frame.tiles) {
            if (tile.blank) continue
            canvas.drawBitmap(tile.bitmap, tile.left.toFloat(), tile.top.toFloat(), tilePaint)
        }
        canvas.restore()
    }

    private fun render() {
        if (rendering || !stale || width == 0) return
        stale = false
        rendering = true
        // Three frames rotate, so the one being painted is never on screen.
        val frame = if (spare.size >= 2) spare.removeFirst() else Frame(width, height)
        frame.pageToFrame.set(wanted)
        // Copied, because strokes go on being added while the worker paints.
        val items = live().map { Layer(it.area, it.items.toList(), it.texts.toList(), it.printed) }
        val size = width to height
        worker.execute {
            repaint(frame, null, items)
            ui.post {
                rendering = false
                if (size == width to height) {
                    val now = live()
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

    /** Repaints [area] (page coordinates), or everything if null. Strokes are drawn oldest first. */
    private fun repaint(frame: Frame, area: RectF?, layers: List<Layer>) {
        // Work in whole frame pixels so no half-cleared fringe is left behind.
        val pixels = Rect(0, 0, frame.width, frame.height)
        if (area != null) {
            val mapped = RectF(area).also { frame.pageToFrame.mapRect(it) }
            val rounded = Rect().also { mapped.roundOut(it) }
            if (!pixels.intersect(rounded)) return
        }
        val toPage = Matrix()
        if (!frame.pageToFrame.invert(toPage)) return
        val region = RectF(pixels).also { toPage.mapRect(it) }
        // Each nearby stroke with its page; a stroke's bounds are relative to its page.
        val near = layers.filter { RectF.intersects(it.area, region) }.map { layer ->
            val local = RectF(region).apply { offset(-layer.area.left, -layer.area.top) }
            Layer(
                layer.area,
                layer.items.filter { RectF.intersects(it.bounds, local) },
                layer.texts.filter { RectF.intersects(it.bounds, local) },
                layer.printed,
            )
        }

        // Local objects: the UI thread and the worker may both be here.
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        val highlight = highlightPaint()
        val matrix = Matrix()
        val tileRegion = RectF()
        for (tile in frame.tiles) {
            val clip = Rect(tile.left, tile.top, tile.left + TILE, tile.top + TILE)
            if (!clip.intersect(pixels)) continue
            tileRegion.set(clip)
            toPage.mapRect(tileRegion)
            val inTile = near.mapNotNull { layer ->
                val local = RectF(tileRegion).apply { offset(-layer.area.left, -layer.area.top) }
                val hit = layer.items.filter { RectF.intersects(it.bounds, local) }
                val texts = layer.texts.filter { RectF.intersects(it.bounds, local) }
                if (hit.isEmpty() && texts.isEmpty()) null else Layer(layer.area, hit, texts, layer.printed)
            }
            matrix.set(frame.pageToFrame)
            matrix.postTranslate(-tile.left.toFloat(), -tile.top.toFloat())
            clip.offset(-tile.left, -tile.top)

            val behind = inTile.any { layer -> layer.printed && layer.items.any { it.data.tool.behind } }
            if (behind && tile.under == null) {
                // White all over: a repaint may reach only part of the tile, and new bitmaps are black.
                val bitmap = Bitmap.createBitmap(TILE, TILE, Bitmap.Config.RGB_565).apply { eraseColor(Color.WHITE) }
                tile.under = bitmap
                tile.underCanvas = Canvas(bitmap)
            }
            // Leaving an untouched blank tile alone spares re-uploading it.
            if (behind || !tile.underBlank) {
                paint(tile.underCanvas!!, Color.WHITE, clip, matrix, inTile) { canvas, layer ->
                    if (layer.printed) paintHighlights(canvas, layer.items, highlight)
                }
                if (behind) tile.underBlank = false
                else if (area == null) tile.underBlank = true
            }
            if (inTile.isEmpty() && tile.blank) continue
            if (inTile.isNotEmpty()) tile.blank = false
            else if (area == null) tile.blank = true
            paint(tile.canvas, Color.TRANSPARENT, clip, matrix, inTile) { canvas, layer ->
                // On paper the highlighting can simply be painted first.
                if (!layer.printed) paintHighlights(canvas, layer.items, highlight)
                paintFront(canvas, layer.texts, layer.items, ink, highlight)
            }
        }
    }

    private inline fun paint(
        canvas: Canvas, empty: Int, clip: Rect, matrix: Matrix, layers: List<Layer>, draw: (Canvas, Layer) -> Unit,
    ) {
        canvas.save()
        canvas.clipRect(clip)
        canvas.drawColor(empty, PorterDuff.Mode.SRC)
        canvas.setMatrix(matrix)
        for (layer in layers) {
            canvas.save()
            canvas.translate(layer.area.left, layer.area.top)
            canvas.clipRect(0f, 0f, layer.area.width(), layer.area.height())
            draw(canvas, layer)
            canvas.restore()
        }
        canvas.restore()
    }

    private companion object {
        const val MARGIN = 0.2f
        const val TILE = 512
    }
}
