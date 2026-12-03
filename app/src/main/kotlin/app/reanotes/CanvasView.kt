/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import app.reanotes.core.Edit
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import app.reanotes.core.Viewport
import app.reanotes.core.cut
import app.reanotes.core.drawingOrder
import app.reanotes.core.hitBy
import java.util.TreeMap
import kotlin.math.hypot

private const val PAGE_WIDTH = 595f // A4 in PDF points
private const val PAGE_HEIGHT = 842f
private const val RULE_SPACING = 24f

/**
 * The page. The pencil draws, erases or drags; fingers only pan and zoom, and are
 * ignored while the pencil is near so a resting palm does nothing.
 */
@SuppressLint("ViewConstructor")
class CanvasView(
    context: Context,
    private val toolState: ToolState,
    /** A user edit that has already been applied to the page. */
    private val onEdit: (Edit) -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val viewport = Viewport(PAGE_WIDTH, PAGE_HEIGHT, 12 * density)
    private val items = TreeMap<StrokeData, Item>(drawingOrder)
    private var nextId = 1L
    private val pageToView = Matrix()
    private val viewToPage = Matrix()

    private val page = PageView(context)
    private val cache = StrokeCache({ items.values.toList() }) { page.invalidate() }
    private val wet = InProgressStrokesView(context)
    private val predictor = MotionEventPredictor.newInstance(this)

    /** False until the note has loaded, so nothing is drawn into an unknown page. */
    var ready = false

    private var penPointer = -1
    private var stroke: InProgressStrokeId? = null
    private var strokeTool = Tool.PEN
    private var response = 1
    private val erased = mutableListOf<StrokeData>()
    private val pieces = LinkedHashSet<StrokeData>()
    private var eraserShown = false
    private var panX = 0f
    private var panY = 0f
    private var eraseX = 0f
    private var eraseY = 0f
    private var penNear = false
    private var palmLock = false
    private var fingers = 0
    private var focusX = 0f
    private var focusY = 0f
    private var spread = 0f

    init {
        setBackgroundColor(Color.rgb(0xE4, 0xE7, 0xEA))
        addView(page)
        addView(wet)
        wet.eagerInit()
        wet.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                val added = strokes.values.map { ink ->
                    val item = Item(ink.toData(nextId++), ink)
                    items[item.data] = item
                    cache.changed(item.bounds)
                    item.data
                }
                page.invalidate()
                wet.removeFinishedStrokes(strokes.keys)
                onEdit(Edit(added, emptyList()))
            }
        })
    }

    /** [loaded] is built off the UI thread: shaping thousands of strokes takes a while. */
    fun show(loaded: List<Item>) {
        items.clear()
        loaded.forEach { items[it.data] = it }
        nextId = (loaded.maxOfOrNull { it.data.id } ?: 0) + 1
        ready = true
        cache.invalidate(pageToView)
    }

    /** Applies an undo or redo. */
    fun apply(edit: Edit) {
        val area = RectF()
        edit.removed.forEach { data -> items.remove(data)?.let { area.union(it.bounds) } }
        edit.added.forEach { data ->
            val item = Item(data, data.toInk())
            items[data] = item
            area.union(item.bounds)
        }
        cache.changed(area)
        page.invalidate()
    }

    /** True while a stroke or erase is under way; undo must wait. */
    val busy get() = penPointer != -1

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        viewport.resize(w.toFloat(), h.toFloat())
        cache.resize(w, h)
        updateMatrices()
    }

    private fun updateMatrices() {
        pageToView.setScale(viewport.scale, viewport.scale)
        pageToView.postTranslate(viewport.offsetX, viewport.offsetY)
        pageToView.invert(viewToPage)
        cache.invalidate(pageToView)
        page.invalidate()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    override fun onInterceptHoverEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) {
            penNear = event.actionMasked != MotionEvent.ACTION_HOVER_EXIT
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready) return true
        predictor.record(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            // A new gesture: anything left over from a lost lift is abandoned.
            endPen(event, cancelled = true)
            palmLock = false
            fingers = 0
        }
        val index = event.actionIndex
        val type = event.getToolType(index)
        val isPen = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                if (isPen && penPointer == -1) startPen(event, index)
            MotionEvent.ACTION_MOVE -> if (penPointer != -1) movePen(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL ->
                if (penPointer != -1 &&
                    (action == MotionEvent.ACTION_CANCEL || event.getPointerId(index) == penPointer)
                ) {
                    val cancelled = action == MotionEvent.ACTION_CANCEL ||
                        event.flags and MotionEvent.FLAG_CANCELED != 0
                    endPen(event, cancelled)
                }
        }
        if (penPointer == -1 && !penNear && !palmLock) moveFingers(event) else fingers = 0
        return true
    }

    /** Passes the event on with the chosen pressure response applied. */
    private inline fun shaped(event: MotionEvent, use: (MotionEvent) -> Unit) {
        if (response == 1) return use(event)
        val copy = event.withPressureResponse(response)
        use(copy)
        copy.recycle()
    }

    private fun startPen(event: MotionEvent, index: Int) {
        requestUnbufferedDispatch(event)
        penPointer = event.getPointerId(index)
        palmLock = true // fingers already down are probably the writing hand
        val erasing = event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER ||
            event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        strokeTool = if (erasing) Tool.ERASER else toolState.tool
        when (strokeTool) {
            Tool.ERASER -> {
                eraseX = event.getX(index)
                eraseY = event.getY(index)
                eraserShown = true
                erase(eraseX, eraseY)
                page.invalidate()
            }
            Tool.HAND -> {
                panX = event.getX(index)
                panY = event.getY(index)
            }
            else -> {
                response = if (strokeTool == Tool.PEN) toolState.pressureResponse else 1
                shaped(event) { stroke = wet.startStroke(it, penPointer, toolState.brush(), viewToPage, Matrix()) }
            }
        }
    }

    private fun movePen(event: MotionEvent) {
        val index = event.findPointerIndex(penPointer)
        if (index < 0) return
        val id = stroke
        if (id != null) {
            val predicted = predictor.predict()
            shaped(event) { real ->
                if (predicted == null) wet.addToStroke(real, penPointer, id, null)
                else shaped(predicted) { wet.addToStroke(real, penPointer, id, it) }
            }
            predicted?.recycle()
        } else if (strokeTool == Tool.HAND) {
            viewport.transform(0f, 0f, 1f, event.getX(index) - panX, event.getY(index) - panY)
            panX = event.getX(index)
            panY = event.getY(index)
            updateMatrices()
        } else if (strokeTool == Tool.ERASER) {
            for (h in 0 until event.historySize) {
                erase(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
            }
            erase(event.getX(index), event.getY(index))
            page.invalidate()
        }
    }

    private fun endPen(event: MotionEvent, cancelled: Boolean) {
        if (penPointer == -1) return
        val id = stroke
        if (id != null) {
            if (cancelled) wet.cancelStroke(id, event) else shaped(event) { wet.finishStroke(it, penPointer, id) }
        } else if (erased.isNotEmpty()) {
            // The whole sweep is saved and undone as one edit.
            onEdit(Edit(pieces.toList(), erased.toList()))
            erased.clear()
            pieces.clear()
        }
        if (eraserShown) {
            eraserShown = false
            page.invalidate()
        }
        stroke = null
        penPointer = -1
    }

    private fun erase(x: Float, y: Float) {
        val p = floatArrayOf(eraseX, eraseY, x, y)
        viewToPage.mapPoints(p)
        eraseX = x
        eraseY = y
        val radius = toolState.eraserRadius * density / viewport.scale
        // Each hit stroke, with what is left of it.
        val hits = items.keys.mapNotNull { data ->
            if (toolState.rubber) data.cut(p[0], p[1], p[2], p[3], radius)?.let { data to it }
            else if (data.hitBy(p[0], p[1], p[2], p[3], radius)) data to emptyList() else null
        }
        if (hits.isEmpty()) return
        val area = RectF()
        for ((data, remaining) in hits) {
            items.remove(data)?.let { area.union(it.bounds) }
            // A piece made earlier in this sweep never existed as far as undo is concerned.
            if (!pieces.remove(data)) erased += data
            for (samples in remaining) {
                val piece = StrokeData(nextId++, data.tool, data.color, data.size, samples, data.order)
                val item = Item(piece, piece.toInk())
                items[piece] = item
                pieces += piece
                area.union(item.bounds)
            }
        }
        cache.changed(area)
    }

    private fun moveFingers(event: MotionEvent) {
        val action = event.actionMasked
        val lifting = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        var n = 0
        var x = 0f
        var y = 0f
        for (i in 0 until event.pointerCount) {
            if (i == lifting || event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue
            n++
            x += event.getX(i)
            y += event.getY(i)
        }
        if (n == 0 || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            fingers = 0
            return
        }
        x /= n
        y /= n
        var s = 0f
        for (i in 0 until event.pointerCount) {
            if (i == lifting || event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue
            s += hypot(event.getX(i) - x, event.getY(i) - y)
        }
        s /= n
        // Only move when the same number of fingers was down last time.
        if (n == fingers && action == MotionEvent.ACTION_MOVE) {
            val factor = if (n > 1 && spread > 0 && s > 0) s / spread else 1f
            viewport.transform(x, y, factor, x - focusX, y - focusY)
            updateMatrices()
        }
        fingers = n
        focusX = x
        focusY = y
        spread = s
    }

    /** Scrolls with a mouse wheel. */
    fun scrollPage(dy: Float) {
        viewport.transform(0f, 0f, 1f, 0f, dy * 48 * density)
        updateMatrices()
    }

    private inner class PageView(context: Context) : View(context) {
        private val paper = Paint().apply { color = Color.WHITE }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = density
            color = Color.rgb(0x50, 0x5A, 0x63)
        }
        private val rule = Paint().apply { color = Color.rgb(0xDC, 0xE3, 0xEA) }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.concat(pageToView)
            canvas.drawRect(0f, 0f, PAGE_WIDTH, PAGE_HEIGHT, paper)
            var y = RULE_SPACING * 3
            while (y < PAGE_HEIGHT - RULE_SPACING) {
                canvas.drawRect(0f, y, PAGE_WIDTH, y + 0.6f, rule)
                y += RULE_SPACING
            }
            canvas.restore()
            canvas.save()
            canvas.clipRect(viewport.offsetX, viewport.offsetY,
                viewport.offsetX + PAGE_WIDTH * viewport.scale, viewport.offsetY + PAGE_HEIGHT * viewport.scale)
            cache.draw(canvas, pageToView)
            canvas.restore()
            if (eraserShown) canvas.drawCircle(eraseX, eraseY, toolState.eraserRadius * density, ring)
        }
    }
}
