/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PalmGuardTest {
    private val guard = PalmGuard<String>()

    @Test fun quietForASecondAfterThePencil() {
        assertFalse(guard.quiet(10))
        guard.pen(10_000)
        assertTrue(guard.quiet(10_999))
        assertFalse(guard.quiet(11_000))
    }

    @Test fun theWritingHandRestsBesideAndBelowTheTip() {
        guard.pen(10_000)
        assertTrue(guard.underHand(15_000, 50f, 80f, 30f, leftHanded = false))
        assertTrue(guard.underHand(15_000, 900f, -20f, 30f, leftHanded = false))
        assertFalse(guard.underHand(15_000, 50f, -40f, 30f, leftHanded = false))
        assertFalse(guard.underHand(15_000, -50f, 80f, 30f, leftHanded = false))
        assertTrue(guard.underHand(15_000, -50f, 80f, 30f, leftHanded = true))
        assertFalse(guard.underHand(20_000, 50f, 80f, 30f, leftHanded = false))
    }

    @Test fun touchesJustBeforeThePencilAreUndoneTogether() {
        guard.began(10_000, "a")
        guard.ended(10_100, false)
        guard.began(10_500, "b")
        assertEquals("a", guard.penArrived(10_900))
        assertNull(guard.penArrived(10_950))
    }

    @Test fun olderTouchesAndRealScrollsStay() {
        guard.began(10_000, "old")
        guard.ended(10_100, false)
        assertNull(guard.penArrived(11_200))
        guard.began(20_000, "tap")
        guard.ended(20_100, false)
        guard.began(20_200, "scroll")
        guard.ended(20_500, true)
        assertNull(guard.penArrived(20_700))
        guard.began(30_000, "scroll")
        guard.ended(30_300, true)
        guard.began(30_400, "palm")
        assertEquals("palm", guard.penArrived(30_500))
    }
}
