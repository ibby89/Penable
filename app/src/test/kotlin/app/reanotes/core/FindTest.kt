/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FindTest {
    private fun words(text: String, query: String) = findAll(text, query).map { text.substring(it) }

    @Test fun ignoresCaseAccentsAndArabicVowels() {
        assertEquals(listOf("Damp", "damp"), words("Damped, damping", "damp"))
        assertEquals(listOf("café", "CAFE"), words("café CAFE", "cafe"))
        assertEquals(listOf("المخمَّد"), words("الاهتزاز المخمَّد هنا", "المخمد"))
        assertEquals(listOf("مـــد"), words("مـــد", "مد"))
        assertEquals(listOf("文本"), words("中文本", "文本"))
        assertTrue(words("abc", "").isEmpty())
        assertTrue(words("abc", "z").isEmpty())
    }

    /** The strings Android's engine gave for a PDF made on a Mac. */
    @Test fun findsArabicAsPdfsGiveItBack() {
        fun found(text: String, query: String) = findAll(text, query, extracted = true).size
        assertEquals(1, found("االهتزاز املخَّ", "الاهتزاز"))
        assertEquals(1, found("سعة الاھتزاز مع", "الاهتزاز"))
        assertEquals(1, found("ویسمى ذلك التخمید.", "التخميد"))
        assertEquals(1, found("ورحمة الله", "الله"))
        assertEquals(1, found("ﺍﻟﺴﻼﻡ", "السلام"))
        assertEquals(1, found("سنة ٢٥", "25"))
        assertEquals(1, found("one\r\ntwo", "one two"))
        assertEquals(1, found("مالس", "سلام"))
        assertEquals(0, found("االهتزاز", "الزمن"))
        // Typed text is as typed: no letters are taken to be swapped.
        assertEquals(0, findAll("االهتزاز", "الاهتزاز").size)
    }

    @Test fun marksOnTextAreErasedWhole() {
        val mark = StrokeData(1, Tool.TEXT_HIGHLIGHT, -1, 0f, FloatArray(2 * STRIDE).also {
            it[0] = 10f; it[1] = 10f; it[STRIDE] = 110f; it[STRIDE + 1] = 24f
        })
        assertEquals(emptyList<FloatArray>(), mark.cut(50f, 17f, 51f, 17f, 2f))
        assertEquals(null, mark.cut(50f, 60f, 51f, 60f, 2f))
    }
}
