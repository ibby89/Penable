/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.view.ViewConfiguration
import app.reanotes.core.Edit
import app.reanotes.core.STRIDE
import app.reanotes.core.Shape
import app.reanotes.core.ShapeKind
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import app.reanotes.core.arrow
import app.reanotes.core.ellipse
import app.reanotes.core.line
import app.reanotes.core.recognise
import app.reanotes.core.rectangle
import app.reanotes.core.triangle
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private const val HOLD_MS = 500L
private const val RESAMPLE = 3f // points between a highlighter shape's samples
private const val FILL_ALPHA = 0x40

/** A line of x,y pairs as samples with no pressure or tilt of their own. */
private fun samples(line: FloatArray, spacing: Float): FloatArray {
    val out = ArrayList<Float>()
    fun add(x: Float, y: Float) {
        for (v in floatArrayOf(x, y, (out.size / STRIDE).toFloat(), -1f, -1f, -1f)) out.add(v)
    }
    add(line[0], line[1])
    for (i in 2 until line.size step 2) {
        val dx = line[i] - line[i - 2]
        val dy = line[i + 1] - line[i - 1]
        val steps = if (spacing <= 0) 1 else ceil(hypot(dx, dy) / spacing).toInt().coerceAtLeast(1)
        for (k in 1..steps) add(line[i - 2] + dx * k / steps, line[i - 1] + dy * k / steps)
    }
    return out.toFloatArray()
}

/**
 * Making neat shapes: by drawing one and holding still, or by dragging with the
 * shape tool. Nothing is stored until the pencil lifts.
 */
class ShapeDraw(private val canvas: CanvasView, private val tool: ToolState) {
    private val settings = Settings(canvas.context)
    private val slop = ViewConfiguration.get(canvas.context).scaledTouchSlop / 2f

    private var sheet: Sheet? = null
    /** The freehand line so far, in page coordinates. */
    private val drawn = ArrayList<Float>()
    private var held: Shape? = null
    /** The shape as it will be, after any dragging. */
    private var shape: Shape? = null
    private var restX = 0f
    private var restY = 0f
    /** Page coordinates: where a dragged shape starts, or the pencil was when it snapped. */
    private var fromX = 0f
    private var fromY = 0f
    private var withTool = false
    private var highlighting = false
    /** The wet ink must go: a shape has taken its place. */
    var onSnap: () -> Unit = {}

    /** A shape is on screen in place of ink. */
    val showing get() = held != null || (withTool && sheet != null)

    private val hold = Runnable {
        val shape = recognise(drawn.toFloatArray()) ?: return@Runnable
        held = shape
        this.shape = shape
        fromX = drawn[drawn.size - 2]
        fromY = drawn[drawn.size - 1]
        onSnap()
        canvas.redraw()
    }

    private fun page(sheet: Sheet, x: Float, y: Float): FloatArray {
        val p = floatArrayOf(x, y).also { canvas.viewToPage.mapPoints(it) }
        p[0] -= sheet.area.left
        p[1] -= sheet.area.top
        return p
    }

    /** The pencil is down. [dragging] means the shape tool, not drawing freehand. */
    fun start(on: Sheet, x: Float, y: Float, dragging: Boolean, highlighter: Boolean) {
        reset()
        sheet = on
        withTool = dragging
        highlighting = highlighter
        val p = page(on, x, y)
        fromX = p[0]
        fromY = p[1]
        drawn.add(p[0])
        drawn.add(p[1])
        restX = x
        restY = y
    }

    fun move(x: Float, y: Float) {
        val on = sheet ?: return
        val p = page(on, x, y)
        if (withTool) {
            shape = dragged(p[0], p[1])
            canvas.redraw()
            return
        }
        val snapped = held
        if (snapped != null) {
            shape = adjusted(snapped, p[0], p[1])
            canvas.redraw()
            return
        }
        drawn.add(p[0])
        drawn.add(p[1])
        // Each real movement starts the wait again.
        if (hypot(x - restX, y - restY) > slop) {
            restX = x
            restY = y
            canvas.removeCallbacks(hold)
            if (settings.holdForShapes) canvas.postDelayed(hold, HOLD_MS)
        }
    }

