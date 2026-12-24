/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import app.penable.core.Edit
import app.penable.core.Font
import app.penable.core.ListKind
import app.penable.core.TextBox
import app.penable.core.fitted
import app.penable.core.textOrder
import kotlin.math.hypot

private const val MIN_WIDTH = 60f // points
private const val NEW_WIDTH = 300f
/** How long typing pauses before what is typed so far is saved. */
private const val DRAFT_AFTER_MS = 2000L

/**
 * Making and editing text boxes. Selecting, moving, resizing and turning them is
 * the selection's job, as for every object. All positions kept here are in points on the box's page.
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
    /** What is saved of the box being typed in, in case the app is stopped before it is closed. */
    private var draft: TextBox? = null
    private val saveDraft = Runnable { saveDraft() }

    /** A tap with the Text tool on something already on the page selects it. */
    var selectAt: (Float, Float) -> Boolean = { _, _ -> false }
    /** The box selected on the page, if one box is all that is selected. */
    var selected: () -> TextBox? = { null }
    var restyleSelected: (TextBox) -> Unit = {}
    var deselect: () -> Boolean = { false }

    val editingPage get() = editing?.page?.id
    val active get() = editor != null

    // The drag in progress.
    private enum class Drag { NONE, NEW }
    private var drag = Drag.NONE
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var dx = 0f
    private var dragSheet: Sheet? = null

    private fun dp(v: Int) = context.dp(v)

    /** Placed by translation from the left edge, in right-to-left interfaces too. */
    private fun fromLeft() = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT)

    // Finding things.

    private fun boxAt(sheet: Sheet, x: Float, y: Float): TextItem? =
        sheet.texts.values.lastOrNull { it.box.picture == null && it.contains(x, y) }

    /** A page and a point on it, from a point in the view. */
    private fun locate(viewX: Float, viewY: Float): Triple<Sheet, Float, Float>? {
        val p = floatArrayOf(viewX, viewY).also { canvas.viewToPage.mapPoints(it) }
        val sheet = canvas.sheets.firstOrNull { it.area.contains(p[0], p[1]) && it.items != null } ?: return null
        return Triple(sheet, p[0] - sheet.area.left, p[1] - sheet.area.top)
    }

    /** Whether a touch belongs to the editor rather than the page. */
    fun owns(x: Float, y: Float, finger: Boolean, textTool: Boolean): Boolean {
        val e = editor ?: return false
        val inside = x >= e.x && x < e.x + e.width * e.scaleX && y >= e.y && y < e.y + e.height * e.scaleY
        return inside && (finger || textTool)
    }

    // Gestures, from the pencil or a finger.

    fun down(x: Float, y: Float) {
        moved = false
        downX = x
        downY = y
        dx = 0f
        drag = Drag.NEW
        dragSheet = locate(x, y)?.first
    }

    fun move(x: Float, y: Float) {
        if (!moved && hypot(x - downX, y - downY) < slop) return
        moved = true
        dx = (x - downX) / canvas.scale
        canvas.redraw()
    }

    fun up(cancelled: Boolean) {
        drag = Drag.NONE
        if (!cancelled && !moved) tap(downX, downY)
        // Dragging across empty page sets the width of a new box.
        else if (!cancelled && editor == null && dx > MIN_WIDTH / 2) {
            deselect()
            locate(downX, downY)?.let { create(it.first, it.second, it.third, maxOf(MIN_WIDTH, dx)) }
        }
        canvas.redraw()
    }

    /** A tap with the Text tool: tick, select, close what is open, or start a new box. */
    fun tap(x: Float, y: Float) {
        if (editor != null) return commit()
        if (tick(x, y) || selectAt(x, y) || deselect()) return
        val (sheet, px, py) = locate(x, y) ?: return
        create(sheet, px, py, null)
    }

    /** Ticks or unticks the checklist box at a point in the view, if there is one. */
    fun tick(x: Float, y: Float): Boolean {
        val (sheet, px, py) = locate(x, y) ?: return false
        val hit = boxAt(sheet, px, py) ?: return false
        val paragraph = hit.checkboxAt(px, py) ?: return false
        deselect()
        tickBox(sheet, hit, paragraph)
        return true
    }

    /** Edits the box under a point in the view, with the cursor there. */
    fun doubleTap(x: Float, y: Float): Boolean {
        if (editor != null) return false
        val (sheet, px, py) = locate(x, y) ?: return false
        val hit = boxAt(sheet, px, py) ?: return false
        deselect()
        val at = hit.unturned(px, py)
        edit(sheet, hit)
        editor?.let { e ->
            e.post {
                val offset = e.getOffsetForPosition((at[0] - hit.box.x) * UNITS, (at[1] - hit.box.y) * UNITS)
                e.setSelection(offset.coerceIn(0, e.length()))
            }
        }
        return true
    }

    private fun tickBox(sheet: Sheet, item: TextItem, paragraph: Int) {
        val lists = fitted(item.box.lists, item.box.text).toMutableList()
        lists[paragraph] = if (lists[paragraph] == ListKind.CHECK) ListKind.CHECKED else ListKind.CHECK
        val next = TextItem(item.box.copy(id = canvas.newId(), lists = lists))
        hide(sheet, item)
        show(sheet, next)
        canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, listOf(next.box), listOf(item.box)))
    }

    /** The page moved or zoomed, or its contents changed. */
    fun layout() {
        val e = editor ?: return
        val sheet = editing ?: return
        val box = e.box
        // A turned box is level while it is typed in.
        val at = floatArrayOf(sheet.area.left + box.x, sheet.area.top + box.y).also { canvas.pageToView.mapPoints(it) }
        e.pivotX = 0f
        e.pivotY = 0f
        e.scaleX = canvas.scale / UNITS
        e.scaleY = canvas.scale / UNITS
        e.translationX = at[0]
        e.translationY = at[1]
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

    fun restyle(change: TextBox) {
        remember(change)
        val e = editor
        if (e != null) {
            e.restyle(change)
            layout()
            return
        }
        val old = selected() ?: return
        // A whole-box colour or size replaces those given to single words.
        val spans = change.spans.filterNot {
            it.mark == app.penable.core.Mark.COLOR && change.color != old.color ||
                it.mark == app.penable.core.Mark.SIZE && change.size != old.size
        }
        restyleSelected(change.copy(spans = spans))
    }

    /** The Style sheet's size row. */
    fun pickSize(size: Float) {
        prefs.edit().putFloat("size", size).apply()
        val e = editor
        if (e != null) {
            e.resize { size }
            layout()
            return
        }
        val old = selected() ?: return
        restyleSelected(old.copy(size = size, spans = old.spans.filter { it.mark != app.penable.core.Mark.SIZE }))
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
            color = prefs.getInt("color", ON_PAGE),
            background = prefs.getInt("background", 0),
            rtl = rtl,
        )
        open(sheet, null, box)
    }

    private fun remember(box: TextBox) = prefs.edit()
        .putInt("font", box.font.ordinal).putFloat("size", box.size)
        .putInt("color", box.color).putInt("background", box.background).apply()

    fun edit(sheet: Sheet, item: TextItem) {
        commit()
        hide(sheet, item)
        open(sheet, item, item.box)
    }

    private fun open(sheet: Sheet, from: TextItem?, box: TextBox) {
        val e = TextEditor(context, box)
        editor = e
        editing = sheet
        original = from
        e.onState = {
            onState(e.state())
            e.removeCallbacks(saveDraft)
            e.postDelayed(saveDraft, DRAFT_AFTER_MS)
        }
        e.onCaret = { canvas.showCaret() }
        canvas.addView(e, fromLeft())
        layout()
        e.showKeyboard()
        onState(e.state())
    }

    private fun isBlank(box: TextBox) =
        box.text.all { it.isWhitespace() || it == app.penable.core.LRM || it == app.penable.core.RLM }

    /** Straight to the page's file, taking the place of the box as it was. Undo knows only the finished box. */
    private fun saveDraft() {
        val now = editor?.result() ?: return
        val page = editing?.page?.id ?: return
        val old = original?.box
        val before = draft ?: old
        if (isBlank(now) || before != null && now == before.copy(id = now.id, order = now.order)) return
        val id = draft?.id ?: canvas.newId()
        val next = now.copy(id = id, order = old?.order ?: id)
        Store.save(Edit(emptyList(), emptyList(), page, listOf(next), listOfNotNull(old.takeIf { draft == null })))
        draft = next
    }

    /** Ends editing and keeps what was typed. A box left empty is removed. */
    fun commit() {
        val e = editor ?: return
        val sheet = editing ?: return
        val old = original
        val saved = draft
        e.removeCallbacks(saveDraft)
        editor = null
        editing = null
        original = null
        draft = null
        val now = e.result()
        e.hideKeyboard()
        canvas.removeView(e)
        canvas.keyboardClosed()
        val blank = isBlank(now)
        // Nothing takes the draft's place, so the file goes back to how it was.
        if (saved != null && (blank || now == old?.box)) {
            Store.save(Edit(emptyList(), emptyList(), sheet.page.id, listOfNotNull(old?.box), listOf(saved)))
        }
        when {
            blank -> if (old != null) {
                canvas.edited(Edit(emptyList(), emptyList(), sheet.page.id, removedText = listOf(old.box)))
            }
            old != null && now == old.box -> show(sheet, old)
            else -> {
                val id = saved?.id ?: canvas.newId()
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

    fun finish() = commit()

    fun styleTarget(): TextBox? = editor?.box ?: selected()

    // Drawing on top of the page.

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ON_PAGE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(6 * density, 4 * density), 0f)
    }
    fun draw(c: Canvas) {
        val sheet = dragSheet
        if (drag == Drag.NEW && moved && sheet != null && editor == null && dx > 0) {
            c.drawRect(downX, downY - 12 * density, downX + dx * canvas.scale, downY + 24 * density, outline)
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
