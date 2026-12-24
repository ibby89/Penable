/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PictureTest {
    @get:Rule val folder = TemporaryFolder()

    private fun box(picture: Picture?) = TextBox(5, 5, 10f, 20f, 200f, "", picture = picture)

    @Test fun storedAndRead() {
        val picture = Picture("abc.jpg", 0.75f, 3, 0.25f, 0f, 1f, 0.5f)
        val read = decodeText(5, 5, encodeText(box(picture)))
        assertEquals("abc.jpg", read.picture?.file)
        assertEquals(3, read.picture?.turn)
        assertEquals(0.25f, read.picture!!.left, 0.0001f)
        assertEquals(0.5f, read.picture!!.bottom, 0.0001f)
        assertEquals(null, decodeText(5, 5, encodeText(box(null))).picture)
    }

    @Test fun turnedBoxes() {
        val words = box(null).copy(text = "مرحبا", angle = 0.5f)
        assertEquals(0.5f, decodeText(5, 5, encodeText(words)).angle, 0f)
        val both = box(Picture("a.jpg", 1f)).copy(angle = -1f)
        assertEquals(-1f, decodeText(5, 5, encodeText(both)).angle, 0f)
        // A quarter turn about the box's own middle leaves its middle where it was.
        val turn = Affine.turn((Math.PI / 2).toFloat(), 110f, 45f)
        val next = box(null).transformed(turn, 6, height = 50f)
        assertEquals(10f, next.x, 0.01f)
        assertEquals(20f, next.y, 0.01f)
    }

    @Test fun turningAndCropping() {
        val rect = floatArrayOf(0.1f, 0.2f, 0.5f, 0.9f)
        assertArrayEquals(floatArrayOf(0.1f, 0.1f, 0.8f, 0.5f), turned(rect, 1), 0.0001f)
        assertArrayEquals(rect, turned(turned(rect, 3), 1), 0.0001f)
        val sideways = Picture("a", 0.5f, 1)
        assertEquals(2f, sideways.shape, 0.0001f)
        assertArrayEquals(rect, sideways.cropped(rect).shownCrop(), 0.0001f)
    }

    @Test fun unusedPicturesGoAndUsedOnesStay() {
        val library = Library(folder.root)
        val book = library.createNotebook(ROOT, "a", 0, Paper.PLAIN, PageSize.A4)
        val used = library.imageFile("used.jpg").apply { writeText("x") }
        val unused = library.imageFile("unused.jpg").apply { writeText("x") }
        val held = library.imageFile("held.jpg").apply { writeText("x") }
        Journal(library.pageFile(book.pages[0].id)).apply {
            load()
            append(Edit(emptyList(), emptyList(), addedText = listOf(box(Picture("used.jpg", 1f)))))
            close()
        }
        val copy = library.duplicate(book.id, "b")!!
        library.sweepImages(setOf("held.jpg"))
        assertTrue(used.exists() && held.exists())
        assertFalse(unused.exists())
        library.destroy(book.id)
        assertTrue(used.exists())
        library.destroy(copy.id)
        assertFalse(used.exists())
    }

    @Test fun sweepingLeavesOpenPagesAlone() {
        val library = Library(folder.root)
        val page = library.createNotebook(ROOT, "a", 0, Paper.PLAIN, PageSize.A4).pages[0]
        library.imageFile("unused.jpg").writeText("x")
        fun stroke(id: Long) = StrokeData(id, Tool.PEN, 0, 1f, FloatArray(STRIDE))
        val open = Journal(library.pageFile(page.id)).apply { load() }
        // Enough taken away that loading the page would write it afresh.
        val many = (1L..300L).map { stroke(it) }
        open.append(Edit(many, emptyList()))
        open.append(Edit(emptyList(), many))
        library.sweepImages()
        assertFalse(library.imageFile("unused.jpg").exists())
        open.append(Edit(listOf(stroke(999)), emptyList()))
        open.close()
        assertEquals(setOf(999L), Journal(library.pageFile(page.id)).load().keys.toSet())
    }

    @Test fun picturesStayWhenAPageCannotBeRead() {
        val library = Library(folder.root)
        val page = library.createNotebook(ROOT, "a", 0, Paper.PLAIN, PageSize.A4).pages[0]
        val picture = library.imageFile("a.jpg").apply { writeText("x") }
        library.pageFile(page.id).writeText("from the future")
        library.sweepImages()
        assertTrue(picture.exists())
    }
}
