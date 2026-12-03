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
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import app.reanotes.core.Edit
import app.reanotes.core.Page
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import app.reanotes.core.Viewport
import app.reanotes.core.cut
import app.reanotes.core.drawingOrder
import app.reanotes.core.hitBy
import java.util.TreeMap
import kotlin.math.hypot

private const val GAP = 12f // between pages, in points

/** A page in the column. [items] is null until its ink has been loaded. */
private class Sheet(val page: Page, val area: RectF) {
    var items: TreeMap<StrokeData, Item>? = null
    var loading = false
}

/**
 * The notebook's pages in one column. The pencil draws, erases or drags; fingers
 * only pan and zoom, and are ignored while the pencil is near so a resting palm
 * does nothing.
 */
@SuppressLint("ViewConstructor")
class CanvasView(
    context: Context,
    private val toolState: ToolState,
    /** A user edit that has already been applied to its page. */
    private val onEdit: (Edit) -> Unit,
) : FrameLayout(context) {
    /** The page in the middle of the view changed. */
    var onPage: (Int) -> Unit = {}
    /** The user pulled past the last page. */
    var onAddPage: () -> Unit = {}

    private val density = resources.displayMetrics.density
    private val viewport = Viewport(595f, 842f, 12 * density)
    private var sheets = listOf<Sheet>()
    /** Only ever grows, so an undone stroke can never share an id with a new one. */
    private var nextId = 1L
    private val pageToView = Matrix() // column coordinates to view
    private val viewToPage = Matrix()
    private var current = -1
    private var openAt: Long? = null
    private var waiting: Pair<Long, () -> Unit>? = null

    private val page = PageView(context)
    private val cache = StrokeCache(::layers) { page.invalidate() }
    private val wet = InProgressStrokesView(context)
    private val predictor = MotionEventPredictor.newInstance(this)

    private var penPointer = -1
    private var stroke: InProgressStrokeId? = null
    private val wetPages = HashMap<InProgressStrokeId, Long>()
    private var penSheet: Sheet? = null
    private var strokeTool = Tool.PEN
    private var response = 1
    private val erased = mutableListOf<StrokeData>()
    private val pieces = LinkedHashSet<StrokeData>()
    private var eraserShown = false
    private var pull = 0f
    /** Only a drag that starts at the end can add a page; scrolling there cannot. */
    private var mayPull = false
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
                for ((id, ink) in strokes) {
                    val pageId = wetPages.remove(id) ?: continue
                    val data = ink.toData(nextId++)
                    val sheet = sheets.firstOrNull { it.page.id == pageId }
                    val item = Item(data, ink)
                    sheet?.items?.let {
                        it[data] = item
                        changed(sheet, RectF(item.bounds))
                    }
                    onEdit(Edit(listOf(data), emptyList(), pageId))
                }
                page.invalidate()
                wet.removeFinishedStrokes(strokes.keys)
            }
        })
    }

    private fun layers() = sheets.mapNotNull { s -> s.items?.let { Layer(s.area, it.values.toList()) } }

    private fun changed(sheet: Sheet, area: RectF) {
        area.offset(sheet.area.left, sheet.area.top)
        cache.changed(area)
        page.invalidate()
    }

    /** Lays out the notebook's pages, keeping the ink already loaded. */
    fun setPages(pages: List<Page>, show: Long? = null) {
        val loaded = sheets.associateBy { it.page.id }
        val width = pages.maxOf { it.size.width }
        var y = 0f
        sheets = pages.map { p ->
            val left = (width - p.size.width) / 2
            Sheet(p, RectF(left, y, left + p.size.width, y + p.size.height)).also { sheet ->
                sheet.items = loaded[p.id]?.items
                y += p.size.height + GAP
            }
        }
        viewport.setContent(width, y - GAP)
        current = -1
        openAt = show
        if (this.width > 0) updateMatrices()
    }

    fun indexOf(pageId: Long) = sheets.indexOfFirst { it.page.id == pageId }

    val currentPage: Page? get() = sheets.getOrNull(current)?.page

    fun isLoaded(pageId: Long) = sheets.any { it.page.id == pageId && it.items != null }

    fun scrollToPage(index: Int) {
        val sheet = sheets.getOrNull(index) ?: return
        viewport.scrollTo(sheet.area.top)
        updateMatrices()
    }

    /** Scrolls only if none of the page can be seen. */
    fun reveal(pageId: Long) {
        val sheet = sheets.getOrNull(indexOf(pageId)) ?: return
        if (!RectF.intersects(visible(), sheet.area)) scrollToPage(indexOf(pageId))
    }

    /** Runs [then] once the page's ink is here. Only the latest request is kept. */
    fun whenLoaded(pageId: Long, then: () -> Unit) {
        if (isLoaded(pageId)) then() else waiting = pageId to then
    }

    private fun visible() = RectF(0f, 0f, width.toFloat(), height.toFloat()).also { viewToPage.mapRect(it) }

    /** Loads the pages in and next to the view and forgets the others. */
    private fun window() {
        if (width == 0 || sheets.isEmpty()) return
        val seen = visible()
        val first = sheets.indexOfFirst { it.area.bottom > seen.top }.coerceAtLeast(0)
        val last = sheets.indexOfLast { it.area.top < seen.bottom }.coerceAtLeast(first)
        for ((i, sheet) in sheets.withIndex()) {
            if (i < first - 1 || i > last + 1) {
                if (i < first - 2 || i > last + 2) sheet.items = null
                continue
            }
            if (sheet.items != null || sheet.loading) continue
            sheet.loading = true
            val started = SystemClock.uptimeMillis()
            Store.load(sheet.page.id) { items -> loaded(sheet.page.id, items, started) }
        }
        val middle = seen.centerY()
        val now = sheets.indexOfLast { it.area.top - GAP / 2 <= middle }.coerceAtLeast(0)
        if (now != current) {
            current = now
            // Posted: this can run during layout, when text changes would be lost.
            post { onPage(now) }
        }
    }

    private fun loaded(pageId: Long, items: List<Item>?, started: Long) {
        val sheet = sheets.firstOrNull { it.page.id == pageId } ?: return
        if (sheet.items != null) return
        if (items == null) {
            // Left marked as loading, so it is not retried on every scroll and cannot be written on.
            Toast.makeText(context, R.string.load_failed, Toast.LENGTH_LONG).show()
            return
        }
        sheet.loading = false
        val map = TreeMap<StrokeData, Item>(drawingOrder)
        items.forEach {
            map[it.data] = it
            nextId = maxOf(nextId, it.data.id + 1)
        }
        sheet.items = map
        Log.i("ReaNotes", "loaded ${items.size} strokes in ${SystemClock.uptimeMillis() - started} ms")
        cache.invalidate(pageToView)
        waiting?.takeIf { it.first == pageId }?.let {
            waiting = null
            it.second()
        }
    }

    /** Applies an undo or redo to its page, which must be loaded. */
    fun apply(edit: Edit) {
        val sheet = sheets.firstOrNull { it.page.id == edit.page } ?: return
        val items = sheet.items ?: return
        val area = RectF()
        edit.removed.forEach { data -> items.remove(data)?.let { area.union(it.bounds) } }
        edit.added.forEach { data ->
            val item = Item(data, data.toInk())
            items[data] = item
            area.union(item.bounds)
        }
        changed(sheet, area)
    }

    /** True while a stroke or erase is under way; undo must wait. */
    val busy get() = penPointer != -1

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Turning the tablet keeps the place in the notebook.
        val top = if (oldw > 0) visible().top else null
        viewport.resize(w.toFloat(), h.toFloat())
        top?.let { viewport.scrollTo(it) }
        cache.resize(w, h)
        updateMatrices()
    }

    private fun updateMatrices() {
        openAt?.let { id ->
            if (width > 0) {
                openAt = null
                sheets.getOrNull(indexOf(id))?.let { viewport.scrollTo(it.area.top) }
            }
        }
        pageToView.setScale(viewport.scale, viewport.scale)
        pageToView.postTranslate(viewport.offsetX, viewport.offsetY)
        pageToView.invert(viewToPage)
        window()
        cache.invalidate(pageToView)
        page.invalidate()
    }

    private val atEnd get() = viewport.offsetY + viewport.pageHeight * viewport.scale <= height - 11 * density

    /** Pans, collecting any pull past the end of the last page. */
    private fun pan(x: Float, y: Float, factor: Float, dx: Float, dy: Float) {
        val before = viewport.offsetY
        viewport.transform(x, y, factor, dx, dy)
        if (factor == 1f) {
            val unused = dy - (viewport.offsetY - before)
            pull = if (pull > 0 && dy > 0) maxOf(0f, pull - dy)
            else if (mayPull && atEnd && unused < 0) pull - unused else pull
        }
        updateMatrices()
    }

    private fun released() {
        val add = pull > PULL_DP * density
        pull = 0f
        page.invalidate()
        if (add) onAddPage()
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
        predictor.record(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            // A new gesture: anything left over from a lost lift is abandoned.
            endPen(event, cancelled = true)
            palmLock = false
            fingers = 0
            mayPull = atEnd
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
        if (action == MotionEvent.ACTION_CANCEL) pull = 0f
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) released()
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
        val at = floatArrayOf(event.getX(index), event.getY(index)).also { viewToPage.mapPoints(it) }
        penSheet = sheets.firstOrNull { it.area.contains(at[0], at[1]) }
        // Nothing may be written beside a page, or on one whose ink is not here yet.
        if (strokeTool != Tool.HAND && penSheet?.items == null) return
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
                val sheet = penSheet ?: return
                val toSheet = Matrix(viewToPage).apply { postTranslate(-sheet.area.left, -sheet.area.top) }
                shaped(event) { real ->
                    stroke = wet.startStroke(real, penPointer, toolState.brush(), toSheet, Matrix())
                        .also { wetPages[it] = sheet.page.id }
                }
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
            pan(0f, 0f, 1f, event.getX(index) - panX, event.getY(index) - panY)
            panX = event.getX(index)
            panY = event.getY(index)
        } else if (strokeTool == Tool.ERASER && eraserShown) {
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
            if (cancelled) {
                wetPages.remove(id)
                wet.cancelStroke(id, event)
            } else shaped(event) { wet.finishStroke(it, penPointer, id) }
        } else if (erased.isNotEmpty()) {
            // The whole sweep is saved and undone as one edit.
            penSheet?.let { onEdit(Edit(pieces.toList(), erased.toList(), it.page.id)) }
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
        val sheet = penSheet ?: return
        val items = sheet.items ?: return
        val p = floatArrayOf(eraseX, eraseY, x, y)
        viewToPage.mapPoints(p)
        for (i in p.indices) p[i] -= if (i % 2 == 0) sheet.area.left else sheet.area.top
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
        changed(sheet, area)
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
            pan(x, y, factor, x - focusX, y - focusY)
        }
        fingers = n
        focusX = x
        focusY = y
        spread = s
    }

    /** Scrolls with a mouse wheel. */
    fun scrollPage(dy: Float) {
        pan(0f, 0f, 1f, 0f, dy * 48 * density)
        pull = 0f
    }

    private inner class PageView(context: Context) : View(context) {
        private val paper = PaperDrawing()
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = density
            color = Color.rgb(0x50, 0x5A, 0x63)
        }
        private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 14 * density
            color = Color.rgb(0x50, 0x5A, 0x63)
        }
        private val clip = RectF()

        override fun onDraw(canvas: Canvas) {
            val seen = visible()
            for (sheet in sheets) {
                if (!RectF.intersects(seen, sheet.area)) continue
                canvas.save()
                canvas.concat(pageToView)
                canvas.translate(sheet.area.left, sheet.area.top)
                canvas.clipRect(0f, 0f, sheet.area.width(), sheet.area.height())
                paper.draw(canvas, sheet.page)
                canvas.restore()
            }
            canvas.save()
            clip.set(0f, 0f, viewport.pageWidth, viewport.pageHeight)
            pageToView.mapRect(clip)
            canvas.clipRect(clip)
            cache.draw(canvas, pageToView)
            canvas.restore()
            if (pull > 0) {
                val text = if (pull > PULL_DP * density) R.string.release_to_add else R.string.pull_to_add
                canvas.drawText(context.getString(text), width / 2f, height - 24 * density, hint)
            }
            if (eraserShown) canvas.drawCircle(eraseX, eraseY, toolState.eraserRadius * density, ring)
        }
    }

    private companion object {
        const val PULL_DP = 96
    }
}
