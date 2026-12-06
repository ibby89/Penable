/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/** What a pen's barrel button can send. A press of one button is always one of these. */
enum class Signal { WHEEL_UP, WHEEL_DOWN, PRESS_PRIMARY, PRESS_SECONDARY, KEY_PRIMARY, KEY_SECONDARY }

object Pens {
    const val OPPO = "oppo-pencil"
    private val PEN_NAME = Regex("(?<![a-z])pen(?![a-z])|stylus", RegexOption.IGNORE_CASE)

    /** A key for a pen, or for the screen that reports it, from what Android says about the device. */
    fun idOf(name: String?, vendor: Int, product: Int): String =
        if (name.orEmpty().contains("pencil", true)) OPPO else "${name.orEmpty()}:$vendor:$product"

    /** Whether a device calls itself a pen. */
    fun looksLikePen(name: String?) = PEN_NAME.containsMatchIn(name.orEmpty())

    /** 0 is the button nearer the nib, 1 the far one. What was learned wins over the usual order. */
    fun buttonFor(signal: Signal, near: Signal?, far: Signal?): Int = when {
        signal == near -> 0
        signal == far -> 1
        signal == Signal.WHEEL_UP || signal == Signal.PRESS_PRIMARY || signal == Signal.KEY_PRIMARY -> 0
        else -> 1
    }
}
