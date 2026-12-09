/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.content.Context
import android.view.MotionEvent
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * What the touch rules decided, and the touches themselves, for palm rejection research
 * (research/palm). Written only by the separate bench app, to its own files folder; every
 * other build ignores it. Times are MotionEvent times, the same clock as the raw recordings
 * (kernel seconds x 1000). Volume down in the editor marks "a touch went wrong", volume up
 * "a deliberate gesture was ignored".
 */
object Trace {
    private var out: BufferedWriter? = null
    private var flushedAt = 0L
    private var movedAt = 0L

    val enabled get() = out != null

    fun start(context: Context) {
        if (out != null || !context.packageName.endsWith(".bench")) return
        out = BufferedWriter(FileWriter(File(context.getExternalFilesDir(null), "decisions.log"), true))
    }

    /** A decision or a mark: written at once. */
    fun log(time: Long, what: String) {
        out?.run { write("$time $what\n"); flush() }
    }

    /**
     * One touch or pen event: `t` time, action, then each pointer as id:tool,x,y,pressure,major,
     * where tool is F finger, P pen, E eraser. Moves are thinned to 25 a second; the file is
     * flushed once a second, so a crash costs the last second at most.
     */
    fun touch(e: MotionEvent) {
        val out = out ?: return
        val action = e.actionMasked
        val move = action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE
        if (move && e.eventTime - movedAt < 40) return
        if (move) movedAt = e.eventTime
        val line = StringBuilder().append(e.eventTime).append(" t ").append(MotionEvent.actionToString(action))
            .append(' ').append(e.actionIndex)
        for (i in 0 until e.pointerCount) {
            val tool = when (e.getToolType(i)) {
                MotionEvent.TOOL_TYPE_FINGER -> 'F'
                MotionEvent.TOOL_TYPE_STYLUS -> 'P'
                MotionEvent.TOOL_TYPE_ERASER -> 'E'
                else -> '?'
            }
            line.append(' ').append(e.getPointerId(i)).append(':').append(tool).append(',').append(e.getX(i).toInt())
                .append(',').append(e.getY(i).toInt()).append(',').append((e.getPressure(i) * 100).toInt())
                .append(',').append(e.getTouchMajor(i).toInt())
        }
        out.write(line.append('\n').toString())
        if (e.eventTime - flushedAt > 1000) {
            flushedAt = e.eventTime
            out.flush()
        }
    }
}
