/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.reanotes.core.Edit
import app.reanotes.core.Font
import app.reanotes.core.ListKind
import app.reanotes.core.TextBox
import app.reanotes.core.fitted
import app.reanotes.core.textOrder
import kotlin.math.abs
import kotlin.math.hypot

private const val MIN_WIDTH = 60f // points
private const val NEW_WIDTH = 300f

/**
 * Everything about text boxes on the page: making, selecting, moving, resizing
 * and editing them. All positions kept here are in points on the box's page.
 */
@SuppressLint("RtlHardcoded")
class TextTool(private val canvas: CanvasView) {
    private val context: Context = canvas.context
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val prefs = context.getSharedPreferences("text", Context.MODE_PRIVATE)

    /** The editor's cursor or styles changed, or editing began or ended (null). */
    var onState: (TextState?) -> Unit = {}
    /** The user asked for all the style options of a selected box. */
    var onStyle: (TextBox) -> Unit = {}

    var editor: TextEditor? = null
        private set
    private var editing: Sheet? = null
    private var original: TextItem? = null

    private var selected: TextItem? = null
    private var selectedSheet: Sheet? = null

    val editingPage get() = editing?.page?.id
    val active get() = editor != null || selected != null

    // The drag in progress.
    private enum class Drag { NONE, NEW, MOVE, LEFT, RIGHT }
    private var drag = Drag.NONE
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var dx = 0f
    private var preview: TextItem? = null
    private var dragSheet: Sheet? = null

    private val bar = LinearLayout(context).apply {
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = context.rounded(Color.WHITE, 14, LINE)
        elevation = dp(6).toFloat()
        visibility = LinearLayout.GONE
        isClickable = true
        for ((label, run) in listOf<Pair<Int, () -> Unit>>(
            R.string.edit to { edit() },
            R.string.copy to { copy() },
            R.string.duplicate to { duplicate() },
            R.string.style to { selected?.let { onStyle(it.box) } },
            R.string.delete to { delete() },
        )) {
            addView(
                context.text(context.getString(label), 15f, if (label == R.string.delete) DANGER else INK).apply {
                    gravity = Gravity.CENTER
                    minWidth = dp(64)
                    setPadding(dp(12), 0, dp(12), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { run() }
                } as TextView,
                -2, dp(48),
            )
        }
    }

    init {
        canvas.addView(bar, fromLeft())
    }

    private fun dp(v: Int) = context.dp(v)

    /** Placed by translation from the left edge, in right-to-left interfaces too. */
    private fun fromLeft() = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT)

    // Finding things.

    private fun boxAt(sheet: Sheet, x: Float, y: Float): TextItem? =
        sheet.texts.values.lastOrNull { it.box.picture == null && it.bounds.contains(x, y) }

    /** A page and a point on it, from a point in the view. */
    private fun locate(viewX: Float, viewY: Float): Triple<Sheet, Float, Float>? {
        val p = floatArrayOf(viewX, viewY).also { canvas.viewToPage.mapPoints(it) }
        val sheet = canvas.sheets.firstOrNull { it.area.contains(p[0], p[1]) && it.items != null } ?: return null
        return Triple(sheet, p[0] - sheet.area.left, p[1] - sheet.area.top)
    }

    private fun inView(sheet: Sheet, box: RectF) = RectF(box).apply {
        offset(sheet.area.left, sheet.area.top)
        canvas.pageToView.mapRect(this)
    }

    /** Whether a touch belongs to the editor or the action bar rather than the page. */
    fun owns(x: Float, y: Float, finger: Boolean, textTool: Boolean): Boolean {
        if (bar.visibility == LinearLayout.VISIBLE && x >= bar.x && x < bar.x + bar.width &&
            y >= bar.y && y < bar.y + bar.height
        ) return true
        val e = editor ?: return false
        val inside = x >= e.x && x < e.x + e.width * e.scaleX && y >= e.y && y < e.y + e.height * e.scaleY
        return inside && (finger || textTool)
    }

    /** Whether a drag starting here moves or resizes the selection. */
    fun grabs(x: Float, y: Float): Boolean {
        val item = selected ?: return false
        val r = inView(selectedSheet ?: return false, item.bounds)
        r.inset(-dp(20).toFloat(), -dp(4).toFloat())
        return r.contains(x, y)
    }

