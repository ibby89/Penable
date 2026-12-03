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

/** Draws a page's paper in page coordinates. */
class PaperDrawing {
    private val white = Paint().apply { color = Color.WHITE }
    private val line = Paint().apply { color = Color.rgb(0xDC, 0xE3, 0xEA) }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0xA6, 0xB2, 0xBF)
        strokeWidth = 1.6f
        strokeCap = Paint.Cap.ROUND
    }

    fun draw(canvas: Canvas, page: Page) {
        val w = page.size.width
        val h = page.size.height
        canvas.drawRect(0f, 0f, w, h, white)
        when (page.paper) {
            Paper.PLAIN -> {}
            Paper.RULED -> rows(SPACING * 3, h - SPACING) { canvas.drawRect(0f, it, w, it + 0.6f, line) }
            Paper.GRID -> {
                rows(SPACING, h) { canvas.drawRect(0f, it, w, it + 0.6f, line) }
                rows(SPACING, w) { canvas.drawRect(it, 0f, it + 0.6f, h, line) }
            }
            Paper.DOTS -> rows(SPACING, h) { y -> rows(SPACING, w) { x -> canvas.drawPoint(x, y, dot) } }
        }
    }

    private inline fun rows(from: Float, until: Float, draw: (Float) -> Unit) {
        var at = from
        while (at < until) {
            draw(at)
            at += SPACING
        }
    }
}
