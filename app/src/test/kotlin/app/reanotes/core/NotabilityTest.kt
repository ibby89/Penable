/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A binary plist writer, only as much as these tests need. */
private fun plist(root: Any): ByteArray {
    val objects = ArrayList<Any>()
    val children = ArrayList<List<Int>>()
    fun add(v: Any): Int {
        val at = objects.size
        objects.add(v)
        children.add(emptyList())
        children[at] = when (v) {
            is List<*> -> v.map { add(it!!) }
            is Map<*, *> -> v.keys.map { add(it!!) } + v.values.map { add(it!!) }
            else -> emptyList()
        }
        return at
    }
    add(root)
    val out = ByteArrayOutputStream()
    val d = DataOutputStream(out)
    d.writeBytes("bplist00")
    fun head(kind: Int, n: Int) {
        if (n < 15) d.writeByte(kind shl 4 or n) else {
            d.writeByte(kind shl 4 or 15)
            d.writeByte(0x12)
            d.writeInt(n)
        }
    }
    val offsets = objects.indices.map { i ->
        val offset = d.size()
        when (val v = objects[i]) {
            is Int -> { d.writeByte(0x13); d.writeLong(v.toLong()) }
            is Double -> { d.writeByte(0x23); d.writeDouble(v) }
            is String -> { head(6, v.length); d.writeChars(v) }
            is ByteArray -> { head(4, v.size); d.write(v) }
            is Uid -> { d.writeByte(0x83); d.writeInt(v.index) }
            is List<*> -> { head(10, v.size); children[i].forEach { d.writeShort(it) } }
            is Map<*, *> -> { head(13, v.size); children[i].forEach { d.writeShort(it) } }
        }
        offset
    }
    val table = d.size()
    offsets.forEach { d.writeInt(it) }
    d.write(ByteArray(6))
    d.writeByte(4)
    d.writeByte(2)
    d.writeLong(objects.size.toLong())
    d.writeLong(0)
    d.writeLong(table.toLong())
    return out.toByteArray()
}

private fun floats(vararg v: Float) = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    .apply { v.forEach { putFloat(it) } }.array()

private fun ints(vararg v: Int) = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    .apply { v.forEach { putInt(it) } }.array()

class NotabilityTest {
    /** One curve on the second page, one straight line drawn before it, and a text box. */
    private fun session(
        points: Int = 4, words: String = "Title\nbody text\nmore", extra: Map<String, Any> = emptyMap(),
        top: Map<String, Any> = emptyMap(),
    ): ByteArray {
        val line = mapOf(
            "startPt" to listOf(0.0, 10.0), "endPt" to listOf(100.0, 10.0),
            "appearance" to mapOf("strokeWidth" to 1.0, "strokeColor" to mapOf("rgba" to listOf(1.0, 0.0, 0.0, 1.0))),
        )
        val hash = mapOf(
            "curvesnumpoints" to ints(points),
            // 612 units wide, so a unit is a point: y 900 is on page two.
            "curvespoints" to floats(10f, 900f, 20f, 900f, 30f, 900f, 40f, 900f),
            "curvesfractionalwidths" to floats(1f, 1f),
            "curveswidth" to floats(2f),
            "curvescolors" to byteArrayOf(0, 0, -1, 68),
            "shapes" to plist(mapOf("kinds" to listOf("line"), "indices" to listOf(0), "shapes" to listOf(line))),
        )
        val text = mapOf(
            "stringKey" to words,
            "subRangesKey" to listOf(
                run("{0, 6}", "AvenirNext-Bold", 24, 0),
                run("{6, 10}", "AvenirNext-Regular", 14, 0),
                run("{16, 4}", "AvenirNext-Regular", 14, 1),
            ),
        )
        val rich = mapOf(
            "reflowState" to mapOf("pageWidthInDocumentCoordsKey" to 612.0),
            "Handwriting Overlay" to mapOf("SpatialHash" to hash),
            "mediaObjects" to listOf(
                mapOf(
                    "documentContentOrigin" to "{50, 100}", "unscaledContentSize" to "{200, 80}",
                    "textStore" to mapOf("attributedString" to text),
                ),
            ),
        )
        return plist(mapOf("\$objects" to listOf("\$null", mapOf("richText" to rich + extra) + top), "\$top" to mapOf("root" to Uid(1))))
    }

