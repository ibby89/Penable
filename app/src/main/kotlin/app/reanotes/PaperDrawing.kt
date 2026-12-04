/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import app.reanotes.core.Page
import app.reanotes.core.Paper

private const val SPACING = 24f
private const val MM = 72 / 25.4f

/** Draws a page's paper in page coordinates. */
class PaperDrawing {
    private val white = Paint().apply { color = Color.WHITE }
    private val line = Paint().apply { color = Color.rgb(0xDC, 0xE3, 0xEA) }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0xA6, 0xB2, 0xBF)
        strokeWidth = 1.6f
        strokeCap = Paint.Cap.ROUND
    }

    private val feint = Paint().apply { color = Color.rgb(0xBF, 0xD6, 0xEC) }
    private val margin = Paint().apply { color = Color.rgb(0xE8, 0x9A, 0x9A) }
    private val rule = Paint().apply { color = Color.rgb(0xC3, 0xCD, 0xD6) }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x8E, 0x9C, 0xAA)
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x7C, 0x89, 0x96)
        textSize = 8f
    }

    fun draw(canvas: Canvas, page: Page) {
        val w = page.width
        val h = page.height
        canvas.drawRect(0f, 0f, w, h, white)
        // A PDF page brings its own look, drawn over this.
        if (page.pdf != null) return
        when (page.paper) {
            Paper.PLAIN -> {}
            Paper.RULED -> rows(SPACING * 3, h - SPACING) { canvas.drawRect(0f, it, w, it + 0.6f, line) }
            Paper.GRID -> {
                rows(SPACING, h) { canvas.drawRect(0f, it, w, it + 0.6f, line) }
                rows(SPACING, w) { canvas.drawRect(it, 0f, it + 0.6f, h, line) }
            }
            Paper.DOTS -> rows(SPACING, h) { y -> rows(SPACING, w) { x -> canvas.drawPoint(x, y, dot) } }
            Paper.UK_RULED -> {
                rows(25 * MM, h - 8 * MM, 8 * MM) { canvas.drawRect(0f, it, w, it + 0.6f, feint) }
                canvas.drawRect(25 * MM, 0f, 25 * MM + 0.8f, h, margin)
            }
            Paper.UK_SQUARED -> {
                rows(7 * MM, h, 7 * MM) { canvas.drawRect(0f, it, w, it + 0.5f, feint) }
                rows(7 * MM, w, 7 * MM) { canvas.drawRect(it, 0f, it + 0.5f, h, feint) }
                canvas.drawRect(28 * MM, 0f, 28 * MM + 0.8f, h, margin)
            }
            Paper.JP_A -> study(canvas, w, h, 7 * MM)
            Paper.JP_B -> study(canvas, w, h, 6 * MM)
            // Spacings measured from Notability's own PDF exports.
            Paper.NOTABILITY_RULED -> rows(32.125f, h, 32.125f) { canvas.drawRect(0f, it, w, it + 0.8f, line) }
            Paper.NOTABILITY_WIDE -> rows(72f, h, 72f) { canvas.drawRect(0f, it, w, it + 0.8f, line) }
            Paper.NOTABILITY_GRID -> {
                rows(16.1f, h, 32.125f) { canvas.drawRect(0f, it, w, it + 0.6f, line) }
                rows(16.8f, w, 32.2f) { canvas.drawRect(it, 0f, it + 0.6f, h, line) }
            }
        }
    }

    /**
     * Ruled lines with a dot every spacing along them, so that columns and figures
     * can be drawn straight, and a header for the number and date.
     */
    private fun study(canvas: Canvas, w: Float, h: Float, spacing: Float) {
        val top = 22 * MM
        val left = 9 * MM
        val right = w - 9 * MM
        canvas.drawRect(left, 14 * MM, right, 14 * MM + 0.5f, rule)
        canvas.drawText("No.", right - 44 * MM, 12.5f * MM, label)
        canvas.drawText("Date", right - 22 * MM, 12.5f * MM, label)
        var last = top
        rows(top, h - 11 * MM, spacing) { y ->
            canvas.drawRect(left, y, right, y + 0.5f, rule)
            rows(left + spacing, right, spacing) { x -> canvas.drawPoint(x, y + 0.25f, guide) }
            last = y
        }
        // Small marks above and below the dot columns.
        rows(left + 5 * spacing, right, 5 * spacing) { x ->
            canvas.drawPoint(x, top - 2.5f * MM, guide)
            canvas.drawPoint(x, last + 2.5f * MM, guide)
        }
    }

    private inline fun rows(from: Float, until: Float, step: Float = SPACING, draw: (Float) -> Unit) {
        var at = from
        while (at < until) {
            draw(at)
            at += step
        }
    }
}
