/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShapeTest {
    private val random = Random(7)

    /** A hand following the corners, a little unsteadily. */
    private fun drawn(vararg corners: Float, wobble: Float = 1.2f): FloatArray {
        val out = ArrayList<Float>()
        for (i in 0 until corners.size / 2 - 1) {
            val dx = corners[i * 2 + 2] - corners[i * 2]
            val dy = corners[i * 2 + 3] - corners[i * 2 + 1]
            val steps = maxOf(2, (hypot(dx, dy) / 4).toInt())
            for (k in 0 until steps) {
                out += corners[i * 2] + dx * k / steps + random.nextGaussian().toFloat() * wobble / 2
                out += corners[i * 2 + 1] + dy * k / steps + random.nextGaussian().toFloat() * wobble / 2
            }
        }
        out += corners[corners.size - 2]
        out += corners[corners.size - 1]
        return out.toFloatArray()
    }

    private fun round(a: Float, b: Float, turn: Float = 0f): FloatArray {
        val line = ellipse(-a, -b, a, b, turn).line
        return FloatArray(line.size) { line[it] + 200 + random.nextGaussian().toFloat() * 0.8f }
    }

    @Test fun straightLines() {
        val level = recognise(drawn(10f, 100f, 200f, 106f))!!
        assertEquals(ShapeKind.LINE, level.kind)
        assertEquals(level.line[1], level.line[3], 0f)
        val slope = recognise(drawn(10f, 10f, 150f, 120f))!!
        assertEquals(ShapeKind.LINE, slope.kind)
        assertTrue(slope.line[1] != slope.line[3])
    }

    @Test fun closedShapes() {
        assertEquals(ShapeKind.RECTANGLE, recognise(drawn(10f, 10f, 200f, 14f, 197f, 120f, 12f, 118f, 11f, 12f))?.kind)
        assertEquals(ShapeKind.TRIANGLE, recognise(drawn(100f, 10f, 190f, 160f, 12f, 158f, 98f, 12f))?.kind)
        assertEquals(ShapeKind.ELLIPSE, recognise(round(90f, 90f))?.kind)
        assertEquals(ShapeKind.ELLIPSE, recognise(round(120f, 60f))?.kind)
        assertEquals(ShapeKind.ELLIPSE, recognise(round(120f, 50f, 0.6f))?.kind)
    }

    @Test fun rectangleStartedMidSide() {
        val shape = recognise(drawn(100f, 10f, 200f, 10f, 200f, 120f, 10f, 120f, 10f, 10f, 98f, 11f))
        assertEquals(ShapeKind.RECTANGLE, shape?.kind)
    }

    @Test fun arrows() {
        val shape = recognise(drawn(10f, 100f, 200f, 100f, 175f, 85f, 200f, 100f, 175f, 115f))!!
        assertEquals(ShapeKind.ARROW, shape.kind)
        assertEquals(200f, shape.line[2], 3f)
    }

    @Test fun handwritingIsLeftAlone() {
        val wave = FloatArray(200) { if (it % 2 == 0) it.toFloat() else 40 * sin(it / 12f) }
        assertNull(recognise(wave))
        assertNull(recognise(drawn(0f, 0f, 30f, 60f, 60f, 5f, 90f, 60f, 120f, 0f)))
        assertNull(recognise(drawn(0f, 0f, 3f, 3f)))
        val spiral = FloatArray(240) {
            val t = (it / 2) * 4 * PI.toFloat() / 120
            val r = 10 + (it / 2) * 0.8f
            if (it % 2 == 0) r * cos(t) else r * sin(t)
        }
        assertNull(recognise(spiral))
    }

    private fun stroke(vararg xy: Float, tool: Tool = Tool.PEN) = StrokeData(
        1, tool, 0, 2f, FloatArray(xy.size / 2 * STRIDE) { if (it % STRIDE < 2) xy[it / STRIDE * 2 + it % STRIDE] else 0f },
    )

    @Test fun lasso() {
        val loop = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        assertTrue(stroke(10f, 10f, 50f, 50f, 150f, 50f).lassoed(loop))
        assertFalse(stroke(10f, 10f, 150f, 50f, 160f, 50f).lassoed(loop))
        assertFalse(stroke(10f, 10f, 50f, 50f, tool = Tool.UNDERLINE).lassoed(loop))
    }

    @Test fun transforms() {
        val s = stroke(10f, 0f, 20f, 0f)
        val turned = s.transformed(Affine.turn((PI / 2).toFloat(), 10f, 0f), 2)
        assertEquals(10f, turned.x(1), 0.001f)
        assertEquals(10f, turned.y(1), 0.001f)
        assertEquals(2f, turned.size, 0.001f)
        val grown = s.transformed(Affine.scale(2f, 10f, 0f), 3)
        assertEquals(30f, grown.x(1), 0.001f)
        assertEquals(4f, grown.size, 0.001f)
        assertEquals(s.order, grown.order)
        assertEquals(2f, stroke(0f, 0f, 9f, 9f, tool = Tool.SHAPE).transformed(Affine.scale(3f, 0f, 0f), 4).size, 0f)
    }

    @Test fun scribbles() {
        assertTrue(isScribble(drawn(0f, 0f, 60f, 4f, 2f, 8f, 62f, 12f, 4f, 16f, 64f, 20f)))
        // Up and down across a word, moving along it.
        val zigzag = FloatArray(24) { if (it % 2 == 0) (it / 2) * 8f else if ((it / 2) % 2 == 0) 0f else 30f }
        assertTrue(isScribble(drawn(*zigzag, wobble = 0.5f)))
        // Over, back, over, back.
        assertTrue(isScribble(drawn(0f, 0f, 70f, 3f, 4f, 6f, 72f, 9f, 6f, 12f)))
        assertFalse(isScribble(drawn(0f, 0f, 200f, 0f)))
        assertFalse(isScribble(drawn(0f, 40f, 20f, 0f, 40f, 40f, 60f, 0f, 80f, 40f, 100f, 0f, 120f, 40f, 140f, 0f)))
        assertFalse(isScribble(drawn(10f, 10f, 200f, 14f, 197f, 120f, 12f, 118f, 11f, 12f)))
    }
}
