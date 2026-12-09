/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import kotlin.math.abs
import app.penable.core.PalmGuard
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import android.view.VelocityTracker
import android.view.WindowInsets
import android.os.Build
import android.widget.FrameLayout
import android.widget.Toast
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import app.penable.core.Edit
import app.penable.core.Page
import app.penable.core.Picture
import app.penable.core.TextBox
import app.penable.core.textOrder
import app.penable.core.StrokeData
import app.penable.core.Tool
import app.penable.core.Viewport
import app.penable.core.cut
import app.penable.core.drawingOrder
import app.penable.core.hitBy
import app.penable.core.isScribble
import app.penable.core.subdivided
import java.util.TreeMap
import kotlin.math.hypot

private const val FAR = 1_000_000
/** How far a finger must drag to scroll soon after writing. */
private const val SCROLL_DP = 45
/** How far above the pencil's tip the writing hand's area begins. */
private const val HAND_ABOVE_DP = 70
/** How much two fingers must spread or close, and for how long, to be surely a pinch. */
private const val PINCH_DP = 45
private const val PINCH_MS = 150L
private const val GAP = 12f // between pages, in points

/** A page in the column. [items] is null until its ink has been loaded. */
class Sheet(val page: Page, val area: RectF) {
    var items: TreeMap<StrokeData, Item>? = null
    /** Filled together with [items]. */
    var texts = TreeMap<TextBox, TextItem>(textOrder)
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
    var sheets = listOf<Sheet>()
        private set
    /** Only ever grows, so an undone stroke can never share an id with a new one. */
    private var nextId = 1L
    val pageToView = Matrix() // column coordinates to view
    val viewToPage = Matrix()
    val scale get() = viewport.scale
    private var current = -1
    private var openAt: Long? = null
    private var waiting: Pair<Long, () -> Unit>? = null

    private val page = PageView(context)
    private val pdf = PdfLayer { page.invalidate() }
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
    // Palm rejection by timing and number of contacts.
    private class Before(val scale: Float, val x: Float, val y: Float, val selected: Boolean, val typing: Boolean)
    private val guard = PalmGuard<Before>()
    init { Trace.start(context) }
    private var before: Before? = null
    /** The finger gesture began soon after writing. */
    private var doubtful = false
    /** Three or more contacts: a hand, until all of them lift. */
    private var palm = false
    private var contacts = 0
    /** A doubtful gesture has been dragged far enough to scroll. */
    private var unlocked = false
    private var dragged = false
    /** Two fingers have clearly spread or closed. */
    private var pinched = false
    private var pinchFrom = 0f
    private var doubleTapped = false
    /** The finger gesture began where the writing hand rests: no taps, and a real drag to scroll. */
    private var underHand = false
    /** A second finger has been down, so the one left behind must not throw the page. */
    private var noFling = false
    /** Where the pencil was last. */
    private var penX = 0f
    private var penY = 0f
    private var fingers = 0
    private var focusX = 0f
    private var focusY = 0f
    private var spread = 0f
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var keyboard = 0
    /** The gesture in progress is being used on text boxes. */
    private var textPointer = false
    private var toEditor = false
    private val access by lazy { CanvasAccess(this) }

    override fun getAccessibilityNodeProvider() = access

    override fun dispatchHoverEvent(event: MotionEvent) =
        (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && access.hover(event)) || super.dispatchHoverEvent(event)

    /** A screen reader chose something: edit a typed box, or select the object. */
    fun activate(item: Reachable, edit: Boolean) {
        text.finish()
        val box = item.box
        if (edit && box != null && box.box.picture == null) {
            lasso.clear()
            text.edit(item.sheet, box)
        } else lasso.select(item.sheet, item.key)
    }

    fun remove(item: Reachable) {
        text.finish()
        lasso.select(item.sheet, item.key)
        lasso.delete()
        access.changed()
    }

