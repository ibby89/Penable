/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PensTest {
    @Test
    fun namesBecomeKeys() {
        assertEquals(Pens.OPPO, Pens.idOf("OPPO Pencil", 1, 2))
        assertEquals("Focus Pen:5:6", Pens.idOf("Focus Pen", 5, 6))
        assertTrue(Pens.looksLikePen("Xiaomi Focus Pen"))
        assertTrue(Pens.looksLikePen("xiaomi_pen_hid"))
        assertTrue(Pens.looksLikePen("ACME Stylus"))
        assertFalse(Pens.looksLikePen("OpenXYZ touchscreen"))
        assertFalse(Pens.looksLikePen(null))
    }

    @Test
    fun learnedSignalsWinOverTheUsualOrder() {
        assertEquals(0, Pens.buttonFor(Signal.WHEEL_UP, null, null))
        assertEquals(1, Pens.buttonFor(Signal.WHEEL_DOWN, null, null))
        // This pen's near button sends "down": heard first, so learned as near.
        assertEquals(0, Pens.buttonFor(Signal.WHEEL_DOWN, Signal.WHEEL_DOWN, Signal.WHEEL_UP))
        assertEquals(1, Pens.buttonFor(Signal.WHEEL_UP, Signal.WHEEL_DOWN, Signal.WHEEL_UP))
    }
}
