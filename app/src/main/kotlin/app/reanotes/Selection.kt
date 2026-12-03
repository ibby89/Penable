/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.ClipData
import android.widget.EditText
import android.app.AlertDialog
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

private const val MIN_BOX = 60f // points
private const val SNAP = 0.09f // radians, about five degrees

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
        /** A box on its own keeps its frame turned with it. */
        val single = texts.singleOrNull()?.takeIf { strokes.isEmpty() }
        val frame: RectF = single?.frame ?: bounds
        val angle = single?.box?.angle ?: 0f
    }

    private enum class Drag { LOOP, MOVE, RESIZE, TURN, PASTE, LEFT, RIGHT }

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
    /** A box being widened or narrowed, as it will be. */
    private var widened: TextItem? = null

    var onEditText: (Sheet, TextItem) -> Unit = { _, _ -> }
    var onStyle: (TextBox) -> Unit = {}

    /** The one box selected, if that is all there is. */
    val box: TextBox? get() = selected?.single?.box?.takeIf { it.picture == null }

    fun restyle(next: TextBox) {
        val s = selected ?: return
        replace(s, emptyList(), listOf(next.copy(id = canvas.newId())))
    }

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

    private fun toView(s: Selected, x: Float, y: Float): PointF {
        val p = floatArrayOf(s.sheet.area.left + x, s.sheet.area.top + y)
        canvas.pageToView.mapPoints(p)
        return PointF(p[0], p[1])
    }

    /** A page point of the selection's frame, turned as the frame is. */
    private fun turnedPoint(s: Selected, x: Float, y: Float): PointF {
        val p = floatArrayOf(x, y)
        Matrix().apply {
            setRotate(Math.toDegrees(s.angle.toDouble()).toFloat(), s.frame.centerX(), s.frame.centerY())
        }.mapPoints(p)
        return toView(s, p[0], p[1])
    }

    private fun corners(s: Selected) = s.frame.let {
        listOf(
            turnedPoint(s, it.left, it.top), turnedPoint(s, it.right, it.top),
            turnedPoint(s, it.right, it.bottom), turnedPoint(s, it.left, it.bottom),
        )
    }

    /** The handles that change a typed box's width. */
    private fun sides(s: Selected) = if (s.single == null || s.single.box.picture != null) emptyList() else listOf(
        turnedPoint(s, s.frame.left, s.frame.centerY()), turnedPoint(s, s.frame.right, s.frame.centerY()),
    )

    private fun turner(s: Selected) = turnedPoint(s, s.frame.centerX(), s.frame.bottom + 32 * density / canvas.scale)

    private fun viewBounds(s: Selected): RectF {
        val c = corners(s)
        return RectF(c.minOf { it.x }, c.minOf { it.y }, c.maxOf { it.x }, c.maxOf { it.y })
    }

    private fun handleAt(x: Float, y: Float): Drag? {
        val s = selected ?: return null
        val reach = 24 * density
        fun on(p: PointF) = hypot(x - p.x, y - p.y) < reach
        if (on(turner(s))) return Drag.TURN
        if (corners(s).any(::on)) return Drag.RESIZE
        val ends = sides(s)
        // On a very short box the sides are close to the corners, which come first.
        if (ends.isNotEmpty()) {
            if (on(ends[0])) return Drag.LEFT
            if (on(ends[1])) return Drag.RIGHT
        }
        val at = pagePoint(s.sheet, x, y)
        val p = floatArrayOf(at.x, at.y)
        Matrix().apply {
            setRotate(-Math.toDegrees(s.angle.toDouble()).toFloat(), s.frame.centerX(), s.frame.centerY())
        }.mapPoints(p)
        // A thin line still needs room to be dragged by.
        val room = RectF(s.frame).apply { inset(-8 * density / canvas.scale, -8 * density / canvas.scale) }
        return if (room.contains(p[0], p[1])) Drag.MOVE else null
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
                val box = corners(s)
                val nearest = box.indices.minBy { hypot(x - box[it].x, y - box[it].y) }
                val opposite = box[(nearest + 2) % 4]
                pivot.set(pagePoint(s.sheet, opposite.x, opposite.y))
            } else pivot.set(s.frame.centerX(), s.frame.centerY())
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
        } else if (kind == Drag.LEFT || kind == Drag.RIGHT) {
            widen(x, y, kind == Drag.RIGHT)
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
                else -> {
                    var turn = atan2(to.y - pivot.y, to.x - pivot.x) - atan2(from.y - pivot.y, from.x - pivot.x)
                    // Close to level or upright means level or upright.
                    val quarter = (PI / 2).toFloat()
                    val total = s.angle + turn
                    val nearest = Math.round(total / quarter) * quarter
                    if (abs(total - nearest) < SNAP) turn = nearest - s.angle
                    Affine.turn(turn, pivot.x, pivot.y)
                }
            }
        }
        canvas.redraw()
    }

    /** The opposite side stays where it is, however the box is turned. */
    private fun widen(x: Float, y: Float, right: Boolean) {
        val s = selected ?: return
        val item = s.single ?: return
        val at = pagePoint(s.sheet, x, y)
        val local = item.unturned(at.x, at.y)
        val frame = item.frame
        val width = maxOf(MIN_BOX, if (right) local[0] - frame.left else frame.right - local[0])
        val left = if (right) frame.left else frame.right - width
        val height = TextItem(item.box.copy(width = width)).frame.height()
        // The new middle, found on the unturned box and carried round with it.
        val middle = floatArrayOf(left + width / 2, frame.top + height / 2)
        Matrix().apply {
            setRotate(Math.toDegrees(item.box.angle.toDouble()).toFloat(), frame.centerX(), frame.centerY())
        }.mapPoints(middle)
        widened = TextItem(item.box.copy(x = middle[0] - width / 2, y = middle[1] - height / 2, width = width))
    }

    fun up(cancelled: Boolean) {
        val kind = drag ?: return
        drag = null
        canvas.removeCallbacks(longPress)
        val s = selected
        when {
            kind == Drag.LOOP -> {
                if (!cancelled && moved) pick() else if (!cancelled) pickAt(startX, startY)
                loop.clear()
            }
            kind == Drag.PASTE -> {}
            s != null && moved -> {
                val wider = widened
                if (cancelled) putBack(s) else if (wider != null) {
                    putBack(s)
                    replace(s, emptyList(), listOf(wider.box.copy(id = canvas.newId())))
                } else commit(s)
            }
        }
        widened = null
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
            s.texts.map { it.box.transformed(change, canvas.newId(), height = it.frame.height()) },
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
     * Selects the object at (x, y) in the view: a shape by its line (anywhere inside
     * if filled), or a picture or typed box. [near] is how close to a line counts, in
     * dp; [boxes] false leaves pictures and typed boxes alone. [except] is ignored.
     */
    fun pickAt(x: Float, y: Float, near: Float = 12f, boxes: Boolean = true, except: Long = 0): Boolean {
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
                d.hitBy(px, py, px, py, radius) || (d.tool == Tool.SHAPE_FILL && inside(line(d), px, py))
                )
        }.minByOrNull { it.bounds.width() * it.bounds.height() }
        val box = if (hit != null || !boxes) null else sheet.texts.values.lastOrNull { it.contains(px, py) }
        if (hit == null && box == null) return false
        clear()
        // A shape's fill and its outline have the same corners and go together.
        val whole = if (hit == null) emptyList() else {
            val corners = line(hit.data)
            items.values.filter { it.data.tool.isShape && line(it.data).contentEquals(corners) }
        }
        selected = Selected(sheet, whole, listOfNotNull(box))
        layout()
        canvas.redraw()
        return true
    }

    /** Selects one box already on a page, such as a picture just put there. */
    fun select(sheet: Sheet, id: Long) {
        val item = sheet.texts.values.firstOrNull { it.box.id == id }
        val shape = sheet.items?.values?.filter { it.data.id == id }.orEmpty()
        if (item == null && shape.isEmpty()) return
        clear()
        selected = Selected(sheet, shape, listOfNotNull(item))
        layout()
        canvas.redraw()
    }

    fun clear() {
        canvas.removeCallbacks(longPress)
        if (drag != null && moved && drag != Drag.LOOP) selected?.let(::putBack)
        drag = null
        widened = null
        loop.clear()
        pasteAt = null
        val had = selected != null
        selected = null
        layout()
        if (had) canvas.redraw()
    }

    private fun copy(s: Selected) {
        // A typed box's words can also be pasted into other apps.
        s.single?.box?.takeIf { it.picture == null }?.let {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, it.text))
        }
        Clipboard.strokes = s.strokes.map { it.data }.sortedWith(drawingOrder)
        Clipboard.texts = s.texts.map { it.box }.sortedWith(textOrder)
        Clipboard.x = s.bounds.centerX()
        Clipboard.y = s.bounds.centerY()
    }

    /** Deletes what is selected. */
    fun delete() {
        selected?.let(::delete)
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

    /** Words for a picture, spoken by a screen reader and found by search. */
    private fun describe(s: Selected, item: TextItem) {
        val field = EditText(context).apply {
            setText(item.box.text)
            setHint(R.string.describe_hint)
            textDirection = android.view.View.TEXT_DIRECTION_FIRST_STRONG
            setSelection(length())
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.describe)
            .setView(FrameLayout(context).apply {
                setPadding(context.dp(20), context.dp(8), context.dp(20), 0)
                addView(field)
            })
            .setPositiveButton(R.string.save) { _, _ ->
                val text = field.text.toString().trim()
                if (text != item.box.text) replace(s, emptyList(), listOf(item.box.copy(id = canvas.newId(), text = text)))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** A quarter turn about the middle. */
    private fun rotate(s: Selected, item: TextItem) {
        val picture = item.box.picture ?: return
        val width = item.frame.height()
        val height = item.frame.width()
        val next = item.box.copy(
            id = canvas.newId(), width = width,
            x = item.frame.centerX() - width / 2, y = item.frame.centerY() - height / 2,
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
            val frame = item.frame
            val full = frame.width() / (before[2] - before[0])
            val tall = frame.height() / (before[3] - before[1])
            val width = full * (after[2] - after[0])
            val height = tall * (after[3] - after[1])
            val middle = floatArrayOf(
                frame.left + full * (after[0] - before[0]) + width / 2,
                frame.top + tall * (after[1] - before[1]) + height / 2,
            )
            Matrix().apply {
                setRotate(Math.toDegrees(item.box.angle.toDouble()).toFloat(), frame.centerX(), frame.centerY())
            }.mapPoints(middle)
            replace(
                s, emptyList(),
                listOf(
                    item.box.copy(
                        id = canvas.newId(), picture = next, width = width,
                        x = middle[0] - width / 2, y = middle[1] - height / 2,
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
        } else if (s.single != null && s.single.box.picture == null) listOf(
            R.string.edit to {
                val item = s.single
                clear()
                onEditText(s.sheet, item)
            },
            R.string.style to { onStyle(s.single.box) },
            R.string.copy to { copy(s); clear() },
            R.string.duplicate to { add(s.sheet, emptyList(), listOf(s.single.box), Affine.move(16f, 16f)) },
            R.string.to_front to { restack(s, s.single, true) },
            R.string.to_back to { restack(s, s.single, false) },
            R.string.delete to { delete(s) },
        ) else if (picture != null) listOf(
            R.string.describe to { describe(s, picture) },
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
            paintPage(c, widened?.let(::listOf) ?: s.texts, s.strokes)
            c.restore()
            return
        }
        val box = corners(s)
        path.rewind()
        path.moveTo(box[0].x, box[0].y)
        for (i in 1..3) path.lineTo(box[i].x, box[i].y)
        path.close()
        c.drawPath(path, outline)
        val turn = turner(s)
        c.drawLine((box[2].x + box[3].x) / 2, (box[2].y + box[3].y) / 2, turn.x, turn.y, rim)
        c.drawCircle(turn.x, turn.y, 10 * density, solid)
        for (p in box + sides(s)) {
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
