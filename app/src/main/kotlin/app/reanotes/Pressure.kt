/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.view.MotionEvent
import app.reanotes.core.shapePressure

/** A copy of the event, history included, with every pressure reshaped. Recycle it after use. */
fun MotionEvent.withPressureResponse(response: Int): MotionEvent {
    val pointers = Array(pointerCount) { i ->
        MotionEvent.PointerProperties().also { getPointerProperties(i, it) }
    }
    fun coords(history: Int) = Array(pointerCount) { i ->
        MotionEvent.PointerCoords().also {
            if (history < historySize) getHistoricalPointerCoords(i, history, it) else getPointerCoords(i, it)
            it.pressure = shapePressure(it.pressure, response)
        }
    }
    fun time(history: Int) = if (history < historySize) getHistoricalEventTime(history) else eventTime
    val copy = MotionEvent.obtain(
        downTime, time(0), action, pointerCount, pointers, coords(0), metaState, buttonState,
        xPrecision, yPrecision, deviceId, edgeFlags, source, flags,
    )
    for (h in 1..historySize) copy.addBatch(time(h), coords(h), metaState)
    return copy
}
