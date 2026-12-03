/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.SharedPreferences
import app.reanotes.core.ShapeKind
import app.reanotes.core.Tool
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

private const val PEN_INK = 0xFF17202A.toInt()

/** The selected tool and each tool's colour and thickness, remembered between runs. */
class ToolState(private val prefs: SharedPreferences) {
    var tool = Tool.entries.getOrElse(prefs.getInt("tool", 0)) { Tool.PEN }
        set(value) {
            field = value
            prefs.edit().putInt("tool", value.ordinal).apply()
        }

    /** Thickness steps: page points for ink, screen dp radius for the eraser. */
    val sizes: FloatArray
        get() = when (tool) {
            Tool.HIGHLIGHTER -> floatArrayOf(8f, 12f, 18f, 24f)
            Tool.ERASER -> floatArrayOf(5f, 10f, 20f)
            else -> floatArrayOf(0.8f, 1.2f, 2f, 2.8f, 4f, 6f)
        }

    /** The three thicknesses offered on the toolbar, as steps. */
    val presets: List<Int>
        get() = if (tool == Tool.ERASER) listOf(0, 1, 2) else listOf(1, 2, minOf(4, sizes.lastIndex))

    /** True: the eraser rubs out only what it touches. False: whole strokes. */
    var rubber: Boolean
        get() = prefs.getBoolean("rubber", false)
        set(value) = prefs.edit().putBoolean("rubber", value).apply()

    /** Eraser radius in dp, whichever tool is selected (the pen's button also erases). */
    val eraserRadius: Float
        get() = floatArrayOf(5f, 10f, 20f)[prefs.getInt("size.ERASER", 1).coerceIn(0, 2)]

    val colors: List<Pair<Int, Int>>
        get() = if (tool == Tool.HIGHLIGHTER) listOf(
            0x66FFD60A to R.string.yellow,
            0x6634C759 to R.string.green,
            0x66FF5C8A to R.string.pink,
        ) else inkColors

    var color: Int
        get() = prefs.getInt("color.${tool.name}", colors.first().first)
        set(value) = prefs.edit().putInt("color.${tool.name}", value).apply()

    var sizeStep: Int
        get() = prefs.getInt("size.${tool.name}", if (tool == Tool.PEN || tool == Tool.SHAPE) 2 else 1)
            .coerceIn(0, sizes.lastIndex)
        set(value) = prefs.edit().putInt("size.${tool.name}", value.coerceIn(0, sizes.lastIndex)).apply()

    val size get() = sizes[sizeStep]

    /** 0 soft (full width with a light hand), 1 as the pencil reports it, 2 firm. */
    var pressureResponse: Int
        get() = prefs.getInt("pressure", 1).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("pressure", value).apply()

    fun brush() = brushFor(tool, color, size)

    /** The colours ink can be, whichever tool is selected. */
    val inkColors: List<Pair<Int, Int>>
        get() = listOf(
            PEN_INK to R.string.black,
            0xFF1D4E89.toInt() to R.string.blue,
            0xFFB3261E.toInt() to R.string.red,
            0xFF1E6B45.toInt() to R.string.green,
            0xFF7A3E9D.toInt() to R.string.purple,
            0xFF8A5300.toInt() to R.string.brown,
        )

    var shape: ShapeKind
        get() = ShapeKind.entries.getOrElse(prefs.getInt("shape", 2)) { ShapeKind.RECTANGLE }
        set(value) = prefs.edit().putInt("shape", value.ordinal).apply()
    var shapeDashed by flag("shape.dashed", false)
    var shapeFill by flag("shape.fill", false)
    var lassoInk by flag("lasso.ink", true)
    var lassoHighlighter by flag("lasso.highlighter", true)
    var lassoText by flag("lasso.text", true)
    var lassoRectangle by flag("lasso.rectangle", false)
    var holdForShapes by flag("hold.shapes", true)

    private fun flag(key: String, default: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getBoolean(key, default)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) =
            prefs.edit().putBoolean(key, value).apply()
    }
}