    private val doubleTap by lazy { DoubleTap(context) }
    /** Closer together than a finger's, so that dots in writing are not taken for it. */
    private val penDoubleTap by lazy {
        DoubleTap(context, MotionEvent.TOOL_TYPE_STYLUS, (24 * resources.displayMetrics.density).toInt())
    }
    /** The last mark that was no more than a tap of the pencil, and its page. */
    private var dot: Pair<Long, StrokeData>? = null
    /** A dot was removed as part of a double tap: undo should not know of it. */
    var onDiscard: (Edit) -> Unit = {}
    /** A finger that may turn out to be a tap. */
    private var tapping = false
    private var tapX = 0f
    private var tapY = 0f
    private var penDownX = 0f
    private var penDownY = 0f
    val text: TextTool
    private val selection: PdfSelect
    private val lasso: Lasso
    private val shapes: ShapeDraw
    private val settings = Settings(context)
    /** Where the nib is about to touch, and how wide it will be. */
    private val nib = View(context).apply {
        visibility = View.GONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    /** The gesture in progress belongs to the lasso. */
    private var lassoPointer = false
    private var fingerOnLasso = false
    /** Rectangles to point out on pages, for search; [found] is the one being looked at. */
    private var finds = mapOf<Long, List<RectF>>()
    private var found: Pair<Long, RectF>? = null
    /** A long press under way with the hand tool, and where it began. */
    private var pressX = 0f
    private var pressY = 0f
    private var pressed = false
    private val longPress = Runnable {
        pressed = true
        selection.press(pressX, pressY)
    }

    init {
        setBackgroundColor(if (dark) 0xFF0E0E10.toInt() else 0xFFEDEDEF.toInt())
        addView(page)
        addView(wet)
        addView(nib, LayoutParams(0, 0))
        text = TextTool(this)
        selection = PdfSelect(this)
        lasso = Lasso(this, toolState)
        shapes = ShapeDraw(this, toolState)
        lasso.onEditText = { sheet, item -> text.edit(sheet, item) }
        lasso.onStyle = { text.onStyle(it) }
        text.selectAt = { x, y -> lasso.pickAt(x, y) }
        text.selected = { lasso.box }
        text.restyleSelected = lasso::restyle
        text.deselect = {
            val had = lasso.active
            lasso.clear()
            had
        }
        shapes.onSnap = {
            stroke?.let {
                wetPages.remove(it)
                wet.cancelStroke(it)
            }
            stroke = null
        }
        wet.eagerInit()
        wet.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                for ((id, ink) in strokes) {
                    val pageId = wetPages.remove(id) ?: continue
                    val data = ink.toData(nextId++)
                    val sheet = sheets.firstOrNull { it.page.id == pageId }
                    if (sheet != null && scratchedOut(sheet, data)) continue
                    val item = Item(data, ink)
                    sheet?.items?.let {
                        it[data] = item
                        changed(sheet, RectF(item.bounds))
                    }
                    onEdit(Edit(listOf(data), emptyList(), pageId))
                    if (maxOf(data.right - data.left, data.bottom - data.top) - 2 * data.size < 4f) dot = pageId to data
                }
                page.invalidate()
                wet.removeFinishedStrokes(strokes.keys)
            }
        })
    }

    /** Scratching back and forth over ink erases it, if that is switched on. */
    private fun scratchedOut(sheet: Sheet, scribble: StrokeData): Boolean {
        if (scribble.tool != Tool.PEN || !settings.scribbleErases) return false
        val items = sheet.items ?: return false
        val line = FloatArray(scribble.count * 2) { if (it % 2 == 0) scribble.x(it / 2) else scribble.y(it / 2) }
        // In short steps, so that each pass over a line is counted once however fast it was.
        val steps = subdivided(line, 2f)
        // Judged on the short steps too: a quick stroke may arrive with very few points.
        if (!isScribble(steps)) return false
        var crossings = 0
        val under = items.keys.filter { data ->
            var on = false
            var times = 0
            for (i in 2 until steps.size step 2) {
                val hit = !data.tool.isMark &&
                    data.hitBy(steps[i - 2], steps[i - 1], steps[i], steps[i + 1], 0.5f)
                if (hit && !on) times++
                on = hit
            }
            crossings += times
            times > 0
        }
        // Over nothing, or barely touching, it is just ink.
        // Scratching along a line barely crosses it, but covers most of it.
        if (under.isEmpty() || (crossings < 3 && under.none { covers(scribble, it) })) return false
        val edit = Edit(emptyList(), under, sheet.page.id)
        apply(edit)
        onEdit(edit)
        return true
    }

    /** Does most of [data] lie within the box the scribble fills? */
    private fun covers(scribble: StrokeData, data: StrokeData): Boolean {
        val box = RectF(scribble.left - 3, scribble.top - 3, scribble.right + 3, scribble.bottom + 3)
        val line = subdivided(FloatArray(data.count * 2) { if (it % 2 == 0) data.x(it / 2) else data.y(it / 2) }, 2f)
        val within = (0 until line.size step 2).count { box.contains(line[it], line[it + 1]) }
        return within * 2 >= line.size / 2
    }

    private fun layers() = sheets.mapNotNull { s ->
        s.items?.let { Layer(s.area, it.values.toList(), s.texts.values.toList(), s.page.pdf != null) }
    }

    fun newId() = nextId++

    /** A change made to a page's text boxes. */
    fun edited(edit: Edit) = onEdit(edit)

    fun redraw() = page.invalidate()

    fun changed(sheet: Sheet, area: RectF) {
        area.offset(sheet.area.left, sheet.area.top)
        cache.changed(area)
        page.invalidate()
    }

    /** Lays out the notebook's pages, keeping the ink already loaded. */
    fun setPages(pages: List<Page>, show: Long? = null) {
        text.finish()
        selection.clear()
        lasso.clear()
        val loaded = sheets.associateBy { it.page.id }
        val width = pages.maxOf { it.width }
        var y = 0f
        sheets = pages.map { p ->
            val left = (width - p.width) / 2
            Sheet(p, RectF(left, y, left + p.width, y + p.height)).also { sheet ->
                loaded[p.id]?.let {
                    sheet.items = it.items
                    sheet.texts = it.texts
                }
                y += p.height + GAP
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
                if ((i < first - 2 || i > last + 2) && sheet.page.id != text.editingPage) {
                    sheet.items = null
                    sheet.texts.clear()
                }
                continue
            }
            if (sheet.items != null || sheet.loading) continue
            sheet.loading = true
            val started = SystemClock.uptimeMillis()
            Store.load(sheet.page.id) { items -> loaded(sheet.page.id, items, started) }
        }
        pdf.keep(
            sheets.subList(maxOf(0, first - 1), minOf(sheets.size, last + 2)).mapNotNullTo(HashSet()) { it.page.pdf },
            (viewport.pageWidth * minOf(viewport.scale, width / viewport.pageWidth)).toInt(),
        )
        pdf.sharpen(
            sheets.subList(first, last + 1).mapNotNull { sheet ->
                val ref = sheet.page.pdf ?: return@mapNotNull null
                val part = RectF(seen)
                if (!part.intersect(sheet.area)) return@mapNotNull null
                part.offset(-sheet.area.left, -sheet.area.top)
                ref to part
            },
            viewport.scale,
        )
        val middle = seen.centerY()
        val now = sheets.indexOfLast { it.area.top - GAP / 2 <= middle }.coerceAtLeast(0)
        if (now != current) {
            current = now
            // Posted: this can run during layout, when text changes would be lost.
            post { onPage(now) }
        }
    }

    private fun loaded(pageId: Long, content: PageItems?, started: Long) {
        val sheet = sheets.firstOrNull { it.page.id == pageId } ?: return
        if (sheet.items != null) return
        if (content == null) {
            // Left marked as loading, so it is not retried on every scroll and cannot be written on.
            Toast.makeText(context, R.string.load_failed, Toast.LENGTH_LONG).show()
            return
        }
        sheet.loading = false
        val map = TreeMap<StrokeData, Item>(drawingOrder)
        content.strokes.forEach {
            map[it.data] = it
            nextId = maxOf(nextId, it.data.id + 1)
        }
        content.texts.forEach {
            sheet.texts[it.box] = it
            nextId = maxOf(nextId, it.box.id + 1)
        }
        sheet.items = map
        Log.i("Penable", "loaded ${content.texts.size} text boxes and ${content.strokes.size} strokes in ${SystemClock.uptimeMillis() - started} ms")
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
            val item = data.toItem()
            items[data] = item
            area.union(item.bounds)
        }
        edit.removedText.forEach { box -> sheet.texts.remove(box)?.let { area.union(it.bounds) } }
        edit.addedText.forEach { box ->
            val item = TextItem(box)
            sheet.texts[box] = item
            area.union(item.bounds)
        }
        changed(sheet, area)
    }

    /** Takes everything off the page being read, as one edit that undo brings back. False if nothing was there. */
    fun clearPage(): Boolean {
        val sheet = sheets.getOrNull(current) ?: return false
        val items = sheet.items ?: return false
        if (items.isEmpty() && sheet.texts.isEmpty()) return false
        val edit = Edit(emptyList(), items.keys.toList(), sheet.page.id, emptyList(), sheet.texts.keys.toList())
        apply(edit)
        edited(edit)
        return true
    }

    /** True while a stroke or erase is under way; undo must wait. */
    val busy get() = penPointer != -1 || lasso.busy

    var onPasteImage: (Uri, PointF) -> Unit
        get() = lasso.onPasteImage
        set(value) { lasso.onPasteImage = value }

    /** Where a picture would go: [at] in the view, or the middle of what can be seen. */
    private fun target(at: PointF?): Pair<Sheet, PointF>? {
        val p = floatArrayOf(at?.x ?: (width / 2f), at?.y ?: (height / 2f)).also { viewToPage.mapPoints(it) }
        val sheet = sheets.firstOrNull { it.area.contains(p[0], p[1]) && it.items != null }
            ?: sheets.getOrNull(current)?.takeIf { it.items != null } ?: return null
        return sheet to PointF(
            (p[0] - sheet.area.left).coerceIn(0f, sheet.area.width()),
            (p[1] - sheet.area.top).coerceIn(0f, sheet.area.height()),
        )
    }

    /** How wide a new picture starts, in points. */
    fun pictureWidth() = viewport.pageWidth * 0.6f

    /** Puts [picture] on the page and selects it. */
    fun insertPicture(picture: Picture, at: PointF? = null) {
        val (sheet, middle) = target(at) ?: return
        text.finish()
        // Narrower for a tall one, so that all of it is on the page.
        val width = minOf(pictureWidth(), sheet.area.width(), sheet.area.height() * 0.8f / picture.shape)
        val height = width * picture.shape
        val id = newId()
        val box = TextBox(
            id, id,
            (middle.x - width / 2).coerceIn(0f, maxOf(0f, sheet.area.width() - width)),
            (middle.y - height / 2).coerceIn(0f, maxOf(0f, sheet.area.height() - height)),
            width, "", picture = picture,
        )
        val edit = Edit(emptyList(), emptyList(), sheet.page.id, listOf(box))
        apply(edit)
        onEdit(edit)
        lasso.select(sheet, id)
    }

    /** Puts away anything selected: the tool changed, or history is about to. */
    fun deselect() = lasso.clear()

    val selected get() = lasso.active

    fun deleteSelected() = lasso.delete()

    fun turnPage(by: Int) = scrollPage(-by * 8f)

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
        text.layout()
        selection.layout()
        lasso.layout()
        access.changed()
        page.invalidate()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        keyboard = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
        showCaret()
        return super.onApplyWindowInsets(insets)
    }

    /** How much of this view the keyboard covers. */
    private fun covered(): Int {
        if (keyboard == 0) return 0
        val at = IntArray(2).also { getLocationInWindow(it) }
        return (at[1] + height - (rootView.height - keyboard)).coerceAtLeast(0)
    }

    /** Scrolls the cursor into the part of the page that can be seen. The page is never resized. */
    fun showCaret() {
        val editor = text.editor ?: return
        val hidden = covered()
        viewport.bottomInset = hidden.toFloat()
        val line = editor.caretLine() ?: return updateMatrices()
        val top = editor.translationY + line.first * editor.scaleY
        val bottom = editor.translationY + line.last * editor.scaleY
        val edge = 16 * density
        val dy = when {
            bottom > height - hidden - edge -> height - hidden - edge - bottom
            top < edge -> edge - top
            else -> 0f
        }
        if (dy != 0f) viewport.transform(0f, 0f, 1f, 0f, dy)
        updateMatrices()
    }

    fun keyboardClosed() {
        viewport.bottomInset = 0f
        updateMatrices()
    }

    private val atEnd: Boolean get() = viewport.offsetY + viewport.pageHeight * viewport.scale <= height - 11 * density

    /** Pans, collecting any pull past the end of the last page. */
    private fun pan(x: Float, y: Float, factor: Float, dx: Float, dy: Float) {
        val before = viewport.offsetY
        viewport.transform(x, y, factor, dx, dy)
        if (factor == 1f) {
            val unused = dy - (viewport.offsetY - before)
            pull = if (pull > 0 && dy > 0) maxOf(0f, pull - dy)
            // A sideways or slanted drag is not asking for a page.
            else if (mayPull && atEnd && unused < 0 && -dy > 2 * abs(dx)) pull - unused else pull
        }
        updateMatrices()
    }

    private fun released() {
        val add = pull > PULL_DP * density
        pull = 0f
        page.invalidate()
        if (add) onAddPage()
    }

    /** Touches go to the page, except those meant for the text editor or the selection's buttons. */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val finger = ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            toEditor = selection.owns(ev.x, ev.y) || lasso.owns(ev.x, ev.y) || text.owns(ev.x, ev.y, finger, toolState.tool == Tool.TEXT)
        }
        return !toEditor
    }

    override fun onInterceptHoverEvent(event: MotionEvent): Boolean {
        Trace.touch(event)
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) {
            if (isPencil(event.getToolType(0))) {
                if (!penNear && event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) penArrived(event.eventTime)
                guard.pen(event.eventTime)
                penX = event.x
                penY = event.y
            }
            penNear = event.actionMasked != MotionEvent.ACTION_HOVER_EXIT
            showNib(event)
        }
        return false
    }

    /** Moved without redrawing the page, so hovering costs next to nothing. */
    private fun showNib(event: MotionEvent) {
        val tool = toolState.tool
        val width = when {
            !penNear || !settings.hover -> 0f
            tool == Tool.PEN || tool == Tool.HIGHLIGHTER -> toolState.size * viewport.scale
            tool == Tool.ERASER -> toolState.eraserRadius * density * 2
            else -> 0f
        }
        if (width <= 0f) {
            nib.visibility = View.GONE
            return
        }
        val size = maxOf(width, 3 * density).toInt()
        if (nib.layoutParams.width != size || nib.tag != tool || nib.visibility != View.VISIBLE) {
            nib.layoutParams = LayoutParams(size, size)
            nib.tag = tool
            nib.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                if (tool == Tool.ERASER) setStroke(density.toInt(), 0xFF505A63.toInt()) else setColor(toolState.color)
            }
            nib.visibility = View.VISIBLE
        }
        nib.translationX = event.x - size / 2f
        nib.translationY = event.y - size / 2f
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = touched(event).also { traceView(event) }

    private var tracedScale = 0f
    private var tracedX = 0f
    private var tracedY = 0f
    private var tracedAt = 0L

    /** Research log: every change to what is on screen, whatever caused it (bench app only). */
    private fun traceView(event: MotionEvent) {
        val ended = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        if (viewport.scale == tracedScale && viewport.offsetX == tracedX && viewport.offsetY == tracedY) return
        if (!ended && event.eventTime - tracedAt < 100) return
        tracedScale = viewport.scale
        tracedX = viewport.offsetX
        tracedY = viewport.offsetY
        tracedAt = event.eventTime
        Trace.log(event.eventTime, "view scale=$tracedScale x=$tracedX y=$tracedY pointers=${event.pointerCount} pen=${penPointer != -1}")
    }

    private fun touched(event: MotionEvent): Boolean {
        Trace.touch(event)
        predictor.record(event)
        nib.visibility = View.GONE
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
            val i = event.actionIndex
            Trace.log(
                event.eventTime,
                "pointer ${if (action == MotionEvent.ACTION_POINTER_DOWN) "down" else "up"} " +
                    "${if (isPencil(event.getToolType(i))) "pen" else "finger"} n=${event.pointerCount} " +
                    "x=${event.getX(i).toInt()} y=${event.getY(i).toInt()} pen=${penPointer != -1}",
            )
        }
        if (action == MotionEvent.ACTION_DOWN) {
            // A new gesture: anything left over from a lost lift is abandoned.
            endPen(event, cancelled = true)
            palmLock = false
            fingers = 0
            mayPull = atEnd && !text.active
            textPointer = false
            val finger = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            palm = false
            contacts = 1
            unlocked = false
            dragged = false
            pinched = false
            doubleTapped = false
            doubtful = finger && guard.quiet(event.eventTime)
            underHand = finger && guard.underHand(
                event.eventTime, event.x - penX, event.y - penY, HAND_ABOVE_DP * density, settings.leftHanded,
            )
            before = null
            Trace.log(event.eventTime, "down ${if (finger) "finger" else "pen"} doubtful=$doubtful underHand=$underHand x=${event.x.toInt()} y=${event.y.toInt()}")
            if (finger) {
                before = Before(viewport.scale, viewport.offsetX, viewport.offsetY, lasso.active, text.editor != null)
                    .also { guard.began(event.eventTime, it) }
            }
            // A finger on the selection drags it instead of the page, unless the pencil is near.
            // A touch that stops a coasting page does only that.
            val stopped = halt()
            fingerOnLasso = finger && !penNear && !stopped && lasso.grabs(event.x, event.y)
            tapping = finger && !stopped
            tapX = event.x
            tapY = event.y
        }
        trackHand(event)
        // Fed every touch, so that a second tap on what the first selected still counts.
        val tapped = doubleTap.feed(event) && !doubtful && !underHand && !palm
        val single = fingerTapped(event) && !doubtful && !underHand && !palm
        if (tapped) doubleTapped = true
        if (fingerOnLasso) {
            // A second finger means the page was meant after all.
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                lasso.up(cancelled = true)
                fingerOnLasso = false
            } else {
                lasso.touch(event, 0)
                if (tapped) fingerDoubleTap(event.x, event.y) else if (single) fingerTap(event.x, event.y)
                finished(event)
                return true
            }
        }
        val index = event.actionIndex
        val type = event.getToolType(index)
        val isPen = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
        // Fed before the pencil's lift is acted on, so that the second tap leaves no mark.
        val penTapped = penDoubleTap.feed(event)
        if (penTapped && penPointer != -1 && penOpens(event)) return true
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
        if (selecting(event)) return true
        // Taps work even with the pencil held close by.
        if (penPointer == -1) {
            if (tapped) fingerDoubleTap(event.x, event.y) else if (single) fingerTap(event.x, event.y)
        }
        if (penPointer == -1 && !penNear && !palmLock && !palm) moveFingers(event) else fingers = 0
        finished(event)
        if (action == MotionEvent.ACTION_CANCEL) pull = 0f
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) released()
        return true
    }

    private fun isPencil(type: Int) = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER

    /** Notes the pencil, counts contacts and sees how far a lone finger has gone. */
    private fun trackHand(event: MotionEvent) {
        val action = event.actionMasked
        for (i in 0 until event.pointerCount) {
            if (!isPencil(event.getToolType(i))) continue
            if (action == MotionEvent.ACTION_DOWN ||
                (action == MotionEvent.ACTION_POINTER_DOWN && i == event.actionIndex)
            ) penArrived(event.eventTime)
            guard.pen(event.eventTime)
            penX = event.getX(i)
            penY = event.getY(i)
        }
        // The system says a finger was not meant: undo what the gesture has done.
        if (action == MotionEvent.ACTION_POINTER_UP && event.flags and MotionEvent.FLAG_CANCELED != 0 &&
            !isPencil(event.getToolType(event.actionIndex))
        ) {
            Trace.log(event.eventTime, "palm system-cancelled")
            palm = true
            before?.let(::putBack)
        }
        if (before == null) return
        contacts = maxOf(contacts, event.pointerCount)
        if (contacts >= 3 && !palm) {
            Trace.log(event.eventTime, "palm contacts=$contacts")
            // Whatever the first two did was the hand arriving.
            palm = true
            before?.let(::putBack)
            if (fingerOnLasso) lasso.up(cancelled = true)
            fingerOnLasso = false
        }
        if (event.pointerCount == 2) {
            val apart = hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
            if (action == MotionEvent.ACTION_POINTER_DOWN) pinchFrom = apart
            else if (abs(apart - pinchFrom) > PINCH_DP * density &&
                event.eventTime - event.downTime > PINCH_MS
            ) pinched = true
        }
        val dy = abs(event.y - tapY)
        if (contacts == 1 && dy > SCROLL_DP * density && dy > abs(event.x - tapX)) dragged = true
    }

    private fun penArrived(now: Long) {
        val back = guard.penArrived(now) ?: return
        before = null
        putBack(back)
    }

    private fun putBack(old: Before) {
        halt()
        val moved = old.scale != viewport.scale || old.x != viewport.offsetX || old.y != viewport.offsetY
        Trace.log(android.os.SystemClock.uptimeMillis(), "undo moved=$moved")
        if (moved) viewport.restore(old.scale, old.x, old.y)
        if (!old.selected && lasso.active) lasso.clear()
        if (!old.typing && text.editor != null) text.finish()
        pull = 0f
        if (moved) {
            updateMatrices()
        }
    }

    /** The end of a finger gesture. */
    private fun finished(event: MotionEvent) {
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return
        val old = before ?: return
        before = null
        // A clear scroll, pinch or double tap was meant, and the pencil does not undo it.
        val meant = dragged || (pinched && !doubtful) || doubleTapped
        val cancelled = action == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0
        Trace.log(
            event.eventTime,
            "finger-end contacts=$contacts dragged=$dragged pinched=$pinched doubleTapped=$doubleTapped palm=$palm " +
                "cancelled=$cancelled doubtful=$doubtful underHand=$underHand " +
                "scale=${old.scale}->${viewport.scale} x=${old.x}->${viewport.offsetX} y=${old.y}->${viewport.offsetY}",
        )
        guard.ended(event.eventTime, meant && !palm && !cancelled)
        // A clear gesture the system merely took over stays; anything else cancelled is reversed.
        if (cancelled && !meant) return putBack(old)
    }

    /** True when [event] is the lift of a short, still, single finger. */
    private fun fingerTapped(event: MotionEvent): Boolean {
        if (!tapping) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tapping = false
            MotionEvent.ACTION_MOVE -> if (hypot(event.x - tapX, event.y - tapY) > touchSlop) tapping = false
            MotionEvent.ACTION_UP -> {
                tapping = false
                return !palmLock && event.eventTime - event.downTime < 300 &&
                    event.flags and MotionEvent.FLAG_CANCELED == 0
            }
        }
        return false
    }

    /** One finger tap selects the object there, or closes what is open. See GESTURES.md. */
    private fun fingerTap(x: Float, y: Float) {
        Trace.log(android.os.SystemClock.uptimeMillis(), "tap")
        if (text.editor != null) return text.finish()
        // With the Text tool a tap on empty page also starts a box.
        if (toolState.tool == Tool.TEXT) return text.tap(x, y)
        // A tap on what is already selected leaves it be.
        if (!text.tick(x, y) && !lasso.grabs(x, y) && !lasso.pickAt(x, y, 16f)) lasso.clear()
    }

    /** What a finger's double tap does: open the object there, or else change the zoom. See GESTURES.md. */
    private fun fingerDoubleTap(x: Float, y: Float) {
        Trace.log(android.os.SystemClock.uptimeMillis(), "double-tap")
        if (text.editor != null) return
        if (text.doubleTap(x, y)) return
        // The first tap has already selected it.
        if (lasso.pickAt(x, y, 16f)) return
        viewport.toggleFit(x, y)
        updateMatrices()
    }

    /**
     * The pencil's second tap. While writing, only a shape's own line counts, so that
     * dots inside diagrams stay dots; with other tools anywhere on the shape does.
     */
    private fun penOpens(event: MotionEvent): Boolean {
        val tool = toolState.tool
        val writing = tool == Tool.PEN || tool == Tool.HIGHLIGHTER
        if (tool == Tool.ERASER || (penPointer != -1 && strokeTool == Tool.ERASER)) return false
        val first = dot?.takeIf { writing }
        val x = event.x
        val y = event.y
        // While writing, only shapes open; otherwise a typed box is edited.
        if (!writing && text.editor == null && text.doubleTap(x, y)) {
            textPointer = false
            endPen(event, cancelled = true)
            return true
        }
        val picked = lasso.pickAt(x, y, if (writing) 8f else 14f, boxes = !writing, except = first?.second?.id ?: 0)
        if (!picked) return false
        textPointer = false
        endPen(event, cancelled = true)
        first?.let { (pageId, data) ->
            val sheet = sheets.firstOrNull { it.page.id == pageId }
            sheet?.items?.remove(data)?.let {
                changed(sheet, RectF(it.bounds))
                onDiscard(Edit(emptyList(), listOf(data), pageId))
            }
        }
        dot = null
        return true
    }

    /**
     * With the hand tool, pencil or finger: a long press selects PDF text and the
     * handles stretch the selection. True when the event was used for that.
     */
    private fun selecting(event: MotionEvent): Boolean {
        if (toolState.tool != Tool.HAND) {
            selection.clear()
            return false
        }
        val finger = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        // A palm resting beside the pencil selects nothing.
        if (finger && (penNear || palmLock || doubtful || underHand || palm)) return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            pressed = false
            pressX = event.x
            pressY = event.y
            if (selection.grab(event.x, event.y)) return true
            postDelayed(longPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
            return false
        }
        if (selection.dragging) {
            if (action == MotionEvent.ACTION_MOVE) selection.drag(event.x, event.y)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) selection.release()
            return true
        }
        val moved = hypot(event.x - pressX, event.y - pressY) > touchSlop
        if (action != MotionEvent.ACTION_MOVE || moved) {
            removeCallbacks(longPress)
            // A plain tap puts the selection away.
            if (action == MotionEvent.ACTION_UP && !pressed && !moved) selection.clear()
        }
        // Once the press has selected, the rest of the gesture does not move the page.
        if (pressed && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) endPen(event, true)
        return pressed
    }

    /** Points out search results; [current] is scrolled into view. */
    fun showFinds(all: Map<Long, List<RectF>>, current: Pair<Long, RectF>?) {
        finds = all
        found = current
        current?.let { (pageId, rect) ->
            sheets.getOrNull(indexOf(pageId))?.let { sheet ->
                val at = RectF(rect).apply { offset(sheet.area.left, sheet.area.top) }
                if (!visible().contains(at)) {
                    viewport.scrollTo(at.top - visible().height() / 3)
                    updateMatrices()
                }
            }
        }
        page.invalidate()
    }

    /** Passes the event on with the chosen pressure response applied. */
    private inline fun shaped(event: MotionEvent, use: (MotionEvent) -> Unit) {
        if (response == 1) return use(event)
        val copy = event.withPressureResponse(response)
        use(copy)
        copy.recycle()
    }

    private fun startPen(event: MotionEvent, index: Int) {
        halt()
        requestUnbufferedDispatch(event)
        penPointer = event.getPointerId(index)
        palmLock = true // fingers already down are probably the writing hand
        val erasing = event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER ||
            event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        strokeTool = if (erasing) Tool.ERASER else toolState.tool
        penDownX = event.getX(index)
        penDownY = event.getY(index)
        val grabbed = strokeTool != Tool.ERASER && lasso.active && lasso.grabs(penDownX, penDownY)
        if (strokeTool == Tool.TEXT && !grabbed) {
            textPointer = true
            text.down(event.getX(index), event.getY(index))
            return
        }
        // Writing elsewhere ends typing.
        text.finish()
        // An open selection is moved by the pencil whatever the tool, unless it is erasing.
        if (strokeTool == Tool.LASSO || grabbed) {
            lassoPointer = true
            lasso.down(event.getX(index), event.getY(index))
            return
        }
        lasso.clear()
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
            Tool.TEXT, Tool.LASSO -> {}
            Tool.SHAPE -> penSheet?.let {
                shapes.start(it, event.getX(index), event.getY(index), dragging = true, highlighter = false)
            }
            else -> {
                response = if (strokeTool == Tool.PEN) toolState.pressureResponse else 1
                val sheet = penSheet ?: return
                val toSheet = Matrix(viewToPage).apply { postTranslate(-sheet.area.left, -sheet.area.top) }
                shaped(event) { real ->
                    val smoothing = PenBook(context).smoothing(PenSetup.attached(context).id)
                    stroke = wet.startStroke(real, penPointer, toolState.brush(smoothing), toSheet, Matrix())
                        .also { wetPages[it] = sheet.page.id }
                }
                shapes.start(
                    sheet, event.getX(index), event.getY(index),
                    dragging = false, highlighter = strokeTool == Tool.HIGHLIGHTER,
                )
            }
        }
    }

    private fun movePen(event: MotionEvent) {
        val index = event.findPointerIndex(penPointer)
        if (index < 0) return
        val id = stroke
        if (textPointer) {
            text.move(event.getX(index), event.getY(index))
        } else if (lassoPointer) {
            lasso.move(event.getX(index), event.getY(index))
        } else if (shapes.showing) {
            shapes.move(event.getX(index), event.getY(index))
        } else if (id != null) {
            for (h in 0 until event.historySize) {
                shapes.move(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
            }
            shapes.move(event.getX(index), event.getY(index))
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
        Trace.log(event.eventTime, "pen-end cancelled=$cancelled stroke=${id != null}")
        if (textPointer) {
            textPointer = false
            text.up(cancelled)
        } else if (lassoPointer) {
            lassoPointer = false
            lasso.up(cancelled)
        } else if (shapes.end(cancelled)) {
            // The shape has taken the ink's place.
        } else if (id != null) {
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
        // With the shapes or hand tool a tap of the pencil selects, as a finger's does.
        val index = event.findPointerIndex(penPointer)
        if (!cancelled && (strokeTool == Tool.SHAPE || strokeTool == Tool.HAND) && index >= 0 &&
            hypot(event.getX(index) - penDownX, event.getY(index) - penDownY) <= touchSlop
        ) lasso.pickAt(penDownX, penDownY)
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
                val piece = StrokeData(nextId++, data.tool, data.color, data.size, samples, data.order, data.smoothing)
                val item = piece.toItem()
                items[piece] = item
                pieces += piece
                area.union(item.bounds)
            }
        }
        changed(sheet, area)
    }

    // Momentum after a flick, with the system's own feel.
    private val scroller = OverScroller(context)
    private var velocity: VelocityTracker? = null
    private var flungX = 0
    private var flungY = 0
    private var travelled = false

    private val coast = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            val x = viewport.offsetX
            val y = viewport.offsetY
            viewport.transform(0f, 0f, 1f, (scroller.currX - flungX).toFloat(), (scroller.currY - flungY).toFloat())
            val stuck = x == viewport.offsetX && y == viewport.offsetY &&
                (scroller.currX != flungX || scroller.currY != flungY)
            flungX = scroller.currX
            flungY = scroller.currY
            updateMatrices()
            // At an edge there is nothing left to do.
            if (stuck) scroller.forceFinished(true) else postOnAnimation(this)
        }
    }

    /** Stops a coasting page; true if it was moving. */
    private fun halt(): Boolean {
        val moving = !scroller.isFinished
        scroller.forceFinished(true)
        removeCallbacks(coast)
        return moving
    }

    private fun fling() {
        val tracker = velocity ?: return
        val limits = ViewConfiguration.get(context)
        tracker.computeCurrentVelocity(1000, limits.scaledMaximumFlingVelocity.toFloat())
        val vx = tracker.xVelocity
        val vy = tracker.yVelocity
        if (hypot(vx, vy) < limits.scaledMinimumFlingVelocity) return
        flungX = 0
        flungY = 0
        scroller.fling(0, 0, vx.toInt(), vy.toInt(), -FAR, FAR, -FAR, FAR)
        postOnAnimation(coast)
    }

    private fun moveFingers(event: MotionEvent) {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            velocity = (velocity ?: VelocityTracker.obtain()).also { it.clear() }
            travelled = false
            noFling = false
        }
        velocity?.addMovement(event)
        // Soon after writing only a lone finger moves the page, once clearly dragged up or down.
        if ((doubtful || underHand && contacts == 1) && !unlocked) {
            unlocked = dragged && contacts == 1 && action == MotionEvent.ACTION_MOVE
            // Starting from here, so that the page does not jump.
            fingers = 0
            if (!unlocked) return
        }
        if (doubtful && contacts > 1) {
            fingers = 0
            return
        }
        // Only a single finger that actually moved the page throws it.
        if (action == MotionEvent.ACTION_UP && travelled && !noFling && fingers == 1) fling()
        // After a pinch, the finger left behind must not throw it.
        if (action == MotionEvent.ACTION_POINTER_DOWN) noFling = true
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
        // A lone finger must really move before the page does: a resting hand jitters.
        if (n == 1 && !noFling && !travelled) {
            travelled = action == MotionEvent.ACTION_MOVE && hypot(event.x - tapX, event.y - tapY) > touchSlop
            // Starting from here, so that the page does not jump.
            if (travelled) {
                focusX = x
                focusY = y
                fingers = 1
            } else fingers = 0
            return
        }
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
        private val wash = Paint()

        override fun onDraw(canvas: Canvas) {
            val seen = visible()
            for (sheet in sheets) {
                if (!RectF.intersects(seen, sheet.area)) continue
                canvas.save()
                canvas.concat(pageToView)
                canvas.translate(sheet.area.left, sheet.area.top)
                canvas.clipRect(0f, 0f, sheet.area.width(), sheet.area.height())
                paper.draw(canvas, sheet.page)
                sheet.page.pdf?.let { pdf.draw(canvas, it) }
                canvas.restore()
            }
            canvas.save()
            clip.set(0f, 0f, viewport.pageWidth, viewport.pageHeight)
            pageToView.mapRect(clip)
            canvas.clipRect(clip)
            cache.draw(canvas, pageToView)
            canvas.restore()
            if (finds.isNotEmpty()) {
                for (sheet in sheets) {
                    val rects = finds[sheet.page.id] ?: continue
                    canvas.save()
                    canvas.concat(pageToView)
                    canvas.translate(sheet.area.left, sheet.area.top)
                    for (r in rects) {
                        wash.color = if (found?.first == sheet.page.id && found?.second == r) 0x88FF9F1C.toInt() else 0x66FFD60A
                        canvas.drawRect(r, wash)
                    }
                    canvas.restore()
                }
            }
            selection.draw(canvas)
            lasso.draw(canvas)
            shapes.draw(canvas)
            text.draw(canvas)
            if (pull > 0) {
                val text = if (pull > PULL_DP * density) R.string.release_to_add else R.string.pull_to_add
                canvas.drawText(context.getString(text), width / 2f, height - 24 * density, hint)
            }
            if (eraserShown) canvas.drawCircle(eraseX, eraseY, toolState.eraserRadius * density, ring)
        }
    }

    private companion object {
        /** About 3.5 cm of deliberate drag past the end. */
        const val PULL_DP = 220
    }
}
