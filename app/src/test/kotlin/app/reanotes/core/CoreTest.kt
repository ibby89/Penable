/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun stroke(id: Long, vararg xy: Float) = StrokeData(
    id, Tool.PEN, -1, 2f,
    FloatArray(xy.size / 2 * STRIDE).also {
        for (i in 0 until xy.size / 2) {
            it[i * STRIDE] = xy[i * 2]
            it[i * STRIDE + 1] = xy[i * 2 + 1]
        }
    },
)

private fun add(vararg s: StrokeData) = Edit(s.toList(), emptyList())
private fun remove(vararg s: StrokeData) = Edit(emptyList(), s.toList())

class JournalTest {
    @get:Rule val folder = TemporaryFolder()
    private fun file() = File(folder.root, "page.rnj")
    private fun reload() = Journal(file()).load()
    private fun write(vararg edits: Edit) = Journal(file()).apply {
        load()
        edits.forEach { append(it) }
        close()
    }

    @Test fun roundTrip() {
        val a = stroke(1, 0f, 0f, 5f, 6f)
        write(add(a))
        val read = reload().getValue(1)
        assertArrayEquals(a.samples, read.samples, 0.004f)
        assertEquals(a.tool, read.tool)
        assertEquals(a.color, read.color)
        assertEquals(a.size, read.size, 0f)
    }

    @Test fun removeAndRestoreKeepsDrawingOrder() {
        val a = stroke(1, 0f, 0f)
        val b = stroke(2, 1f, 1f)
        write(add(a), add(b), remove(a), add(a))
        assertEquals(listOf(1L, 2L), reload().keys.toList())
    }

    @Test fun tornLastRecordIsCutOffAndWritingContinues() {
        val a = stroke(1, 0f, 0f)
        write(add(a))
        val good = file().length()
        write(add(stroke(2, 1f, 1f)))
        // Every possible length of a half-written second record.
        val full = file().readBytes()
        for (length in good + 1 until full.size) {
            file().writeBytes(full.copyOf(length.toInt()))
            assertEquals(listOf(1L), reload().keys.toList())
            assertEquals(good, file().length())
        }
        write(add(stroke(3, 2f, 2f)))
        assertEquals(listOf(1L, 3L), reload().keys.toList())
    }

    @Test fun flippedByteIsDetected() {
        write(add(stroke(1, 0f, 0f)), add(stroke(2, 1f, 1f)))
        RandomAccessFile(file(), "rw").use {
            it.seek(file().length() - 1)
            it.write(0x5A)
        }
        assertEquals(listOf(1L), reload().keys.toList())
    }

    @Test fun piecesKeepTheirPlaceAfterReload() {
        val parent = stroke(1, 0f, 0f, 9f, 0f)
        val above = stroke(2, 1f, 1f)
        val piece = StrokeData(3, Tool.PEN, -1, 2f, parent.samples, parent.order)
        write(add(parent), add(above), Edit(listOf(piece), listOf(parent)))
        assertEquals(listOf(3L, 2L), reload().values.sortedWith(drawingOrder).map { it.id })
    }

    @Test fun aCutOffReplacementNeverLosesTheOriginal() {
        val original = stroke(1, 0f, 0f, 9f, 0f)
        write(add(original))
        val good = file().length().toInt()
        write(Edit(listOf(stroke(2, 0f, 0f), stroke(3, 9f, 0f)), listOf(original)))
        val full = file().readBytes()
        for (length in good until full.size) {
            file().writeBytes(full.copyOf(length))
            assertTrue(1L in reload())
        }
    }

    @Test fun unknownFileIsKeptAside() {
        file().writeText("not a journal at all")
        assertTrue(reload().isEmpty())
        val aside = folder.root.listFiles()!!.single { "unreadable" in it.name }
        assertEquals("not a journal at all", aside.readText())
    }

    @Test fun compactionKeepsLiveStrokes() {
        val all = (1L..500L).map { stroke(it, it.toFloat(), 0f) }
        write(add(*all.toTypedArray()), remove(*all.take(400).toTypedArray()))
        val before = file().length()
        assertEquals(100, reload().size)
        assertTrue(file().length() < before / 2)
        assertEquals(100, reload().size)
    }
}

class HistoryTest {
    @Test fun undoRedoAndRedoIsDroppedByANewEdit() {
        val h = History()
        assertNull(h.undo())
        val a = stroke(1, 0f, 0f)
        h.record(add(a))
        assertEquals(listOf(a), h.undo()!!.removed)
        assertTrue(h.canRedo)
        assertEquals(listOf(a), h.redo()!!.added)
        h.undo()
        h.record(add(stroke(2, 0f, 0f)))
        assertFalse(h.canRedo)
    }

