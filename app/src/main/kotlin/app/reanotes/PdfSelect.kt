/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import android.annotation.TargetApi
import app.reanotes.core.Edit
import app.reanotes.core.STRIDE
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import java.util.concurrent.Executors
import kotlin.math.hypot

private const val YELLOW = 0x66FFD60A
private const val RED = 0xFFB3261E.toInt()
private const val BLUE = 0xFF1D4E89.toInt()

/**
 * Selecting a PDF's own text, with Android's PDF engine (Android 15 on), and
 * marking it. Positions are in points on the selection's page.
 */
@Suppress("RtlHardcoded")
class PdfSelect(private val canvas: CanvasView) {
    private class Selected(val sheet: Sheet, val rects: List<RectF>, val text: String, val from: Point, val to: Point)

    private val context = canvas.context
    private val density = context.resources.displayMetrics.density
    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var selected: Selected? = null
    /** The end being dragged: the end that stays put. */
    private var anchor: Point? = null
    /** Counts requests, so that an answer overtaken by another is dropped. */
    private var request = 0

    val active get() = selected != null
    val dragging get() = anchor != null

    private val bar = LinearLayout(context).apply {
        setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
        background = context.rounded(Color.WHITE, 14, LINE)
        elevation = context.dp(6).toFloat()
        visibility = View.GONE
        isClickable = true
        for ((label, run) in listOf<Pair<Int, () -> Unit>>(
            R.string.highlight to { mark(Tool.TEXT_HIGHLIGHT, YELLOW) },
            R.string.underline to { mark(Tool.UNDERLINE, BLUE) },
            R.string.strike_out to { mark(Tool.STRIKE_OUT, RED) },
            R.string.copy to { copy() },
        )) {
            addView(
                context.text(context.getString(label), 15f).apply {
                    gravity = Gravity.CENTER
                    minWidth = context.dp(64)
                    setPadding(context.dp(12), 0, context.dp(12), 0)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { run() }
                },
                -2, context.dp(48),
            )
        }
    }

    init {
        canvas.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
    }

    fun owns(x: Float, y: Float) = bar.visibility == View.VISIBLE &&
        x >= bar.x && x < bar.x + bar.width && y >= bar.y && y < bar.y + bar.height

    /** A long press: selects the word there, if the PDF has text. */
    fun press(x: Float, y: Float) {
        val (sheet, at) = locate(x, y) ?: return
        if (Build.VERSION.SDK_INT < 35) {
            Toast.makeText(context, R.string.select_needs_15, Toast.LENGTH_LONG).show()
            return
        }
        select(sheet, at, at)
    }

    private fun locate(x: Float, y: Float): Pair<Sheet, Point>? {
        val p = floatArrayOf(x, y).also { canvas.viewToPage.mapPoints(it) }
        val sheet = canvas.sheets.firstOrNull { it.page.pdf != null && it.area.contains(p[0], p[1]) } ?: return null
        return sheet to Point((p[0] - sheet.area.left).toInt(), (p[1] - sheet.area.top).toInt())
    }

    private fun select(sheet: Sheet, from: Point, to: Point) {
        if (Build.VERSION.SDK_INT >= 35) request(sheet, from, to)
    }

    @TargetApi(35)
    private fun request(sheet: Sheet, from: Point, to: Point) {
        val ref = sheet.page.pdf ?: return
        val mine = ++request
        worker.execute {
            val found = runCatching {
                Pdf.with(ref.doc) { renderer ->
                    renderer.openPage(ref.index).use { page ->
                        val selection = page.selectContent(SelectionBoundary(from), SelectionBoundary(to))
                            ?: return@use null
                        val contents = selection.selectedTextContents
                        val rects = contents.flatMap { it.bounds }
                        if (rects.isEmpty()) null else Selected(
                            sheet, rects, contents.joinToString("\n") { it.text },
                            selection.start.point ?: Point(rects.first().left.toInt(), rects.first().centerY().toInt()),
                            selection.stop.point ?: Point(rects.last().right.toInt(), rects.last().centerY().toInt()),
                        )
                    }
                }
            }.onFailure { Log.e("ReaNotes", "selection failed", it) }.getOrNull()
            ui.post {
                if (mine != request) return@post
                // While dragging, an empty answer (a gap between words) keeps the last one.
                if (found != null || anchor == null) selected = found
                layout()
                canvas.redraw()
            }
        }
    }

