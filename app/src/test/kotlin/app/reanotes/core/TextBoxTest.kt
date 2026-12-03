/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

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
}
