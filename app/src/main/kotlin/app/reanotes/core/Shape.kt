/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

enum class ShapeKind { LINE, ARROW, RECTANGLE, ELLIPSE, TRIANGLE }

/** A neat shape as the line to draw, in x,y pairs. */
class Shape(val kind: ShapeKind, val line: FloatArray)

private const val ELLIPSE_STEPS = 72
private val AXIS_SNAP = (7 * PI / 180).toFloat()

fun line(x0: Float, y0: Float, x1: Float, y1: Float) = Shape(ShapeKind.LINE, floatArrayOf(x0, y0, x1, y1))

/** The head is drawn in the same line: out along one barb, back to the tip, out along the other. */
fun arrow(x0: Float, y0: Float, x1: Float, y1: Float): Shape {
    val length = hypot(x1 - x0, y1 - y0)
    val head = minOf(length * 0.25f, 18f)
    val back = atan2(y0 - y1, x0 - x1)
    fun barbX(turn: Float) = x1 + head * cos(back + turn)
    fun barbY(turn: Float) = y1 + head * sin(back + turn)
    return Shape(
        ShapeKind.ARROW,
        floatArrayOf(x0, y0, x1, y1, barbX(0.5f), barbY(0.5f), x1, y1, barbX(-0.5f), barbY(-0.5f)),
    )
}

fun rectangle(x0: Float, y0: Float, x1: Float, y1: Float) =
    Shape(ShapeKind.RECTANGLE, floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1, x0, y0))

/** The ellipse filling the box between the two corners, turned by [angle]. */
fun ellipse(x0: Float, y0: Float, x1: Float, y1: Float, angle: Float = 0f): Shape {
    val cx = (x0 + x1) / 2
    val cy = (y0 + y1) / 2
    val a = abs(x1 - x0) / 2
    val b = abs(y1 - y0) / 2
    val out = FloatArray((ELLIPSE_STEPS + 1) * 2)
    for (i in 0..ELLIPSE_STEPS) {
        val t = (2 * PI * i / ELLIPSE_STEPS).toFloat()
        val x = a * cos(t)
        val y = b * sin(t)
        out[i * 2] = cx + x * cos(angle) - y * sin(angle)
        out[i * 2 + 1] = cy + x * sin(angle) + y * cos(angle)
    }
    return Shape(ShapeKind.ELLIPSE, out)
}

fun triangle(x0: Float, y0: Float, x1: Float, y1: Float) =
    Shape(ShapeKind.TRIANGLE, floatArrayOf((x0 + x1) / 2, y0, x1, y1, x0, y1, (x0 + x1) / 2, y0))

/**
 * What neat shape a freehand line (x,y pairs) was meant to be, or null if it is not
 * close to any: handwriting must be left alone.
 */
fun recognise(points: FloatArray): Shape? {
    val n = points.size / 2
    if (n < 3) return null
    var left = points[0]
    var right = points[0]
    var top = points[1]
    var bottom = points[1]
    var length = 0f
    for (i in 1 until n) {
        left = minOf(left, points[i * 2])
        right = maxOf(right, points[i * 2])
        top = minOf(top, points[i * 2 + 1])
        bottom = maxOf(bottom, points[i * 2 + 1])
        length += hypot(points[i * 2] - points[i * 2 - 2], points[i * 2 + 1] - points[i * 2 - 1])
    }
    val diagonal = hypot(right - left, bottom - top)
    if (diagonal < 12f) return null
    val x0 = points[0]
    val y0 = points[1]
    val x1 = points[n * 2 - 2]
    val y1 = points[n * 2 - 1]
    val closed = hypot(x1 - x0, y1 - y0) < length * 0.15f
    val corners = simplify(points, diagonal * 0.07f)
    return if (closed) closedShape(points, corners, diagonal) else openShape(points, corners, diagonal)
}

private fun openShape(points: FloatArray, corners: List<Int>, diagonal: Float): Shape? {
    fun px(i: Int) = points[i * 2]
    fun py(i: Int) = points[i * 2 + 1]
    val last = points.size / 2 - 1
    val chord = floatArrayOf(px(0), py(0), px(last), py(last))
    val straight = (0..last).maxOf { distanceToLine(chord, px(it), py(it)) }
    if (straight < hypot(chord[2] - chord[0], chord[3] - chord[1]) * 0.06f) {
        var (ax, ay, bx, by) = chord
        // Nearly level or upright means level or upright.
        val angle = atan2(by - ay, bx - ax)
        if (abs(sin(angle)) < sin(AXIS_SNAP)) by = ay
        if (abs(cos(angle)) < sin(AXIS_SNAP)) bx = ax
        return line(ax, ay, bx, by)
    }
    // An arrow: a long shaft, then short strokes that stay by its tip.
    if (corners.size < 3) return null
    val tip = corners[1]
    val shaft = hypot(px(tip) - px(0), py(tip) - py(0))
    if (shaft < diagonal * 0.6f) return null
    val shaftLine = floatArrayOf(px(0), py(0), px(tip), py(tip))
    if ((0..tip).any { distanceToLine(shaftLine, px(it), py(it)) > shaft * 0.07f }) return null
    if ((tip..last).any { hypot(px(it) - px(tip), py(it) - py(tip)) > shaft * 0.4f }) return null
    return arrow(px(0), py(0), px(tip), py(tip))
}

