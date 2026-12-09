/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import androidx.ink.brush.Brush
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.ExperimentalInkCustomBrushApi
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import app.penable.core.STRIDE
import app.penable.core.StrokeData
import app.penable.core.Tool

private const val EPSILON = 0.05f // page units

// Smoothing rounds off small, quick shapes, so strokes have to be exaggerated: it is off
// unless chosen for a pen. Chosen blind over the smoothed pen (research/palm).
private val smoothPenFamily by lazy { StockBrushes.pressurePen() }

@OptIn(ExperimentalInkCustomBrushApi::class)
private val penFamily by lazy {
    smoothPenFamily.copy(coats = smoothPenFamily.coats, inputModel = BrushFamily.InputModel.PASSTHROUGH_MODEL)
}
private val highlighterFamily by lazy { StockBrushes.highlighter() }

fun brushFor(tool: Tool, color: Int, size: Float, smooth: Boolean): Brush = Brush.createWithColorIntArgb(
    family = when {
        tool == Tool.HIGHLIGHTER -> highlighterFamily
        smooth -> smoothPenFamily
        else -> penFamily
    },
    colorIntArgb = color,
    size = size,
    epsilon = EPSILON,
)

/** Missing pressure, tilt or orientation stay at ink's own "no value" marker. */
fun Stroke.toData(id: Long): StrokeData {
    val input = StrokeInput()
    val samples = FloatArray(inputs.size * STRIDE)
    for (i in 0 until inputs.size) {
        inputs.populate(i, input)
        val o = i * STRIDE
        samples[o] = input.x
        samples[o + 1] = input.y
        samples[o + 2] = input.elapsedTimeMillis.toFloat()
        samples[o + 3] = input.pressure
        samples[o + 4] = input.tiltRadians
        samples[o + 5] = input.orientationRadians
    }
    val tool = if (brush.family == highlighterFamily) Tool.HIGHLIGHTER else Tool.PEN
    return StrokeData(id, tool, brush.colorIntArgb, brush.size, samples, smooth = brush.family == smoothPenFamily)
}

/** The paintable form of a stroke, or of a mark on text, which needs no ink engine. */
fun StrokeData.toItem() = Item(this, if (tool.isMark || tool.isShape) null else toInk())

fun StrokeData.toInk(): Stroke {
    val batch = MutableStrokeInputBatch()
    for (i in 0 until count) {
        val o = i * STRIDE
        batch.add(
            type = InputToolType.STYLUS,
            x = samples[o],
            y = samples[o + 1],
            elapsedTimeMillis = samples[o + 2].toLong(),
            pressure = samples[o + 3],
            tiltRadians = samples[o + 4],
            orientationRadians = samples[o + 5],
        )
    }
    return Stroke(brushFor(tool, color, size, smooth), batch)
}
