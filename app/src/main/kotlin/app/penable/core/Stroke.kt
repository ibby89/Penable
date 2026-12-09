/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

/** Stored by position in journals and settings: only ever add at the end. */
enum class Tool {
    PEN, HIGHLIGHTER, ERASER, HAND, TEXT,
    /**
     * Marks on a PDF's own text. Stored as strokes whose samples come in pairs:
     * the top left and bottom right corner of each rectangle of text.
     */
    TEXT_HIGHLIGHT, UNDERLINE, STRIKE_OUT,
    /** Only chosen on the toolbar; never stored in a page. */
    LASSO,
    /** A neat shape: samples are the corners of a line of even width. */
    SHAPE, SHAPE_DASHED,
    /** The inside of a shape: samples are its corners. */
    SHAPE_FILL;

    val isMark get() = this == TEXT_HIGHLIGHT || this == UNDERLINE || this == STRIKE_OUT
    val isShape get() = this == SHAPE || this == SHAPE_DASHED || this == SHAPE_FILL
}

/** Values stored per input sample: x, y, time (ms), pressure, tilt, orientation. */
const val STRIDE = 6

/** Smoothing is chosen in tenths: 0.0 to 1.0. */
const val MAX_SMOOTHING = 10

/** A finished stroke in page coordinates (PDF points). Immutable once created. */
class StrokeData(
    val id: Long,
    val tool: Tool,
    val color: Int,
    val size: Float,
    val samples: FloatArray,
    /** Drawing order. Pieces left by the rubber keep their parent's place. */
    val order: Long = id,
    /** How much pen ink is smoothed, 0 (not at all) to [MAX_SMOOTHING]: set per pen. */
    val smoothing: Int = 0,
) {
    val count get() = samples.size / STRIDE
    fun x(i: Int) = samples[i * STRIDE]
    fun y(i: Int) = samples[i * STRIDE + 1]

    val left: Float
    val top: Float
    val right: Float
    val bottom: Float

    init {
        require(samples.size % STRIDE == 0)
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (i in 0 until count) {
            l = minOf(l, x(i))
            r = maxOf(r, x(i))
            t = minOf(t, y(i))
            b = maxOf(b, y(i))
        }
        left = l - size
        top = t - size
        right = r + size
        bottom = b + size
    }
}

val drawingOrder: Comparator<StrokeData> = compareBy({ it.order }, { it.id })

/** The preset that should look selected for [step]: the nearest one. */
fun nearestPreset(step: Int, presets: List<Int>): Int = presets.minBy { kotlin.math.abs(it - step) }

/** Reshapes a pencil pressure of 0..1 for the chosen response (0 soft, 1 unchanged, 2 firm). */
fun shapePressure(pressure: Float, response: Int): Float {
    if (response == 1) return pressure
    val exponent = if (response == 0) 0.6f else 1.6f
    return Math.pow(pressure.coerceIn(0f, 1f).toDouble(), exponent.toDouble()).toFloat()
}
