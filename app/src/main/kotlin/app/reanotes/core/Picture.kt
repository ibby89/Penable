/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/**
 * The picture a box shows instead of words. The stored file is never changed:
 * turning and cropping are kept here, so both can be undone at any time.
 * [aspect] is the stored picture's height over its width. [turn] counts quarter
 * turns clockwise. The crop is in fractions of the stored picture, before turning.
 */
data class Picture(
    val file: String,
    val aspect: Float,
    val turn: Int = 0,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    /** Height over width as shown. */
    val shape: Float
        get() {
            val stored = aspect * (bottom - top) / (right - left)
            return if (turn % 2 == 0) stored else 1 / stored
        }

    /** The crop as left, top, right, bottom fractions of the picture as shown. */
    fun shownCrop() = turned(floatArrayOf(left, top, right, bottom), turn)

    /** With the crop given in fractions of the picture as shown. */
    fun cropped(shown: FloatArray): Picture {
        val (l, t, r, b) = turned(shown, (4 - turn) % 4)
        return copy(left = l, top = t, right = r, bottom = b)
    }
}

/** A rectangle of fractions after [turn] quarter turns clockwise. */
fun turned(rect: FloatArray, turn: Int): FloatArray {
    var (l, t, r, b) = rect
    repeat(((turn % 4) + 4) % 4) {
        val next = floatArrayOf(1 - b, l, 1 - t, r)
        l = next[0]
        t = next[1]
        r = next[2]
        b = next[3]
    }
    return floatArrayOf(l, t, r, b)
}
