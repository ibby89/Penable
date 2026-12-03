/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportFitTest {
    @Test fun doubleTapGoesToFitAndBack() {
        val v = Viewport(100f, 1000f)
        v.resize(200f, 300f)
        v.toggleFit(50f, 50f)
        assertEquals(2f, v.scale, 0.001f)
        v.transform(50f, 50f, 3f, 0f, 0f)
        v.toggleFit(50f, 50f)
        assertEquals(2f, v.scale, 0.001f)
        v.toggleFit(50f, 50f)
        assertEquals(6f, v.scale, 0.001f)
    }
}
