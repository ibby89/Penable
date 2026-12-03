/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.ClipboardManager
import android.net.Uri
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.reanotes.core.Affine
import app.reanotes.core.Edit
import app.reanotes.core.StrokeData
import app.reanotes.core.TextBox
import app.reanotes.core.Tool
import app.reanotes.core.drawingOrder
import app.reanotes.core.hitBy
import app.reanotes.core.inside
import app.reanotes.core.lassoed
import app.reanotes.core.recoloured
import app.reanotes.core.textOrder
import app.reanotes.core.transformed
import kotlin.math.atan2
import kotlin.math.hypot

/** What was last cut or copied, for as long as the app runs. */
private object Clipboard {
    var strokes = listOf<StrokeData>()
    var texts = listOf<TextBox>()
    /** The middle of what was copied, so that it can be put down around a point. */
    var x = 0f
    var y = 0f
    val empty get() = strokes.isEmpty() && texts.isEmpty()
}

/** Pictures that are on the clipboard must not be swept away. */
fun clipboardPictures(): Set<String> = Clipboard.texts.mapNotNullTo(HashSet()) { it.picture?.file }

/**
 * The lasso: loop round ink and typed boxes, then move, resize, turn, recolour,
 * copy or delete them. Positions are kept relative to the selection's page.
 */
@Suppress("RtlHardcoded")
class Lasso(private val canvas: CanvasView, private val tool: ToolState) {
    private class Selected(val sheet: Sheet, val strokes: List<Item>, val texts: List<TextItem>) {
        val bounds = RectF().also { all ->
            strokes.forEach { all.union(it.bounds) }
            texts.forEach { all.union(it.bounds) }
        }
    }

    private enum class Drag { LOOP, MOVE, RESIZE, TURN, PASTE }

    private val context = canvas.context
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private var selected: Selected? = null
    private var drag: Drag? = null
    /** The loop being drawn, in view coordinates. */
    private val loop = ArrayList<Float>()
    private var startX = 0f
    private var startY = 0f
    /** The corner or middle that stays put, in page coordinates. */
    private val pivot = PointF()
    private var change = Affine.move(0f, 0f)
    private var moved = false
    /** Where Paste was asked for, in view coordinates. */
    private var pasteAt: PointF? = null

    val active get() = selected != null
    val busy get() = drag != null

    private val bar = LinearLayout(context).apply {
        setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
        background = context.rounded(Color.WHITE, 14, LINE)
        elevation = context.dp(6).toFloat()
        visibility = View.GONE
        isClickable = true
    }

    /** A picture copied in another app, to be put at a point in the view. */
    var onPasteImage: (Uri, PointF) -> Unit = { _, _ -> }

    private fun imageElsewhere(): Uri? {
        val manager = context.getSystemService(ClipboardManager::class.java)
        // Asking for the type first keeps the system's "pasted from" notice for real pastes.
        if (manager.primaryClipDescription?.hasMimeType("image/*") != true) return null
        return manager.primaryClip?.getItemAt(0)?.uri
    }

    private val hasSomethingToPaste: Boolean
        get() = !Clipboard.empty || context.getSystemService(ClipboardManager::class.java)
            .primaryClipDescription?.hasMimeType("image/*") == true

    private val longPress = Runnable {
        if (drag != Drag.LOOP || moved || !hasSomethingToPaste) return@Runnable
        drag = Drag.PASTE
        loop.clear()
        pasteAt = PointF(startX, startY)
        layout()
        canvas.redraw()
    }

    init {
        canvas.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
    }

    fun owns(x: Float, y: Float) = bar.visibility == View.VISIBLE &&
        x >= bar.x && x < bar.x + bar.width && y >= bar.y && y < bar.y + bar.height

    /** Would a finger there be moving the selection rather than the page? */
    fun grabs(x: Float, y: Float) = selected != null && handleAt(x, y) != null

    private fun viewBounds(s: Selected) = RectF(s.bounds).apply {
        offset(s.sheet.area.left, s.sheet.area.top)
        canvas.pageToView.mapRect(this)
    }

    private fun corners(box: RectF) = listOf(
        PointF(box.left, box.top), PointF(box.right, box.top),
        PointF(box.right, box.bottom), PointF(box.left, box.bottom),
    )

    /** Typed boxes cannot be turned, so a selection holding one has no turning handle. */
    private fun turner(s: Selected, box: RectF) =
        if (s.texts.isEmpty()) PointF(box.centerX(), box.bottom + 32 * density) else null

