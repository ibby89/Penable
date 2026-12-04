/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import kotlin.math.abs

/** Maps page to view: `view = page * scale + offset`. */
class Viewport(pageWidth: Float, pageHeight: Float, private val margin: Float = 0f) {
    /** Size of the content: one page, or a column of them. */
    var pageWidth = pageWidth
        private set
    var pageHeight = pageHeight
        private set
    var scale = 1f
        private set
    var offsetX = 0f
        private set
    var offsetY = 0f
        private set
    /** Height at the bottom of the view that is hidden, by the keyboard, and may be scrolled past. */
    var bottomInset = 0f
        set(value) {
            field = value
            clamp()
        }
    private var width = 0f
    private var height = 0f
    private var fit = 1f
    /** The zoom before the last return to fitting the width. */
    private var before = 0f

    /**
     * Zooms to fit the width, or, if it already does, back to the zoom it had before.
     * The page point under (focusX, focusY) stays put.
     */
    fun toggleFit(focusX: Float, focusY: Float) {
        val target = if (abs(scale - fit) > fit * 0.01f) {
            before = scale
            fit
        } else if (before > 0f) before else return
        transform(focusX, focusY, target / scale, 0f, 0f)
    }

    /** Fits the page width to the view. */
    fun resize(viewWidth: Float, viewHeight: Float) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        width = viewWidth
        height = viewHeight
        fit = ((width - 2 * margin) / pageWidth).coerceAtLeast(0.01f)
        scale = fit
        offsetX = (width - pageWidth * scale) / 2
        offsetY = margin
        clamp()
    }

    /** The content changed size. The zoom relative to fitting its width is kept. */
    fun setContent(contentWidth: Float, contentHeight: Float) {
        if (contentWidth == pageWidth && contentHeight == pageHeight) return
        val zoom = scale / fit
        val widthChanged = contentWidth != pageWidth
        pageWidth = contentWidth
        pageHeight = contentHeight
        if (width == 0f) return
        if (widthChanged) {
            val top = (margin - offsetY) / scale
            fit = ((width - 2 * margin) / pageWidth).coerceAtLeast(0.01f)
            scale = fit * zoom
            offsetX = (width - pageWidth * scale) / 2
            offsetY = margin - top * scale
        }
        clamp()
    }

    /** Puts content position [y] at the top of the view. */
    fun scrollTo(y: Float) {
        offsetY = margin - y * scale
        clamp()
    }

    /** Goes back to an earlier zoom and position. */
    fun restore(oldScale: Float, x: Float, y: Float) {
        scale = oldScale
        offsetX = x
        offsetY = y
        clamp()
    }

    /** Zooms by [factor] keeping the page point under (focusX, focusY) still, then pans. */
    fun transform(focusX: Float, focusY: Float, factor: Float, panX: Float, panY: Float) {
        val next = (scale * factor).coerceIn(fit * MIN_ZOOM, fit * MAX_ZOOM)
        val applied = next / scale
        offsetX = focusX - (focusX - offsetX) * applied + panX
        offsetY = focusY - (focusY - offsetY) * applied + panY
        scale = next
        clamp()
    }

    private fun clamp() {
        offsetX = clampAxis(offsetX, pageWidth * scale, width)
        offsetY = clampAxis(offsetY, pageHeight * scale, height, bottomInset)
    }

    /** A page smaller than the view is centred; a larger one cannot leave a gap beyond the margin. */
    private fun clampAxis(offset: Float, page: Float, view: Float, extra: Float = 0f) =
        if (page + 2 * margin <= view) {
            val centred = (view - page) / 2
            offset.coerceIn(centred - extra, centred)
        } else offset.coerceIn(view - page - margin - extra, margin)

    private companion object {
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 8f
    }
}