    private fun run(range: String, font: String, size: Int, list: Int) = mapOf(
        "subRangeRangeKey" to range,
        "subRangeFontKey" to mapOf("NSFontNameAttribute" to font, "NSFontSizeAttribute" to size),
        "subRangeOtherAttributesKey" to mapOf("indent-level" to 0, "indent-decoration-style" to list),
    )

    @Test fun inkShapesAndTextComeAcross() {
        val note = readNotability(session()) { null }
        assertEquals(2, note.pages.size)
        val box = note.pages[0].texts.single()
        assertEquals("Title\nbody text\nmore", box.text)
        assertEquals(14f, box.size)
        assertEquals(listOf(0, 0, 1), box.indents)
        assertEquals(2400, box.spans.single { it.mark == Mark.SIZE }.value)
        // The line is on page one; the highlighter curve moved up onto page two.
        assertEquals(Tool.SHAPE, note.pages[0].strokes.single().tool)
        val curve = note.pages[1].strokes.single()
        assertEquals(Tool.HIGHLIGHTER, curve.tool)
        assertEquals(900f - 803.25f, curve.y(0), 0.01f)
        assertEquals(25f, curve.x(0), 0.01f)
        // Drawn in the order the note gives.
        assert(note.pages[0].strokes[0].order < curve.order)
    }

    @Test fun textAfterALargeGapStaysDown() {
        val boxes = readNotability(session(words = "Title\n\n\n\nbody")) { null }.pages[0].texts
        assertEquals(listOf("Title", "body"), boxes.map { it.text })
        assert(boxes[1].y - boxes[0].y > 60)
    }

    @Test fun damagedFilesAreRefused() {
        assertThrows(IOException::class.java) { readNotability(session(points = 700)) { null } }
        assertThrows(IOException::class.java) { readNotability(session().copyOf(200)) { null } }
        assertThrows(IOException::class.java) { readPlist("not a plist at all, but long enough to check".toByteArray()) }
    }

    @Test fun aPdfBehindThePagesIsKept() {
        val extra = mapOf(
            "pdfFiles" to listOf(mapOf("pdfFileName" to "a.pdf")),
            "pageLayoutArray" to listOf(1, 2, 3).map { mapOf("kPageLayoutPDFPageNumberKey" to it) },
        )
        // Half as wide as the note, so everything on the pages is halved with them.
        val modern = extra + ("NBNoteTakingSessionDocumentPaperLayoutModelKey" to emptyMap<String, Any>())
        // The model sits beside the text, not inside it.
        val note = readNotability(session(extra = extra, top = modern.filterKeys { it.startsWith("NB") }), { List(3) { 306f to 396f } }) { null }
        assertEquals(listOf(0, 1, 2), note.pages.map { it.index })
        assertEquals("PDFs/a.pdf", note.pages[0].pdf)
        assertEquals(396f, note.pages[0].height)
        // 900 down the note is past the first page, 792 tall at full width.
        val curve = note.pages[1].strokes.single()
        assertEquals((900f - 792f) / 2, curve.y(0), 0.01f)
        assertEquals(12.5f, curve.x(0), 0.01f)
    }

    @Test fun blankPagesAfterASlideArePaperSized() {
        val extra = mapOf(
            "pdfFiles" to listOf(mapOf("pdfFileName" to "a.pdf")),
            "pageLayoutArray" to listOf(mapOf("kPageLayoutPDFPageNumberKey" to 1)),
        )
        val note = readNotability(session(extra = extra), { listOf(800f to 450f) }) { null }
        assertEquals(803.25f, note.pages[1].height)
    }

    @Test fun anOldNoteCentresANarrowPdf() {
        val extra = mapOf(
            "pdfFiles" to listOf(mapOf("pdfFileName" to "a.pdf")),
            "pageLayoutArray" to listOf(mapOf("kPageLayoutPDFPageNumberKey" to 1)),
        )
        val note = readNotability(session(extra = extra), { listOf(596f to 842f) }) { null }
        // The line on page one moves left by half the 16 points, unstretched.
        assertEquals(15f - 8f, note.pages[0].strokes.single().x(0), 0.01f)
    }

    @Test fun notesInAZipKeepTheirFolders() {
        val found = notesIn(
            sequenceOf("Top/", "Top/دروس/One.note", "__MACOSX/Top/._One.note", "Top/a.pdf", "../up.note", "Two.NOTE"),
        )
        assertEquals(listOf(listOf("Top", "دروس") to "One", emptyList<String>() to "Two"), found.map { it.folders to it.name })
    }
}