    private fun handleAt(x: Float, y: Float): Drag? {
        val s = selected ?: return null
        val box = viewBounds(s)
        val reach = 24 * density
        turner(s, box)?.let { if (hypot(x - it.x, y - it.y) < reach) return Drag.TURN }
        if (corners(box).any { hypot(x - it.x, y - it.y) < reach }) return Drag.RESIZE
        return if (box.contains(x, y)) Drag.MOVE else null
    }

    private fun pagePoint(sheet: Sheet, x: Float, y: Float): PointF {
        val p = floatArrayOf(x, y).also { canvas.viewToPage.mapPoints(it) }
        return PointF(p[0] - sheet.area.left, p[1] - sheet.area.top)
    }

    fun down(x: Float, y: Float) {
        startX = x
        startY = y
        moved = false
        pasteAt = null
        change = Affine.move(0f, 0f)
        val handle = handleAt(x, y)
        val s = selected
        if (s != null && handle != null) {
            drag = handle
            if (handle == Drag.RESIZE) {
                val box = corners(viewBounds(s))
                val nearest = box.indices.minBy { hypot(x - box[it].x, y - box[it].y) }
                val opposite = box[(nearest + 2) % 4]
                pivot.set(pagePoint(s.sheet, opposite.x, opposite.y))
            } else pivot.set(s.bounds.centerX(), s.bounds.centerY())
        } else {
            clear()
            drag = Drag.LOOP
            loop.add(x)
            loop.add(y)
            canvas.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
        }
        layout()
    }

    fun move(x: Float, y: Float) {
        val kind = drag ?: return
        if (kind == Drag.PASTE) return
        if (!moved && hypot(x - startX, y - startY) < slop) return
        if (!moved) {
            moved = true
            canvas.removeCallbacks(longPress)
            // While being dragged the selection is drawn here, not with the rest of the page.
            if (kind != Drag.LOOP) lift()
            layout()
        }
        if (kind == Drag.LOOP) {
            if (tool.lassoRectangle) {
                loop.clear()
                for (v in floatArrayOf(startX, startY, x, startY, x, y, startX, y)) loop.add(v)
            } else {
                loop.add(x)
                loop.add(y)
            }
        } else {
            val s = selected ?: return
            val from = pagePoint(s.sheet, startX, startY)
            val to = pagePoint(s.sheet, x, y)
            change = when (kind) {
                Drag.MOVE -> {
                    // The middle of the selection stays on its page.
                    val b = s.bounds
                    Affine.move(
                        (to.x - from.x).coerceIn(-b.centerX(), s.sheet.area.width() - b.centerX()),
                        (to.y - from.y).coerceIn(-b.centerY(), s.sheet.area.height() - b.centerY()),
                    )
                }
                Drag.RESIZE -> {
                    val before = hypot(from.x - pivot.x, from.y - pivot.y)
                    val after = hypot(to.x - pivot.x, to.y - pivot.y)
                    Affine.scale((after / maxOf(before, 1f)).coerceIn(0.1f, 10f), pivot.x, pivot.y)
                }
                else -> Affine.turn(
                    atan2(to.y - pivot.y, to.x - pivot.x) - atan2(from.y - pivot.y, from.x - pivot.x),
                    pivot.x, pivot.y,
                )
            }
        }
        canvas.redraw()
    }

    fun up(cancelled: Boolean) {
        val kind = drag ?: return
        drag = null
        canvas.removeCallbacks(longPress)
        val s = selected
        when {
            kind == Drag.LOOP -> {
                if (!cancelled && moved) pick() else if (!cancelled) pickAt(startX, startY, 10f, inside = true)
                loop.clear()
            }
            kind == Drag.PASTE -> {}
            s != null && moved -> {
                if (cancelled) putBack(s) else commit(s)
            }
        }
        layout()
        canvas.redraw()
    }

    private fun lift() {
        val s = selected ?: return
        val items = s.sheet.items ?: return
        s.strokes.forEach { items.remove(it.data) }
        s.texts.forEach { s.sheet.texts.remove(it.box) }
        canvas.changed(s.sheet, RectF(s.bounds))
    }

    private fun putBack(s: Selected) {
        val items = s.sheet.items ?: return
        s.strokes.forEach { items[it.data] = it }
        s.texts.forEach { s.sheet.texts[it.box] = it }
        canvas.changed(s.sheet, RectF(s.bounds))
    }

