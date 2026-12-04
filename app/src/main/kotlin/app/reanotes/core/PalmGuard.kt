/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/**
 * Timing rules that tell a resting hand from a finger (see GESTURES.md). Finger
 * touches soon after writing are doubted, and what a touch did just before the
 * pencil arrived is undone. [V] is whatever is needed to put the view back.
 */
class PalmGuard<V> {
    private var lastPen = -QUIET_MS
    private class Touch<V>(val before: V) {
        var end: Long? = null
        var deliberate = false
    }
    private val touches = ArrayList<Touch<V>>()

    /** The pencil is in range or touching. */
    fun pen(now: Long) {
        lastPen = now
    }

    fun sincePen(now: Long) = now - lastPen

    /** Writing has only just stopped: no taps or pinches, and scrolling needs a real drag. */
    fun quiet(now: Long) = sincePen(now) < QUIET_MS

    /**
     * Whether a touch [dx], [dy] from where the pencil last was is where the writing
     * hand rests: to that hand's side, level with the tip (within [above]) or lower.
     */
    fun underHand(now: Long, dx: Float, dy: Float, above: Float, leftHanded: Boolean) =
        sincePen(now) < HAND_MS && (if (leftHanded) dx < 0 else dx > 0) && dy > -above

    fun began(now: Long, before: V) {
        touches.removeAll { t -> t.end.let { it != null && now - it > UNDO_MS } }
        touches += Touch(before)
    }

    /** [deliberate]: a clear scroll, pinch or double tap, which is never undone. */
    fun ended(now: Long, deliberate: Boolean) {
        val touch = touches.lastOrNull()?.takeIf { it.end == null } ?: return
        touch.end = now
        touch.deliberate = deliberate
    }

    /** The pencil came into range. Returns what to go back to, if anything. */
    fun penArrived(now: Long): V? {
        val recent = touches.filter { t -> t.end.let { it == null || now - it <= UNDO_MS } }
        touches.clear()
        pen(now)
        return recent.drop(recent.indexOfLast { it.deliberate } + 1).firstOrNull()?.before
    }

    companion object {
        const val QUIET_MS = 1000L
        const val UNDO_MS = 1000L
        const val HAND_MS = 10_000L
    }
}