    // Gestures, from the pencil or a finger.

    fun down(x: Float, y: Float) {
        moved = false
        downX = x
        downY = y
        dx = 0f
        preview = null
        val item = selected
        if (item != null && grabs(x, y)) {
            val r = inView(selectedSheet!!, item.bounds)
            drag = when {
                abs(x - r.left) < dp(20) -> Drag.LEFT
                abs(x - r.right) < dp(20) -> Drag.RIGHT
                else -> Drag.MOVE
            }
            dragSheet = selectedSheet
        } else {
            drag = Drag.NEW
            dragSheet = locate(x, y)?.first
        }
    }

    fun move(x: Float, y: Float) {
        if (!moved && hypot(x - downX, y - downY) < slop) return
        val first = !moved
        moved = true
        dx = (x - downX) / canvas.scale
        val dy = (y - downY) / canvas.scale
        val item = selected
        val sheet = dragSheet ?: return
        if (drag != Drag.NEW && item != null) {
            val box = item.box
            val page = sheet.page
            val next = when (drag) {
                Drag.MOVE -> box.copy(
                    x = (box.x + dx).coerceIn(-box.width / 2, page.width - box.width / 2),
                    y = (box.y + dy).coerceIn(0f, page.height - 12),
                )
                Drag.LEFT -> {
                    val width = maxOf(MIN_WIDTH, box.width - dx)
                    box.copy(x = box.x + box.width - width, width = width)
                }
                else -> box.copy(width = maxOf(MIN_WIDTH, box.width + dx))
            }
            preview = TextItem(next)
            // Lift it out of the page once, then draw it live.
            if (first) hide(sheet, item)
            placeBar()
        }
        canvas.redraw()
    }

    fun up(cancelled: Boolean) {
        val kind = drag
        drag = Drag.NONE
        val sheet = dragSheet
        val item = selected
        val next = preview
        preview = null
        if (cancelled) {
            if (next != null && sheet != null && item != null) show(sheet, item)
        } else if (!moved) {
            tap(downX, downY)
        } else if (kind == Drag.NEW) {
            // Dragging across empty page sets the width of a new box.
            val at = locate(downX, downY)
            if (at != null && editor == null && dx > MIN_WIDTH / 2) {
                select(null, null)
                create(at.first, at.second, at.third, maxOf(MIN_WIDTH, dx))
            }
        } else if (next != null && sheet != null && item != null) {
            replace(sheet, item, next.box)
        }
        placeBar()
        canvas.redraw()
    }

    private fun tap(x: Float, y: Float) {
        if (editor != null) return commit()
        val at = locate(x, y)
        if (at == null) return select(null, null)
        val (sheet, px, py) = at
        val hit = boxAt(sheet, px, py)
        val tick = hit?.checkboxAt(px, py)
        when {
            hit != null && tick != null -> tickBox(sheet, hit, tick)
            hit != null && hit === selected -> edit()
            hit != null -> select(sheet, hit)
            selected != null -> select(null, null)
            else -> create(sheet, px, py, null)
        }
    }

    /** A finger double tap with any tool edits the box under it. */
    fun doubleTap(x: Float, y: Float): Boolean {
        if (editor != null) return false
        val (sheet, px, py) = locate(x, y) ?: return false
        val hit = boxAt(sheet, px, py) ?: return false
        commit()
        select(sheet, hit)
        edit()
        return true
    }

    private fun tickBox(sheet: Sheet, item: TextItem, paragraph: Int) {
        val lists = fitted(item.box.lists, item.box.text).toMutableList()
        lists[paragraph] = if (lists[paragraph] == ListKind.CHECK) ListKind.CHECKED else ListKind.CHECK
        replace(sheet, item, item.box.copy(lists = lists))
    }

    // Selection.

    private fun select(sheet: Sheet?, item: TextItem?) {
        selected = item
        selectedSheet = sheet
        placeBar()
        canvas.redraw()
    }