    /** Replaces the lifted selection with its moved copy, as one edit. */
    private fun commit(s: Selected) {
        putBack(s)
        replace(
            s,
            s.strokes.map { it.data.transformed(change, canvas.newId()) },
            s.texts.map { it.box.transformed(change, canvas.newId()) },
        )
    }

    /** Swaps the selection for [strokes] and [texts], which are then selected. */
    private fun replace(s: Selected, strokes: List<StrokeData>, texts: List<TextBox>) {
        val edit = Edit(strokes, s.strokes.map { it.data }, s.sheet.page.id, texts, s.texts.map { it.box })
        canvas.apply(edit)
        canvas.edited(edit)
        reselect(s.sheet, strokes, texts)
    }

    private fun reselect(sheet: Sheet, strokes: List<StrokeData>, texts: List<TextBox>) {
        val items = sheet.items ?: return
        selected = Selected(sheet, strokes.mapNotNull { items[it] }, texts.mapNotNull { sheet.texts[it] })
        layout()
        canvas.redraw()
    }

    /** Takes what the loop surrounds on the page it was mostly drawn on. */
    private fun pick() {
        val view = loop.toFloatArray()
        if (view.size < 6) return
        val column = view.copyOf().also { canvas.viewToPage.mapPoints(it) }
        val centreX = (0 until column.size step 2).map { column[it] }.average().toFloat()
        val centreY = (1 until column.size step 2).map { column[it] }.average().toFloat()
        val sheet = canvas.sheets.firstOrNull { it.area.contains(centreX, centreY) } ?: return
        val items = sheet.items ?: return
        val local = FloatArray(column.size) { column[it] - if (it % 2 == 0) sheet.area.left else sheet.area.top }
        val strokes = items.values.filter {
            val wanted = if (it.data.tool.behind) tool.lassoHighlighter else tool.lassoInk
            wanted && it.data.lassoed(local)
        }
        val texts = sheet.texts.values.filter {
            val wanted = if (it.box.picture != null) tool.lassoPictures else tool.lassoText
            wanted && inside(local, it.bounds.centerX(), it.bounds.centerY())
        }
        if (strokes.isNotEmpty() || texts.isNotEmpty()) selected = Selected(sheet, strokes, texts)
    }

    /**
     * Opens the shape or picture at (x, y) in the view for moving, resizing and
     * turning. [near] is how close to a shape's line counts, in dp; [inside] lets a
     * point within a closed shape or a picture count too. [except] is ignored.
     */
    fun pickAt(x: Float, y: Float, near: Float, inside: Boolean, except: Long = 0): Boolean {
        val p = floatArrayOf(x, y).also { canvas.viewToPage.mapPoints(it) }
        val sheet = canvas.sheets.firstOrNull { it.area.contains(p[0], p[1]) } ?: return false
        val items = sheet.items ?: return false
        val px = p[0] - sheet.area.left
        val py = p[1] - sheet.area.top
        val radius = near * density / canvas.scale
        fun line(d: StrokeData) = FloatArray(d.count * 2) { if (it % 2 == 0) d.x(it / 2) else d.y(it / 2) }
        // The smallest first, so that a shape inside another can be reached.
        val hit = items.values.filter {
            val d = it.data
            d.tool.isShape && d.id != except && (
                d.hitBy(px, py, px, py, radius) || (inside && inside(line(d), px, py))
                )
        }.minByOrNull { it.bounds.width() * it.bounds.height() }
        val picture = if (hit != null || !inside) null else sheet.texts.values.lastOrNull {
            it.box.picture != null && it.bounds.contains(px, py)
        }
        if (hit == null && picture == null) return false
        clear()
        // A shape's fill and its outline have the same corners and go together.
        val whole = if (hit == null) emptyList() else {
            val corners = line(hit.data)
            items.values.filter { it.data.tool.isShape && line(it.data).contentEquals(corners) }
        }
        selected = Selected(sheet, whole, listOfNotNull(picture))
        layout()
        canvas.redraw()
        return true
    }

    /** Selects one box already on a page, such as a picture just put there. */
    fun select(sheet: Sheet, id: Long) {
        val item = sheet.texts.values.firstOrNull { it.box.id == id } ?: return
        clear()
        selected = Selected(sheet, emptyList(), listOf(item))
        layout()
        canvas.redraw()
    }

    fun clear() {
        canvas.removeCallbacks(longPress)
        if (drag != null && moved && drag != Drag.LOOP) selected?.let(::putBack)
        drag = null
        loop.clear()
        pasteAt = null
        val had = selected != null
        selected = null
        layout()
        if (had) canvas.redraw()
    }