    // The round handles under the first and last line.

    private fun handles(s: Selected): List<PointF> {
        val first = s.rects.first()
        val last = s.rects.last()
        val points = floatArrayOf(
            s.sheet.area.left + first.left, s.sheet.area.top + first.bottom,
            s.sheet.area.left + last.right, s.sheet.area.top + last.bottom,
        )
        canvas.pageToView.mapPoints(points)
        return listOf(PointF(points[0], points[1] + 8 * density), PointF(points[2], points[3] + 8 * density))
    }

    /** Starts dragging a handle, if one is there. */
    fun grab(x: Float, y: Float): Boolean {
        val s = selected ?: return false
        val (start, stop) = handles(s)
        anchor = when {
            hypot(x - stop.x, y - stop.y) < 28 * density -> s.rects.first().let { Point(it.left.toInt() + 1, it.centerY().toInt()) }
            hypot(x - start.x, y - start.y) < 28 * density -> s.rects.last().let { Point(it.right.toInt() - 1, it.centerY().toInt()) }
            else -> return false
        }
        bar.visibility = View.GONE
        return true
    }

    fun drag(x: Float, y: Float) {
        val from = anchor ?: return
        val sheet = selected?.sheet ?: return
        // A little above the finger, which is on the handle below the line.
        val p = floatArrayOf(x, y - 20 * density).also { canvas.viewToPage.mapPoints(it) }
        select(sheet, from, Point((p[0] - sheet.area.left).toInt(), (p[1] - sheet.area.top).toInt()))
    }

    fun release() {
        anchor = null
        layout()
    }

    fun clear() {
        request++
        anchor = null
        if (selected == null) return
        selected = null
        layout()
        canvas.redraw()
    }

    fun layout() {
        val s = selected
        if (s == null || anchor != null || s.sheet !in canvas.sheets) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        bar.measure(0, 0)
        val area = RectF(s.rects.first())
        s.rects.forEach { area.union(it) }
        area.offset(s.sheet.area.left, s.sheet.area.top)
        canvas.pageToView.mapRect(area)
        val w = bar.measuredWidth
        val above = area.top - bar.measuredHeight - 12 * density
        bar.translationX = (area.centerX() - w / 2f).coerceIn(0f, maxOf(0f, (canvas.width - w).toFloat()))
        bar.translationY = if (above >= 0) above
        else minOf(area.bottom + 32 * density, (canvas.height - bar.measuredHeight).toFloat())
    }

    private fun mark(tool: Tool, color: Int) {
        val s = selected ?: return
        val samples = FloatArray(s.rects.size * 2 * STRIDE)
        s.rects.forEachIndexed { i, r ->
            val o = i * 2 * STRIDE
            samples[o] = r.left
            samples[o + 1] = r.top
            samples[o + STRIDE] = r.right
            samples[o + STRIDE + 1] = r.bottom
        }
        val edit = Edit(listOf(StrokeData(canvas.newId(), tool, color, 0f, samples)), emptyList(), s.sheet.page.id)
        canvas.apply(edit)
        canvas.edited(edit)
        clear()
    }

    private fun copy() {
        val s = selected ?: return
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, s.text))
        clear()
    }

    private val wash = Paint().apply { color = 0x553B82F6 }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }

    fun draw(c: Canvas) {
        val s = selected ?: return
        c.save()
        c.concat(canvas.pageToView)
        c.translate(s.sheet.area.left, s.sheet.area.top)
        s.rects.forEach { c.drawRect(it, wash) }
        c.restore()
        handles(s).forEach { c.drawCircle(it.x, it.y, 8 * density, knob) }
    }
}