private fun closedShape(points: FloatArray, corners: List<Int>, diagonal: Float): Shape? {
    val n = points.size / 2
    fun error(shape: Shape): Float {
        var sum = 0f
        for (i in 0 until n) sum += distanceToLine(shape.line, points[i * 2], points[i * 2 + 1])
        return sum / n / diagonal
    }
    val candidates = mutableListOf<Shape>()
    // The loop's start is only a corner if the line turns there.
    val turns = corners.dropLast(1).filterIndexed { i, at ->
        val before = if (i == 0) corners[corners.size - 2] else corners[i - 1]
        val after = corners[i + 1]
        bend(points, before, at, after) > 0.6f
    }
    if (turns.size == 3 || turns.size == 4) {
        val outline = FloatArray((turns.size + 1) * 2) { points[turns[(it / 2) % turns.size] * 2 + it % 2] }
        if (turns.size == 3) candidates += Shape(ShapeKind.TRIANGLE, outline)
        else candidates += fittedRectangle(outline)
    }
    candidates += fittedEllipse(points)
    return candidates.minByOrNull(::error)?.takeIf { error(it) < 0.03f }
}

/** How sharply the line turns at [at], in radians. */
private fun bend(points: FloatArray, before: Int, at: Int, after: Int): Float {
    val one = atan2(points[at * 2 + 1] - points[before * 2 + 1], points[at * 2] - points[before * 2])
    val two = atan2(points[after * 2 + 1] - points[at * 2 + 1], points[after * 2] - points[at * 2])
    var turn = abs(two - one)
    if (turn > PI) turn = (2 * PI).toFloat() - turn
    return turn
}

/** A true rectangle from four rough corners, level if it was drawn nearly level. */
private fun fittedRectangle(c: FloatArray): Shape {
    // The average direction of the sides, folded into a quarter turn.
    var sx = 0f
    var sy = 0f
    for (i in 0 until 4) {
        val dx = c[i * 2 + 2] - c[i * 2]
        val dy = c[i * 2 + 3] - c[i * 2 + 1]
        val a = atan2(dy, dx) * 4
        sx += cos(a) * hypot(dx, dy)
        sy += sin(a) * hypot(dx, dy)
    }
    var angle = atan2(sy, sx) / 4
    if (abs(angle) < AXIS_SNAP) angle = 0f
    val cos = cos(angle)
    val sin = sin(angle)
    val u = FloatArray(4) { c[it * 2] * cos + c[it * 2 + 1] * sin }.sorted()
    val v = FloatArray(4) { -c[it * 2] * sin + c[it * 2 + 1] * cos }.sorted()
    val box = rectangle((u[0] + u[1]) / 2, (v[0] + v[1]) / 2, (u[2] + u[3]) / 2, (v[2] + v[3]) / 2).line
    return Shape(
        ShapeKind.RECTANGLE,
        FloatArray(box.size) {
            val x = box[it - it % 2]
            val y = box[it - it % 2 + 1]
            if (it % 2 == 0) x * cos - y * sin else x * sin + y * cos
        },
    )
}

private fun fittedEllipse(points: FloatArray): Shape {
    val n = points.size / 2
    // Points evenly spaced along the line, so slow parts do not count for more.
    var mx = 0f
    var my = 0f
    var total = 0f
    for (i in 1 until n) {
        val d = hypot(points[i * 2] - points[i * 2 - 2], points[i * 2 + 1] - points[i * 2 - 1])
        mx += d * (points[i * 2] + points[i * 2 - 2]) / 2
        my += d * (points[i * 2 + 1] + points[i * 2 - 1]) / 2
        total += d
    }
    mx /= total
    my /= total
    var xx = 0f
    var yy = 0f
    var xy = 0f
    for (i in 0 until n) {
        val x = points[i * 2] - mx
        val y = points[i * 2 + 1] - my
        xx += x * x
        yy += y * y
        xy += x * y
    }
    var angle = 0.5f * atan2(2 * xy, xx - yy)
    // A near circle has no direction worth keeping, nor does a nearly level ellipse.
    val spread = hypot(xx - yy, 2 * xy) / (xx + yy)
    if (spread < 0.15f || abs(sin(2 * angle)) < sin(2 * AXIS_SNAP)) {
        angle = if (spread >= 0.15f && abs(angle) > PI / 4) (PI / 2).toFloat() else 0f
    }
    val cos = cos(angle)
    val sin = sin(angle)
    val u = FloatArray(n) { (points[it * 2] - mx) * cos + (points[it * 2 + 1] - my) * sin }
    val v = FloatArray(n) { -(points[it * 2] - mx) * sin + (points[it * 2 + 1] - my) * cos }
    var a = (u.max() - u.min()) / 2
    var b = (v.max() - v.min()) / 2
    val cu = (u.max() + u.min()) / 2
    val cv = (v.max() + v.min()) / 2
    if (abs(a - b) < maxOf(a, b) * 0.1f) {
        a = (a + b) / 2
        b = a
    }
    val cx = mx + cu * cos - cv * sin
    val cy = my + cu * sin + cv * cos
    return ellipse(cx - a, cy - b, cx + a, cy + b, angle)
}