    private fun copy(s: Selected) {
        Clipboard.strokes = s.strokes.map { it.data }.sortedWith(drawingOrder)
        Clipboard.texts = s.texts.map { it.box }.sortedWith(textOrder)
        Clipboard.x = s.bounds.centerX()
        Clipboard.y = s.bounds.centerY()
    }

    private fun delete(s: Selected) {
        val edit = Edit(emptyList(), s.strokes.map { it.data }, s.sheet.page.id, emptyList(), s.texts.map { it.box })
        canvas.apply(edit)
        canvas.edited(edit)
        clear()
    }

    /** Adds copies, on top of everything, keeping their order among themselves. */
    private fun add(sheet: Sheet, strokes: List<StrokeData>, texts: List<TextBox>, by: Affine) {
        if (sheet.items == null) return
        val newStrokes = strokes.map { s -> canvas.newId().let { s.transformed(by, it, it) } }
        val newTexts = texts.map { t -> canvas.newId().let { t.transformed(by, it, it) } }
        val edit = Edit(newStrokes, emptyList(), sheet.page.id, newTexts)
        canvas.apply(edit)
        canvas.edited(edit)
        reselect(sheet, newStrokes, newTexts)
    }

    private fun paste(at: PointF) {
        val p = floatArrayOf(at.x, at.y).also { canvas.viewToPage.mapPoints(it) }
        val sheet = canvas.sheets.firstOrNull { it.area.contains(p[0], p[1]) } ?: return
        pasteAt = null
        if (Clipboard.empty) {
            imageElsewhere()?.let { onPasteImage(it, at) }
            layout()
            return
        }
        add(
            sheet, Clipboard.strokes, Clipboard.texts,
            Affine.move(p[0] - sheet.area.left - Clipboard.x, p[1] - sheet.area.top - Clipboard.y),
        )
        layout()
    }

    private fun recolour(s: Selected, rgb: Int) {
        // Highlighting and fills stay as see-through as they were.
        fun tint(old: Int) = (old and 0xFF000000.toInt()) or (rgb and 0xFFFFFF)
        replace(
            s,
            s.strokes.map { it.data.recoloured(tint(it.data.color), canvas.newId()) },
            s.texts.map { it.box.copy(id = canvas.newId(), color = rgb) },
        )
    }

    private var choosingColour = false

    /** The selection's only picture, if that is all it holds. */
    private fun onePicture(s: Selected) =
        s.texts.singleOrNull()?.takeIf { s.strokes.isEmpty() && it.box.picture != null }

    /** A quarter turn about the middle. */
    private fun rotate(s: Selected, item: TextItem) {
        val picture = item.box.picture ?: return
        val width = item.bounds.height()
        val height = item.bounds.width()
        val next = item.box.copy(
            id = canvas.newId(), width = width,
            x = item.bounds.centerX() - width / 2, y = item.bounds.centerY() - height / 2,
            picture = picture.copy(turn = (picture.turn + 1) % 4),
        )
        replace(s, emptyList(), listOf(next))
    }

    /** What stays keeps its size on the page and its place. */
    private fun crop(s: Selected, item: TextItem) {
        val old = item.box.picture ?: return
        cropPicture(context, old) { next ->
            // The page may have changed while the crop was being chosen.
            if (selected !== s) return@cropPicture
            val before = old.shownCrop()
            val after = next.shownCrop()
            val full = item.bounds.width() / (before[2] - before[0])
            val tall = item.bounds.height() / (before[3] - before[1])
            replace(
                s, emptyList(),
                listOf(
                    item.box.copy(
                        id = canvas.newId(), picture = next, width = full * (after[2] - after[0]),
                        x = item.box.x + full * (after[0] - before[0]),
                        y = item.box.y + tall * (after[1] - before[1]),
                    ),
                ),
            )
        }
    }

    /** Among typed boxes and pictures; ink always stays above them all. */
    private fun restack(s: Selected, item: TextItem, front: Boolean) {
        val id = canvas.newId()
        val order = if (front) id else (s.sheet.texts.values.minOf { it.box.order } - 1).coerceAtLeast(0)
        replace(s, emptyList(), listOf(item.box.copy(id = id, order = order)))
    }

