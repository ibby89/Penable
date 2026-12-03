/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core.pdf

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTest {
    private val content = "BT /F 12 Tf 10 10 Td (Hi \\(there\\)) Tj ET"

    private fun objects(rotate: Int) = listOf(
        "<</Type/Catalog/Pages 2 0 R/Outlines 5 0 R>>",
        "<</Type/Pages/Kids[3 0 R]/Count 1/MediaBox[0 0 200 300]>>",
        "<</Type/Page/Parent 2 0 R/Contents 4 0 R/Rotate $rotate>>",
        "<</Length ${content.length}>>\nstream\n$content\nendstream",
        "<</Type/Outlines/First 6 0 R/Last 6 0 R>>",
        "<</Title(Start)/Parent 5 0 R/Dest[3 0 R/Fit]>>",
    )

    /** A small file with a classic cross-reference table. */
    private fun plain(rotate: Int = 0, trailer: String = ""): ByteArray {
        val out = StringBuilder("%PDF-1.7\n")
        val offsets = objects(rotate).mapIndexed { i, body ->
            out.length.also { out.append("${i + 1} 0 obj\n$body\nendobj\n") }
        }
        val start = out.length
        out.append("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { out.append(String.format("%010d 00000 n \n", it)) }
        out.append("trailer\n<</Size ${offsets.size + 1}/Root 1 0 R$trailer>>\nstartxref\n$start\n%%EOF\n")
        return out.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun deflate(data: ByteArray) = ByteArrayOutputStream().also { out ->
        DeflaterOutputStream(out).use { it.write(data) }
    }.toByteArray()

    /** The same file with its objects in an object stream and a cross-reference stream. */
    private fun compact(): ByteArray {
        val all = objects(0)
        val inside = all.indices.filter { it != 3 }
        val body = StringBuilder()
        val head = StringBuilder()
        inside.forEach { head.append("${it + 1} ${body.length} "); body.append(all[it]).append('\n') }
        val packed = deflate((head.toString() + body).toByteArray())
        val out = ByteArrayOutputStream()
        fun put(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        put("%PDF-1.7\n")
        val stream = out.size()
        put("4 0 obj\n${all[3]}\nendobj\n")
        val holder = out.size()
        put("7 0 obj\n<</Type/ObjStm/N ${inside.size}/First ${head.length}/Filter/FlateDecode/Length ${packed.size}>>\nstream\n")
        out.write(packed)
        put("\nendstream\nendobj\n")
        val table = out.size()
        val rows = ByteArrayOutputStream()
        for (num in 0..8) {
            val (type, a, b) = when {
                num - 1 in inside -> Triple(2, 7, inside.indexOf(num - 1))
                num == 4 -> Triple(1, stream, 0)
                num == 7 -> Triple(1, holder, 0)
                num == 8 -> Triple(1, table, 0)
                else -> Triple(0, 0, 0)
            }
            rows.write(byteArrayOf(type.toByte(), (a shr 8).toByte(), a.toByte(), b.toByte()))
        }
        val xref = deflate(rows.toByteArray())
        put("8 0 obj\n<</Type/XRef/Size 9/W[1 2 1]/Root 1 0 R/Filter/FlateDecode/Length ${xref.size}>>\nstream\n")
        out.write(xref)
        put("\nendstream\nendobj\nstartxref\n$table\n%%EOF\n")
        return out.toByteArray()
    }

    private fun write(source: PdfFile, marks: List<Annot> = emptyList(), bookmark: String? = null): PdfFile {
        val out = ByteArrayOutputStream()
        PdfWriter(out).write(listOf(OutPage(source, 0, marks, bookmark)))
        return PdfFile(out.toByteArray())
    }

    private fun contentOf(pdf: PdfFile) = String((pdf.resolve(pdf.page(0)["Contents"]) as Stream).data)

    @Test fun readsPlainCompactAndDamagedFiles() {
        val whole = plain()
        val damaged = "junk\n".toByteArray() + whole.copyOf(String(whole, Charsets.ISO_8859_1).indexOf("xref"))
        for (bytes in listOf(whole, compact(), damaged)) {
            val pdf = PdfFile(bytes)
            assertEquals(1, pdf.pages.size)
            assertEquals(listOf(Contents("Start", 0, 0)), pdf.contents())
            assertEquals(content, contentOf(write(pdf)))
        }
    }

    @Test fun refusesProtectedAndUnreadableFiles() {
        assertThrows(Encrypted::class.java) { PdfFile(plain(trailer = "/Encrypt<</V 1>>")) }
        assertThrows(java.io.IOException::class.java) { PdfFile("not a pdf".toByteArray()) }
    }

    @Test fun marksLandWhereTheyWereMadeOnTurnedPages() {
        // A mark 20 to 40 from the left and 10 to 15 from the top of the page as shown.
        val expected = mapOf(
            0 to listOf(20.0, 285.0, 40.0, 290.0),
            90 to listOf(10.0, 20.0, 15.0, 40.0),
            180 to listOf(160.0, 10.0, 180.0, 15.0),
            270 to listOf(185.0, 260.0, 190.0, 280.0),
        )
        for ((turn, rect) in expected) {
            val mark = Annot.Text(Annot.TextKind.HIGHLIGHT, floatArrayOf(20f, 10f, 40f, 15f), 0x66FFD60A)
            val out = write(PdfFile(plain(turn)), listOf(mark))
            val annotation = out.dict((out.page(0)["Annots"] as List<*>).single())!!
            assertEquals(Name("Highlight"), annotation["Subtype"])
            assertArrayEquals("turned $turn", rect.toDoubleArray(), out.numbers(annotation["Rect"])!!.toDoubleArray(), 0.001)
        }
    }

    @Test fun annotationsAreDrawnIntoTheDisplayCopy() {
        assertEquals(false, PdfWriter(ByteArrayOutputStream()).writeForDisplay(PdfFile(plain())))
        val ink = Annot.Ink(listOf(floatArrayOf(10f, 10f, 50f, 10f, 50f, 12f)), floatArrayOf(10f, 11f, 50f, 11f), 2f, -0x1000000, false)
        val marked = write(PdfFile(plain()), listOf(ink))
        val bytes = ByteArrayOutputStream()
        assertTrue(PdfWriter(bytes).writeForDisplay(marked))
        val shown = PdfFile(bytes.toByteArray())
        val page = shown.page(0)
        assertEquals(null, page["Annots"])
        assertEquals(3, (page["Contents"] as List<*>).size)
        assertEquals(1, shown.dict(shown.dict(page["Resources"])!!["XObject"])!!.size)
    }

    /** A page whose font maps codes to Arabic letters, drawn right to left with a vowel mark apart. */
    @Test fun readsArabicByWhereTheLettersAre() {
        val map = "1 beginbfchar <41> <0645> endbfchar 1 beginbfchar <42> <062F> endbfchar " +
            "1 beginbfchar <43> <064E> endbfchar 1 beginbfchar <44> <0644 0627> endbfchar"
        // Drawn: dal at the left, then the mark raised, then meem, then the joined lam-alef at the right.
        val drawing = "BT /F 10 Tf 20 100 Td (B) Tj 5 4 Td (C) Tj 1 -4 Td (A) Tj 6 0 Td (D) Tj ET"
        val bodies = listOf(
            "<</Type/Catalog/Pages 2 0 R>>",
            "<</Type/Pages/Kids[3 0 R]/Count 1/MediaBox[0 0 200 300]>>",
            "<</Type/Page/Parent 2 0 R/Contents 4 0 R/Resources<</Font<</F 5 0 R>>>>>>",
            "<</Length ${drawing.length}>>\nstream\n$drawing\nendstream",
            "<</Type/Font/Subtype/TrueType/FirstChar 65/Widths[600 600 0 600]/ToUnicode 6 0 R>>",
            "<</Length ${map.length}>>\nstream\n$map\nendstream",
        )
        val out = StringBuilder("%PDF-1.7\n")
        bodies.forEachIndexed { i, body -> out.append("${i + 1} 0 obj\n$body\nendobj\n") }
        out.append("trailer\n<</Root 1 0 R>>\n")
        val line = PdfFile(out.toString().toByteArray(Charsets.ISO_8859_1)).text(0).single()
        assertEquals("\u0644\u0627\u0645\u062F", line.text)
        assertTrue(line.exact)
        // The last letter read is the leftmost.
        assertEquals(20f, line.around(3, 3)[0], 0.01f)
    }

    @Test fun picturePagesAreReadableFiles() {
        val out = ByteArrayOutputStream()
        PdfWriter(out).writePicture(100f, 50f, 4, 2) { _, row -> row.fill(7) }
        val pdf = PdfFile(out.toByteArray())
        assertEquals(1, pdf.pages.size)
        assertTrue(pdf.text(0).isEmpty())
    }

    @Test fun picturesCanBeChangedWhileCopying() {
        val out = ByteArrayOutputStream()
        PdfWriter(out).writePicture(100f, 50f, 40, 20) { _, row -> row.fill(7) }
        val copy = ByteArrayOutputStream()
        PdfWriter(copy).writeCopy(PdfFile(out.toByteArray())) { Stream(it.dict + ("Width" to 1), ByteArray(3)) }
        val pdf = PdfFile(copy.toByteArray())
        val picture = pdf.resolve(pdf.dict(pdf.dict(pdf.page(0)["Resources"])!!["XObject"])!!["P"]) as Stream
        assertEquals(3, picture.data.size)
        assertEquals(1L, picture.dict["Width"])
    }

    @Test fun bookmarksJoinTheContents() {
        val out = write(PdfFile(plain()), bookmark = "اختبار")
        assertEquals(
            listOf("Start", "Bookmarks", "اختبار"),
            out.contents().map { it.title },
        )
        assertTrue(out.contents().all { it.page == 0 })
    }
}
