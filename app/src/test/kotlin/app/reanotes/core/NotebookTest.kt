/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class NotebookTest {
    private fun edit(page: Long) = Edit(emptyList(), emptyList(), page)

    @Test fun undoRemembersWhichPageItChanges() {
        val h = History()
        h.record(edit(1))
        h.record(edit(2))
        assertEquals(2L, h.nextPage(redo = false))
        assertEquals(2L, h.undo()!!.page)
        assertEquals(2L, h.nextPage(redo = true))
    }

    @Test fun editsToRemovedPagesAreForgotten() {
        val h = History()
        h.record(edit(1))
        h.record(edit(2))
        h.undo()
        h.keepPages(setOf(3))
        assertNull(h.nextPage(redo = false))
        assertFalse(h.canUndo || h.canRedo)
    }

    @Test fun addingPagesKeepsThePlace() {
        val v = Viewport(600f, 800f)
        v.resize(1200f, 1000f)
        v.scrollTo(300f)
        val before = v.offsetY
        v.setContent(600f, 2400f)
        assertEquals(before, v.offsetY, 0.001f)
        assertEquals(2f, v.scale, 0.001f)
    }

    @Test fun aWiderPageRefitsAndKeepsTheTopLine() {
        val v = Viewport(420f, 2000f)
        v.resize(840f, 1000f)
        v.scrollTo(500f)
        v.setContent(600f, 2000f)
        assertEquals(1.4f, v.scale, 0.001f)
        assertEquals(500f, -v.offsetY / v.scale, 0.01f)
    }
}