    private fun fill() {
        bar.removeAllViews()
        val s = selected
        if (s != null && choosingColour) {
            tool.inkColors.forEach { (color, name) ->
                bar.addView(
                    swatch(context, color, context.getString(name), false) {
                        choosingColour = false
                        recolour(s, color)
                    },
                    context.dp(44), context.dp(48),
                )
            }
            return
        }
        val picture = s?.let(::onePicture)
        val actions: List<Pair<Int, () -> Unit>> = if (s == null) {
            listOf(R.string.paste to { pasteAt?.let(::paste) ?: Unit })
        } else if (picture != null) listOf(
            R.string.crop to { crop(s, picture) },
            R.string.rotate to { rotate(s, picture) },
            R.string.to_front to { restack(s, picture, true) },
            R.string.to_back to { restack(s, picture, false) },
            R.string.copy to { copy(s); clear() },
            R.string.duplicate to { add(s.sheet, emptyList(), listOf(picture.box), Affine.move(16f, 16f)) },
            R.string.delete to { delete(s) },
        ) else listOf(
            R.string.cut to { copy(s); delete(s) },
            R.string.copy to { copy(s); clear() },
            R.string.duplicate to {
                add(s.sheet, s.strokes.map { it.data }, s.texts.map { it.box }, Affine.move(16f, 16f))
            },
            R.string.colour to {
                choosingColour = true
                layout()
            },
            R.string.delete to { delete(s) },
        )
        for ((label, run) in actions) {
            bar.addView(
                context.text(context.getString(label), 15f, if (label == R.string.delete) DANGER else INK).apply {
                    gravity = Gravity.CENTER
                    minWidth = context.dp(48)
                    setPadding(context.dp(12), 0, context.dp(12), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { run() }
                },
                -2, context.dp(48),
            )
        }
    }

    private var shown: Any? = null

    /** Puts the buttons by what they act on. */
    fun layout() {
        val s = selected?.takeIf { it.sheet in canvas.sheets }
        val at = pasteAt
        if (drag == Drag.LOOP || (drag != null && moved) || (s == null && at == null)) {
            bar.visibility = View.GONE
            return
        }
        if (shown !== s) choosingColour = false
        shown = s
        fill()
        bar.visibility = View.VISIBLE
        bar.measure(0, 0)
        val area = if (s != null) viewBounds(s) else RectF(at!!.x, at.y, at.x, at.y)
        val above = area.top - bar.measuredHeight - 20 * density
        bar.translationX = (area.centerX() - bar.measuredWidth / 2f)
            .coerceIn(0f, maxOf(0f, (canvas.width - bar.measuredWidth).toFloat()))
        bar.translationY = if (above >= 0) above
        else minOf(area.bottom + 60 * density, (canvas.height - bar.measuredHeight).toFloat())
    }

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ACCENT
        pathEffect = DashPathEffect(floatArrayOf(6 * density, 5 * density), 0f)
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = ACCENT
    }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val path = Path()

    fun draw(c: Canvas) {
        if (drag == Drag.LOOP && moved) {
            path.rewind()
            path.moveTo(loop[0], loop[1])
            for (i in 2 until loop.size step 2) path.lineTo(loop[i], loop[i + 1])
            if (tool.lassoRectangle) path.close()
            c.drawPath(path, outline)
            return
        }
        val s = selected ?: return
        if (drag != null && moved) {
            val matrix = Matrix().apply {
                setValues(floatArrayOf(change.a, change.c, change.e, change.b, change.d, change.f, 0f, 0f, 1f))
            }
            c.save()
            c.concat(canvas.pageToView)
            c.translate(s.sheet.area.left, s.sheet.area.top)
            c.concat(matrix)
            paintPage(c, s.texts, s.strokes)
            c.restore()
            return
        }
        val box = viewBounds(s)
        c.drawRect(box, outline)
        turner(s, box)?.let {
            c.drawLine(box.centerX(), box.bottom, it.x, it.y, rim)
            c.drawCircle(it.x, it.y, 10 * density, solid)
        }
        for (p in corners(box)) {
            c.drawCircle(p.x, p.y, 8 * density, knob)
            c.drawCircle(p.x, p.y, 8 * density, rim)
        }
    }

    /** A finger or the pencil's whole gesture. */
    fun touch(event: MotionEvent, index: Int) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> down(event.getX(index), event.getY(index))
            MotionEvent.ACTION_MOVE -> move(event.getX(index), event.getY(index))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> up(cancelled = false)
            MotionEvent.ACTION_CANCEL -> up(cancelled = true)
        }
    }
}
