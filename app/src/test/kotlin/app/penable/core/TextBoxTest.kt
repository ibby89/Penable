/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TextBoxTest {
    @get:Rule val temp = TemporaryFolder()

    private val box = TextBox(
        7, 3, 40.5f, -2f, 260f, "الاهتزاز (damping) 😀\n‏new line\n中文 हिन्दी עברית",
        listOf(Span(0, 4, Mark.BOLD), Span(2, 9, Mark.COLOR, 0xFFB3261E.toInt())),
        listOf(ListKind.BULLET, ListKind.CHECKED), Font.NASKH, 18f, -1, 0x11223344, Align.END, true,
    )

    @Test fun textSurvivesEncodingInAnyScript() = assertEquals(box, decodeText(7, 3, encodeText(box)))

    @Test fun longTextIsCompressed() {
        val long = box.copy(text = "the same words again. ".repeat(200), spans = emptyList())
        assertTrue(encodeText(long).size < long.text.length / 5)
        assertEquals(long, decodeText(7, 3, encodeText(long)))
    }

    @Test fun journalKeepsTextBesideInk() {
        val file = File(temp.root, "p.rnj")
        val ink = StrokeData(1, Tool.PEN, -1, 2f, floatArrayOf(1f, 1f, 0f, .5f, 0f, 0f))
        Journal(file).apply {
            load()
            append(Edit(listOf(ink), emptyList(), addedText = listOf(box)))
            close()
        }
        val changed = box.copy(id = 8, text = "changed", spans = emptyList())
        Journal(file).apply {
            assertEquals(1, load().size)
            assertEquals(listOf(box), texts.values.toList())
            append(Edit(emptyList(), emptyList(), addedText = listOf(changed), removedText = listOf(box)))
            close()
        }
        Journal(file).apply {
            load()
            assertEquals(listOf(changed), texts.values.toList())
        }
    }

    @Test fun listKindsFollowTheirParagraphs() {
        val lists = listOf(ListKind.CHECKED, ListKind.NUMBER)
        assertEquals(listOf(ListKind.CHECKED, ListKind.CHECK, ListKind.NUMBER), editLists(lists, 0, 0, 1))
        assertEquals(listOf(ListKind.CHECKED), editLists(lists, 0, 1, 0))
        assertEquals(listOf(ListKind.NONE, ListKind.NONE), editLists(emptyList(), 0, 0, 1))
        assertEquals(2, listNumber(listOf(ListKind.NUMBER, ListKind.NUMBER), 1))
        assertEquals(1, listNumber(listOf(ListKind.BULLET, ListKind.NUMBER), 1))
    }

    @Test fun forcingDirectionKeepsStylesOnTheirWords() {
        val plain = box.copy(text = "ab\ncd", spans = listOf(Span(3, 5, Mark.BOLD)))
        val forced = withDirection(plain, RLM)
        assertEquals("\u200Fab\n\u200Fcd", forced.text)
        assertEquals("cd", forced.spans[0].let { forced.text.substring(it.start, it.end) })
        assertEquals(RLM, forcedDirection(forced.text))
        assertEquals(plain, withDirection(forced, null))
        assertEquals(null, forcedDirection(plain.text))
    }

    @Test fun marksSplitAndMerge() {
        var spans = mark(emptyList(), 0, 10, Mark.BOLD, true)
        spans = mark(spans, 3, 5, Mark.BOLD, false)
        assertEquals(listOf(Span(0, 3, Mark.BOLD), Span(5, 10, Mark.BOLD)), spans)
        assertFalse(covered(spans, 0, 10, Mark.BOLD))
        spans = mark(spans, 3, 5, Mark.BOLD, true)
        assertEquals(listOf(Span(0, 10, Mark.BOLD)), spans)
        assertTrue(covered(spans, 2, 8, Mark.BOLD))
    }

    @Test fun sizesAndIndentsSurviveEncodingAndScaling() {
        val sized = box.copy(spans = listOf(Span(0, 4, Mark.SIZE, 2400)), indents = listOf(0, 2, 0))
        val back = decodeText(7, 3, encodeText(sized))
        assertEquals(sized.copy(indents = listOf(0, 2)), back)
        assertEquals(4800, sized.transformed(Affine.scale(2f, 0f, 0f), 8).spans[0].value)
    }

    @Test fun subPointsDoNotRestartNumbering() {
        val lists = List(4) { ListKind.NUMBER }
        val indents = listOf(0, 1, 1, 0)
        assertEquals(listOf(1, 1, 2, 2), List(4) { listNumber(lists, it, indents) })
        assertEquals(listOf(0, 1, 1, 1, 0), editIndents(indents, 1, 0, 1))
    }

    @Test fun savingADraftOverAndOverDoesNotGrowTheFile() {
        val file = java.io.File.createTempFile("draft", ".rnj").apply { delete() }
        val journal = Journal(file).apply { load() }
        journal.append(Edit(emptyList(), emptyList(), addedText = listOf(box.copy(id = 1, order = 1))))
        // The first draft takes the place of the box, and later ones that of the draft before.
        repeat(300) {
            journal.append(Edit(emptyList(), emptyList(), addedText = listOf(box.copy(id = 9, order = 1, text = "draft $it", spans = emptyList(), lists = emptyList())), removedText = listOf(box.copy(id = 1))))
        }
        val long = file.length()
        journal.load()
        assertEquals(listOf("draft 299"), journal.texts.values.map { it.text })
        assertEquals(listOf("draft 299"), journal.peekTexts().map { it.text })
        assertTrue(file.length() < long / 50)
        journal.close()
        file.delete()
    }

    @Test fun lookingAtAnEmptyPageLeavesNoFile() {
        val file = java.io.File.createTempFile("empty", ".rnj").apply { delete() }
        val journal = Journal(file)
        assertTrue(journal.load().isEmpty())
        assertFalse(file.exists())
        journal.append(Edit(emptyList(), emptyList(), addedText = listOf(box.copy(id = 1, order = 1))))
        assertEquals(1, Journal(file).apply { load() }.texts.size)
        journal.close()
        file.delete()
    }
}