    private fun placeBar() {
        val item = preview ?: selected
        val sheet = selectedSheet
        if (item == null || sheet == null || editor != null) {
            bar.visibility = LinearLayout.GONE
            return
        }
        bar.visibility = LinearLayout.VISIBLE
        bar.measure(0, 0)
        val r = inView(sheet, item.bounds)
        val w = bar.measuredWidth
        val above = r.top - bar.measuredHeight - dp(12)
        bar.translationX = (r.centerX() - w / 2f).coerceIn(0f, maxOf(0f, (canvas.width - w).toFloat()))
        bar.translationY = if (above >= 0) above else minOf(r.bottom + dp(12), (canvas.height - bar.measuredHeight).toFloat())
    }

    /** The page moved or zoomed, or its contents changed. */
    fun layout() {
        placeBar()
        val e = editor ?: return
        val sheet = editing ?: return
        val box = e.box
        val at = floatArrayOf(sheet.area.left + box.x, sheet.area.top + box.y).also { canvas.pageToView.mapPoints(it) }
        e.pivotX = 0f
        e.pivotY = 0f
        e.scaleX = canvas.scale / UNITS
        e.scaleY = canvas.scale / UNITS
        e.translationX = at[0]
        e.translationY = at[1]
    }

    /** Drops a selection whose box an undo or a reload has taken away. */
    fun prune() {
        val item = selected ?: return
        val sheet = selectedSheet ?: return
        if (sheet !in canvas.sheets || sheet.texts[item.box] !== item) select(null, null)
    }

    // Changing boxes.

    private fun hide(sheet: Sheet, item: TextItem) {
        sheet.texts.remove(item.box)
        canvas.changed(sheet, RectF(item.bounds))
    }

    private fun show(sheet: Sheet, item: TextItem) {
        sheet.texts[item.box] = item
        canvas.changed(sheet, RectF(item.bounds))
    }

