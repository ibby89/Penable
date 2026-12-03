/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/** Maps page to view: `view = page * scale + offset`. */
class Viewport(val pageWidth: Float, val pageHeight: Float, private val margin: Float = 0f) {
    var scale = 1f
        private set
    var offsetX = 0f
        private set
    var offsetY = 0f
        private set
    private var width = 0f
    private var height = 0f
    private var fit = 1f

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
        offsetY = clampAxis(offsetY, pageHeight * scale, height)
    }

    /** A page smaller than the view is centred; a larger one cannot leave a gap beyond the margin. */
    private fun clampAxis(offset: Float, page: Float, view: Float) =
        if (page + 2 * margin <= view) (view - page) / 2
        else offset.coerceIn(view - page - margin, margin)

    private companion object {
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 8f
    }
}
