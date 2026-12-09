/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Is (x,y) inside the closed loop given as x,y pairs? */
fun inside(loop: FloatArray, x: Float, y: Float): Boolean {
    var result = false
    var j = loop.size - 2
    for (i in 0 until loop.size - 1 step 2) {
        val xi = loop[i]
        val yi = loop[i + 1]
        val xj = loop[j]
        val yj = loop[j + 1]
        if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) result = !result
        j = i
    }
    return result
}

/**
 * A stroke is picked when most of it is inside the loop. Marks on a PDF's own text
 * belong to that text and are never picked.
 */
fun StrokeData.lassoed(loop: FloatArray): Boolean {
    if (tool.isMark || count == 0) return false
    val within = (0 until count).count { inside(loop, x(it), y(it)) }
    return within * 5 >= count * 3
}

/** x' = a·x + c·y + e, y' = b·x + d·y + f. Only moves, turns and even scaling are made. */
data class Affine(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float) {
    fun x(x: Float, y: Float) = a * x + c * y + e
    fun y(x: Float, y: Float) = b * x + d * y + f
    val scale get() = sqrt(abs(a * d - b * c))
    val angle get() = atan2(b, a)

    companion object {
        fun move(dx: Float, dy: Float) = Affine(1f, 0f, 0f, 1f, dx, dy)
        fun scale(s: Float, aboutX: Float, aboutY: Float) = Affine(s, 0f, 0f, s, aboutX * (1 - s), aboutY * (1 - s))
        fun turn(radians: Float, aboutX: Float, aboutY: Float): Affine {
            val cos = cos(radians)
            val sin = sin(radians)
            return Affine(cos, sin, -sin, cos, aboutX - cos * aboutX + sin * aboutY, aboutY - sin * aboutX - cos * aboutY)
        }
    }
}

/** The stroke moved by [m] as a new stroke. Ink's width scales with it; a shape's line stays as it was. */
fun StrokeData.transformed(m: Affine, id: Long, order: Long = this.order): StrokeData {
    val out = samples.copyOf()
    for (i in 0 until count) {
        val at = i * STRIDE
        out[at] = m.x(x(i), y(i))
        out[at + 1] = m.y(x(i), y(i))
    }
    return StrokeData(id, tool, color, if (tool.isShape) size else size * m.scale, out, order, smoothing)
}

fun StrokeData.recoloured(color: Int, id: Long) = StrokeData(id, tool, color, size, samples, order, smoothing)

/** [height] is the box's height as laid out, needed to turn it about its middle. */
fun TextBox.transformed(m: Affine, id: Long, order: Long = this.order, height: Float = 0f): TextBox {
    val s = m.scale
    // Words with sizes of their own grow with the box.
    val spans = if (s == 1f) spans else spans.map {
        if (it.mark == Mark.SIZE) it.copy(value = Math.round(it.value * s)) else it
    }
    if (m.angle == 0f) {
        return copy(id = id, order = order, x = m.x(x, y), y = m.y(x, y), width = width * s, size = size * s, spans = spans)
    }
    val cx = x + width / 2
    val cy = y + height / 2
    var turned = (angle + m.angle) % (2 * Math.PI).toFloat()
    if (kotlin.math.abs(turned) < 0.001f) turned = 0f
    return copy(
        id = id, order = order, x = m.x(cx, cy) - width * s / 2, y = m.y(cx, cy) - height * s / 2,
        width = width * s, size = size * s, spans = spans, angle = turned,
    )
}

/** Distance from a point to a line of x,y pairs. */
fun distanceToLine(line: FloatArray, x: Float, y: Float): Float {
    var best = Float.MAX_VALUE
    for (i in 0 until line.size - 3 step 2) {
        val dx = line[i + 2] - line[i]
        val dy = line[i + 3] - line[i + 1]
        val length = dx * dx + dy * dy
        val t = if (length == 0f) 0f else (((x - line[i]) * dx + (y - line[i + 1]) * dy) / length).coerceIn(0f, 1f)
        best = minOf(best, hypot(x - line[i] - t * dx, y - line[i + 1] - t * dy))
    }
    return best
}