    private fun dragged(x: Float, y: Float): Shape? {
        if (hypot(x - fromX, y - fromY) < 3f) return null
        val l = min(fromX, x)
        val t = min(fromY, y)
        val r = max(fromX, x)
        val b = max(fromY, y)
        return when (tool.shape) {
            ShapeKind.LINE -> line(fromX, fromY, x, y)
            ShapeKind.ARROW -> arrow(fromX, fromY, x, y)
            ShapeKind.RECTANGLE -> rectangle(l, t, r, b)
            ShapeKind.ELLIPSE -> ellipse(l, t, r, b)
            ShapeKind.TRIANGLE -> triangle(l, t, r, b)
        }
    }

    /** After snapping, moving the pencil stretches and turns the shape before it is put down. */
    private fun adjusted(snapped: Shape, x: Float, y: Float): Shape {
        val l = snapped.line
        if (snapped.kind == ShapeKind.LINE) return line(l[0], l[1], l[2] + x - fromX, l[3] + y - fromY)
        if (snapped.kind == ShapeKind.ARROW) return arrow(l[0], l[1], l[2] + x - fromX, l[3] + y - fromY)
        // About the middle: how much further out and round the pencil has gone.
        var cx = 0f
        var cy = 0f
        for (i in 0 until l.size - 2 step 2) {
            cx += l[i]
            cy += l[i + 1]
        }
        cx /= l.size / 2 - 1
        cy /= l.size / 2 - 1
        val before = hypot(fromX - cx, fromY - cy)
        if (before < 1f) return snapped
        val s = (hypot(x - cx, y - cy) / before).coerceIn(0.2f, 5f)
        val turn = atan2(y - cy, x - cx) - atan2(fromY - cy, fromX - cx)
        val m = Matrix().apply {
            setScale(s, s, cx, cy)
            postRotate(Math.toDegrees(turn.toDouble()).toFloat(), cx, cy)
        }
        return Shape(snapped.kind, l.copyOf().also { m.mapPoints(it) })
    }

    private fun strokes(shape: Shape): List<StrokeData> {
        if (highlighting && !withTool) {
            return listOf(StrokeData(canvas.newId(), Tool.HIGHLIGHTER, tool.color, tool.size, samples(shape.line, RESAMPLE)))
        }
        val out = ArrayList<StrokeData>()
        val closed = shape.kind != ShapeKind.LINE && shape.kind != ShapeKind.ARROW
        // The fill first, so that it lies under its outline.
        if (withTool && tool.shapeFill && closed) {
            val color = (tool.color and 0xFFFFFF) or (FILL_ALPHA shl 24)
            out += StrokeData(canvas.newId(), Tool.SHAPE_FILL, color, 0f, samples(shape.line, 0f))
        }
        val kind = if (withTool && tool.shapeDashed) Tool.SHAPE_DASHED else Tool.SHAPE
        out += StrokeData(canvas.newId(), kind, tool.color, tool.size, samples(shape.line, 0f))
        return out
    }

    /** The pencil lifted. Returns true if a shape was put down (or there was nothing else to do). */
    fun end(cancelled: Boolean): Boolean {
        canvas.removeCallbacks(hold)
        val on = sheet
        val made = shape
        val handled = showing
        if (!cancelled && on != null && made != null && on.items != null) {
            val edit = Edit(strokes(made), emptyList(), on.page.id)
            canvas.apply(edit)
            canvas.edited(edit)
        }
        reset()
        if (handled) canvas.redraw()
        return handled
    }

    private fun reset() {
        canvas.removeCallbacks(hold)
        sheet = null
        held = null
        shape = null
        withTool = false
        drawn.clear()
    }

    private val preview = Paint(Paint.ANTI_ALIAS_FLAG)

    fun draw(c: Canvas) {
        val on = sheet ?: return
        val made = shape ?: return
        c.save()
        c.concat(canvas.pageToView)
        c.translate(on.area.left, on.area.top)
        // Ids are not used up by a preview.
        val color = tool.color
        preview.style = Paint.Style.STROKE
        preview.strokeCap = Paint.Cap.ROUND
        preview.strokeJoin = Paint.Join.ROUND
        preview.color = color
        preview.strokeWidth = tool.size
        preview.pathEffect = if (withTool && tool.shapeDashed) dashes(tool.size) else null
        val path = polyline(made.line)
        if (withTool && tool.shapeFill && made.kind != ShapeKind.LINE && made.kind != ShapeKind.ARROW) {
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = (color and 0xFFFFFF) or (FILL_ALPHA shl 24) }
            c.drawPath(path, fill)
        }
        c.drawPath(path, preview)
        c.restore()
    }
}