    @Test fun limitDropsTheOldest() {
        val h = History(limit = 2)
        repeat(3) { h.record(add(stroke(it.toLong(), 0f, 0f))) }
        h.undo()
        h.undo()
        assertFalse(h.canUndo)
    }
}

class GeometryTest {
    private val line = stroke(1, 0f, 0f, 100f, 0f)

    @Test fun sweepAcrossHits() = assertTrue(line.hitBy(50f, -20f, 50f, 20f, 1f))
    @Test fun tapOnLineHits() = assertTrue(line.hitBy(30f, 1f, 30f, 1f, 1f))
    @Test fun nearMissDoesNotHit() = assertFalse(line.hitBy(30f, 5f, 60f, 5f, 2f))
    @Test fun dotCanBeErased() = assertTrue(stroke(2, 10f, 10f).hitBy(0f, 10f, 20f, 10f, 1f))
}

class ViewportTest {
    private fun viewport() = Viewport(100f, 200f).apply { resize(400f, 600f) }

    @Test fun fitsWidth() = assertEquals(4f, viewport().scale, 0f)

    @Test fun zoomKeepsTheFocusedPointStill() {
        val v = viewport()
        val before = (150f - v.offsetX) / v.scale
        v.transform(150f, 300f, 2f, 0f, 0f)
        assertEquals(before, (150f - v.offsetX) / v.scale, 0.001f)
    }

    @Test fun zoomAndPanAreClamped() {
        val v = viewport()
        v.transform(0f, 0f, 1000f, 9999f, 9999f)
        assertEquals(32f, v.scale, 0f)
        assertEquals(0f, v.offsetX, 0f)
        assertEquals(0f, v.offsetY, 0f)
        v.transform(0f, 0f, 0.0001f, 0f, 0f)
        assertEquals(2f, v.scale, 0f)
        assertEquals(100f, v.offsetX, 0f) // smaller than the view: centred
    }
}

class RubberTest {
    private val line = stroke(1, 0f, 0f, 100f, 0f) // two samples only, like a fast flick
    private fun xs(piece: FloatArray) = (0 until piece.size / STRIDE).map { piece[it * STRIDE] }

    @Test fun untouchedGivesNull() = assertNull(line.cut(50f, 20f, 60f, 20f, 3f))

    @Test fun cuttingTheMiddleLeavesTwoPiecesStoppingAtTheEraser() {
        val pieces = line.cut(50f, -10f, 50f, 10f, 4f)!!
        assertEquals(2, pieces.size)
        // Reach is radius 4 plus half the width 1; the walk is accurate to reach / 4.
        assertEquals(0f, xs(pieces[0]).first(), 0f)
        assertEquals(45f, xs(pieces[0]).last(), 1.3f)
        assertTrue(xs(pieces[0]).last() < 45f)
        assertEquals(55f, xs(pieces[1]).first(), 1.3f)
        assertTrue(xs(pieces[1]).first() > 55f)
        assertEquals(100f, xs(pieces[1]).last(), 0f)
    }

    @Test fun cuttingAnEndLeavesOnePiece() = assertEquals(1, line.cut(0f, 0f, 0f, 0f, 5f)!!.size)
    @Test fun coveringEverythingLeavesNothing() = assertTrue(line.cut(0f, 0f, 100f, 0f, 5f)!!.isEmpty())
    @Test fun aDotIsRemoved() = assertTrue(stroke(2, 5f, 5f).cut(5f, 5f, 5f, 5f, 1f)!!.isEmpty())

    @Test fun largestSizeLightsTheThickPreset() {
        assertEquals(4, nearestPreset(5, listOf(1, 2, 4)))
        assertEquals(1, nearestPreset(0, listOf(1, 2, 4)))
    }
}

class PressureTest {
    @Test fun mediumIsUntouched() = assertEquals(0.37f, shapePressure(0.37f, 1), 0f)

    @Test fun softIsStrongerAndFirmWeakerWithTheSameEnds() {
        assertTrue(shapePressure(0.3f, 0) > 0.3f)
        assertTrue(shapePressure(0.3f, 2) < 0.3f)
        for (r in 0..2) {
            assertEquals(0f, shapePressure(0f, r), 0f)
            assertEquals(1f, shapePressure(1f, r), 0f)
        }
    }
}