/** Ramer–Douglas–Peucker: the indices of the points that matter. */
private fun simplify(points: FloatArray, tolerance: Float): List<Int> {
    val last = points.size / 2 - 1
    val keep = sortedSetOf(0, last)
    fun split(from: Int, to: Int) {
        val chord = floatArrayOf(points[from * 2], points[from * 2 + 1], points[to * 2], points[to * 2 + 1])
        var far = -1
        var distance = tolerance
        for (i in from + 1 until to) {
            val d = distanceToLine(chord, points[i * 2], points[i * 2 + 1])
            if (d > distance) {
                distance = d
                far = i
            }
        }
        if (far < 0) return
        keep += far
        split(from, far)
        split(far, to)
    }
    split(0, last)
    return keep.toList()
}

/**
 * Was this line (x,y pairs) a scratching out? Either back and forth several times
 * over the same stretch, or a tight zigzag across something, moving along it as it
 * goes. Writing travels further with each turn, so it does not qualify.
 */
fun isScribble(points: FloatArray): Boolean {
    val n = points.size / 2
    if (n < 8) return false
    var mx = 0f
    var my = 0f
    for (i in 0 until n) {
        mx += points[i * 2]
        my += points[i * 2 + 1]
    }
    mx /= n
    my /= n
    var xx = 0f
    var yy = 0f
    var xy = 0f
    for (i in 0 until n) {
        val x = points[i * 2] - mx
        val y = points[i * 2 + 1] - my
        xx += x * x
        yy += y * y
        xy += x * y
    }
    // The direction it spreads most, and the one across that.
    val angle = 0.5f * atan2(2 * xy, xx - yy)
    val along = FloatArray(n) { (points[it * 2] - mx) * cos(angle) + (points[it * 2 + 1] - my) * sin(angle) }
    val across = FloatArray(n) { -(points[it * 2] - mx) * sin(angle) + (points[it * 2 + 1] - my) * cos(angle) }
    val long = along.max() - along.min()
    val short = across.max() - across.min()
    // Over and back along the same stretch.
    if (long >= 8f && swings(along, long * 0.35f) >= 3 && travelled(along) > long * 3f) return true
    // A zigzag across, each turn moving on by much less than it reaches.
    if (short < 6f) return false
    val turns = swings(across, short * 0.3f)
    return turns >= 5 && long / turns < short * 0.4f
}

private fun travelled(values: FloatArray): Float {
    var sum = 0f
    for (i in 1 until values.size) sum += abs(values[i] - values[i - 1])
    return sum
}

/** How often the values turn back by more than [swing], ignoring tremor. */
private fun swings(values: FloatArray, swing: Float): Int {
    var turns = 0
    var extreme = values[0]
    var heading = 0
    for (v in values) {
        when {
            heading == 0 -> if (abs(v - extreme) > swing) {
                heading = if (v > extreme) 1 else -1
                extreme = v
            }
            (v - extreme) * heading > 0 -> extreme = v
            abs(v - extreme) > swing -> {
                turns++
                heading = -heading
                extreme = v
            }
        }
    }
    return turns
}

/** The same line (x,y pairs) with no step longer than [step]. */
fun subdivided(points: FloatArray, step: Float): FloatArray {
    val out = ArrayList<Float>()
    out.add(points[0])
    out.add(points[1])
    for (i in 2 until points.size step 2) {
        val dx = points[i] - points[i - 2]
        val dy = points[i + 1] - points[i - 1]
        val n = ceil(hypot(dx, dy) / step).toInt().coerceAtLeast(1)
        for (k in 1..n) {
            out.add(points[i - 2] + dx * k / n)
            out.add(points[i - 1] + dy * k / n)
        }
    }
    return out.toFloatArray()
}