    /** [old] becomes [next], as one undoable edit. [old] may already be off the page. */
    private fun replace(sheet: Sheet, old: TextItem, next: TextBox) {
        val item = TextItem(next.copy(id = canvas.newId(), order = old.box.order))
        hide(sheet, old)
        show(sheet, item)
        canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, listOf(item.box), listOf(old.box)))
        if (selected === old) select(sheet, item)
    }

    fun restyle(change: TextBox) {
        remember(change)
        val e = editor
        if (e != null) {
            e.restyle(change)
            layout()
            return
        }
        val item = selected ?: return
        val sheet = selectedSheet ?: return
        // A whole-box colour replaces colours given to single words.
        val spans = if (change.color != item.box.color) {
            change.spans.filter { it.mark != app.reanotes.core.Mark.COLOR }
        } else change.spans
        replace(sheet, item, change.copy(spans = spans))
    }

    private fun duplicate() {
        val item = selected ?: return
        val sheet = selectedSheet ?: return
        val id = canvas.newId()
        val copy = TextItem(item.box.copy(id = id, order = id, x = item.box.x + 16, y = item.box.y + 16))
        show(sheet, copy)
        canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, listOf(copy.box)))
        select(sheet, copy)
    }

    private fun delete() {
        val item = selected ?: return
        val sheet = selectedSheet ?: return
        select(null, null)
        hide(sheet, item)
        canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, removedText = listOf(item.box)))
    }

    private fun copy() {
        val item = selected ?: return
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(null, item.box.text))
        select(null, null)
    }

    // Editing.

    private fun create(sheet: Sheet, x: Float, y: Float, width: Float?) {
        val page = sheet.page
        val w = width ?: minOf(NEW_WIDTH, maxOf(MIN_WIDTH * 2, page.width - x - 12))
        val settings = Settings(context)
        val size = settings.textSize.takeIf { it > 0 }?.toFloat() ?: prefs.getFloat("size", 14f)
        // The tap lands in the middle of the first line.
        val top = (y - size * 0.7f - PAD_Y / UNITS).coerceAtLeast(0f)
        val left = x.coerceIn(0f, maxOf(0f, page.width - w))
        val rtl = context.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
        val box = TextBox(
            0, 0, if (rtl && width == null) (x - w).coerceAtLeast(0f) else left, top, w, "",
            font = Font.entries.getOrElse(settings.font.takeIf { it >= 0 } ?: prefs.getInt("font", 0)) { Font.SANS },
            size = size,
            color = prefs.getInt("color", INK),
            background = prefs.getInt("background", 0),
            rtl = rtl,
        )
        open(sheet, null, box)
    }

    private fun remember(box: TextBox) = prefs.edit()
        .putInt("font", box.font.ordinal).putFloat("size", box.size)
        .putInt("color", box.color).putInt("background", box.background).apply()

    private fun edit() {
        val item = selected ?: return
        val sheet = selectedSheet ?: return
        select(null, null)
        hide(sheet, item)
        open(sheet, item, item.box)
    }

    private fun open(sheet: Sheet, from: TextItem?, box: TextBox) {
        val e = TextEditor(context, box)
        editor = e
        editing = sheet
        original = from
        e.onState = { onState(e.state()) }
        e.onCaret = { canvas.showCaret() }
        canvas.addView(e, fromLeft())
        layout()
        e.showKeyboard()
        onState(e.state())
    }

    /** Ends editing and keeps what was typed. A box left empty is removed. */
    fun commit() {
        val e = editor ?: return
        val sheet = editing ?: return
        val old = original
        editor = null
        editing = null
        original = null
        val now = e.result()
        e.hideKeyboard()
        canvas.removeView(e)
        canvas.keyboardClosed()
        val blank = now.text.all { it.isWhitespace() || it == app.reanotes.core.LRM || it == app.reanotes.core.RLM }
        when {
            blank -> if (old != null) {
                canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, removedText = listOf(old.box)))
            }
            old != null && now == old.box -> show(sheet, old)
            else -> {
                val id = canvas.newId()
                val item = TextItem(now.copy(id = id, order = old?.box?.order ?: id))
                show(sheet, item)
                canvas.edited(
                    Edit(emptyList(), emptyList(), sheet.page.id, listOf(item.box), listOfNotNull(old?.box)),
                )
            }
        }
        onState(null)
        canvas.redraw()
    }

    /** Ends editing and drops any selection. */
    fun finish() {
        commit()
        select(null, null)
    }

    fun styleTarget(): TextBox? = editor?.box ?: selected?.box

    // Drawing on top of the page.

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ACCENT
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6 * density, 4 * density), 0f)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ACCENT
        strokeWidth = 2 * density
    }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    fun draw(c: Canvas) {
        val sheet = dragSheet
        if (drag == Drag.NEW && moved && sheet != null && editor == null && dx > 0) {
            c.drawRect(downX, downY - 12 * density, downX + dx * canvas.scale, downY + 24 * density, outline)
        }
        val item = preview ?: selected ?: return
        val on = selectedSheet ?: return
        preview?.let {
            c.save()
            c.concat(canvas.pageToView)
            c.translate(on.area.left, on.area.top)
            it.draw(c)
            c.restore()
        }
        val r = inView(on, item.bounds)
        c.drawRect(r, outline)
        for (x in floatArrayOf(r.left, r.right)) {
            c.drawCircle(x, r.centerY(), 8 * density, white)
            c.drawCircle(x, r.centerY(), 8 * density, ring)
        }
    }
}

/** Tells a finger double tap apart from panning and from a resting hand. */
class DoubleTap(
    context: Context,
    private val wanted: Int = MotionEvent.TOOL_TYPE_FINGER,
    /** How far apart the two taps may be, in pixels. */
    private val apart: Int = ViewConfiguration.get(context).scaledDoubleTapSlop,
) {
    private val config = ViewConfiguration.get(context)
    private var downTime = 0L
    private var x = 0f
    private var y = 0f
    private var clean = false
    private var lastTime = 0L
    private var lastX = 0f
    private var lastY = 0f

    /** True when [event] is the lift that completes a double tap. */
    fun feed(event: MotionEvent): Boolean {
        val ours = event.getToolType(event.actionIndex) == wanted
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clean = ours
                downTime = event.eventTime
                x = event.x
                y = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> clean = false
            MotionEvent.ACTION_MOVE ->
                if (hypot(event.x - x, event.y - y) > config.scaledTouchSlop) clean = false
            MotionEvent.ACTION_UP -> {
                if (!clean || event.eventTime - downTime > 250 || event.flags and MotionEvent.FLAG_CANCELED != 0) {
                    return false
                }
                val twice = lastTime != 0L && downTime - lastTime < ViewConfiguration.getDoubleTapTimeout() &&
                    hypot(x - lastX, y - lastY) < apart
                lastTime = if (twice) 0 else event.eventTime
                lastX = x
                lastY = y
                return twice
            }
        }
        return false
    }
}
