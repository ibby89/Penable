/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import kotlin.math.ceil
import kotlin.math.hypot

/** True if an eraser of [radius], swept from (ax,ay) to (bx,by), touches the stroke. */
fun StrokeData.hitBy(ax: Float, ay: Float, bx: Float, by: Float, radius: Float): Boolean {
    if (maxOf(ax, bx) + radius < left || minOf(ax, bx) - radius > right ||
        maxOf(ay, by) + radius < top || minOf(ay, by) - radius > bottom
    ) return false
    if (tool.isMark) {
        return (0 until count - 1 step 2).any { i ->
            touchesRect(ax, ay, bx, by, radius, x(i), y(i), x(i + 1), y(i + 1))
        }
    }
    val reach = radius + size / 2
    if (count == 1) return pointToSegment(x(0), y(0), ax, ay, bx, by) <= reach
    for (i in 1 until count) {
        if (segmentDistance(ax, ay, bx, by, x(i - 1), y(i - 1), x(i), y(i)) <= reach) return true
    }
    return false
}

private fun touchesRect(
    ax: Float, ay: Float, bx: Float, by: Float, radius: Float,
    left: Float, top: Float, right: Float, bottom: Float,
): Boolean {
    if (ax in left..right && ay in top..bottom) return true
    return segmentDistance(ax, ay, bx, by, left, top, right, top) <= radius ||
        segmentDistance(ax, ay, bx, by, left, bottom, right, bottom) <= radius ||
        segmentDistance(ax, ay, bx, by, left, top, left, bottom) <= radius ||
        segmentDistance(ax, ay, bx, by, right, top, right, bottom) <= radius
}

private fun pointToSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
    val dx = bx - ax
    val dy = by - ay
    val len = dx * dx + dy * dy
    val t = if (len == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / len).coerceIn(0f, 1f)
    return hypot(px - (ax + t * dx), py - (ay + t * dy))
}

private fun cross(ox: Float, oy: Float, ax: Float, ay: Float, bx: Float, by: Float) =
    (ax - ox) * (by - oy) - (ay - oy) * (bx - ox)

private fun segmentDistance(
    ax: Float, ay: Float, bx: Float, by: Float,
    cx: Float, cy: Float, dx: Float, dy: Float,
): Float {
    val d1 = cross(cx, cy, dx, dy, ax, ay)
    val d2 = cross(cx, cy, dx, dy, bx, by)
    val d3 = cross(ax, ay, bx, by, cx, cy)
    val d4 = cross(ax, ay, bx, by, dx, dy)
    if (d1 * d2 < 0 && d3 * d4 < 0) return 0f // the segments cross
    return minOf(
        minOf(pointToSegment(ax, ay, cx, cy, dx, dy), pointToSegment(bx, by, cx, cy, dx, dy)),
        minOf(pointToSegment(cx, cy, ax, ay, bx, by), pointToSegment(dx, dy, ax, ay, bx, by)),
    )
}

/**
 * Rubs the swept eraser out of the stroke. Returns null if nothing is touched,
 * otherwise the sample arrays of the pieces that remain (possibly none).
 */
fun StrokeData.cut(ax: Float, ay: Float, bx: Float, by: Float, radius: Float): List<FloatArray>? {
    if (!hitBy(ax, ay, bx, by, radius)) return null
    // A mark on text goes as a whole.
    if (tool.isMark) return emptyList()
    // Reaching half a line width further puts the visible cut at the eraser's edge.
    val reach = radius + size / 2
    fun erased(x: Float, y: Float) = pointToSegment(x, y, ax, ay, bx, by) <= reach

    val pieces = mutableListOf<FloatArray>()
    val piece = ArrayList<FloatArray>()
    var touched = false
    var previous = samples.copyOfRange(0, STRIDE)
    var previousErased = erased(x(0), y(0))
    if (previousErased) touched = true else piece += previous

    fun close() {
        if (piece.size > 1) pieces += FloatArray(piece.size * STRIDE) { piece[it / STRIDE][it % STRIDE] }
        piece.clear()
    }

    for (i in 1 until count) {
        val from = samples.copyOfRange((i - 1) * STRIDE, i * STRIDE)
        val to = samples.copyOfRange(i * STRIDE, (i + 1) * STRIDE)
        // Walk finely only along segments the eraser can reach: fast strokes have sparse samples.
        val steps = if (segmentDistance(ax, ay, bx, by, from[0], from[1], to[0], to[1]) > reach) 1
        else ceil(hypot(to[0] - from[0], to[1] - from[1]) / maxOf(reach / 4, 0.25f)).toInt().coerceAtLeast(1)
        for (k in 1..steps) {
            val t = k.toFloat() / steps
            // Orientation (last value) is an angle: take the nearer end rather than blend.
            val point = if (k == steps) to else FloatArray(STRIDE) {
                if (it == STRIDE - 1) (if (t < 0.5f) from[it] else to[it]) else from[it] + (to[it] - from[it]) * t
            }
            val isErased = erased(point[0], point[1])
            if (isErased) {
                touched = true
                if (!previousErased) {
                    if (piece.lastOrNull() !== previous) piece += previous
                    close()
                }
            } else if (previousErased || k == steps) {
                if (piece.lastOrNull()?.contentEquals(point) != true) piece += point
            }
            previous = point
            previousErased = isErased
        }
    }
    close()
    return if (touched) pieces else null
}
