/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.random.Random

class BackupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun oldAndNewNamedAutomaticBackupsAgeTogether() {
        val names = listOf(
            "ReaNotes auto 2026-12-01 0900.reanotes", "Penable auto 2026-12-03 0900.penable",
            "ReaNotes auto 2026-12-02 0900.reanotes", "Penable 2026-11-01.penable",
        )
        assertEquals(listOf("ReaNotes auto 2026-12-01 0900.reanotes"), staleBackups(names, 2))
    }

    @Test fun restoreStopsBeforeFillingTheDevice() {
        val file = temp.newFile().apply { writeBytes(Random(2).nextBytes(100_000)) }
        val out = ByteArrayOutputStream()
        Backup.write(listOf("library.rnl" to file), out)
        assertThrows(IOException::class.java) {
            Backup.read(out.toByteArray().inputStream(), temp.newFolder(), null, reserve = Long.MAX_VALUE)
        }
    }

    /** A folder holding a notebook with a typed box, a picture and a protected PDF. */
    private fun sample(): Library {
        val library = Library(temp.newFolder())
        val folder = library.createFolder(ROOT, "Physics")
        val book = library.createNotebook(folder.id, "Waves", 2, Paper.RULED, PageSize.A4)
        library.imageFile("abc.jpg").writeBytes(Random(1).nextBytes(200_000))
        Journal(library.pageFile(book.pages[0].id)).apply {
            load()
            val words = TextBox(5, 5, 1f, 2f, 100f, "التَّخميد damping")
            val picture = TextBox(6, 6, 1f, 2f, 100f, "", picture = Picture("abc.jpg", 1f))
            append(Edit(emptyList(), emptyList(), addedText = listOf(words, picture)))
            close()
        }
        val doc = library.newDocument()
        library.pdfFile(doc).writeText("%PDF")
        library.createPdfNotebook(ROOT, "Book", doc, listOf(100f to 200f), "secret")
        return library
    }

    private fun packed(library: Library, dir: File, password: String?) =
        ByteArrayOutputStream().also { Backup.write(Backup.filesOf(dir), it, password) }.toByteArray()

    private fun roundTrip(password: String?) {
        val dir = temp.newFolder()
        val library = Library(dir)
        library.merge(sample(), ROOT)
        val bytes = packed(library, dir, password)
        assertEquals(password != null, Backup.needsPassword(bytes.inputStream()))
        val out = temp.newFolder()
        Backup.read(bytes.inputStream(), out, password)
        val target = Library(temp.newFolder())
        val into = target.createFolder(ROOT, "Restored").id
        assertEquals(2, target.merge(Library(out), into))
        val physics = target.children(into).first { it.isFolder }
        val waves = target.children(physics.id).single()
        val texts = Journal(target.pageFile(waves.pages[0].id)).peekTexts()
        assertEquals("التَّخميد damping", texts[0].text)
        assertArrayEquals(
            File(out, "images/abc.jpg").readBytes(), target.imageFile(texts[1].picture!!.file).readBytes(),
        )
        val book = target.children(into).first { !it.isFolder }
        val doc = book.pages[0].pdf!!.doc
        assertEquals("%PDF", target.pdfFile(doc).readText())
        assertEquals("secret", target.password(doc))
    }

    @Test fun plain() = roundTrip(null)

    @Test fun locked() = roundTrip("كلمة سر")

    @Test fun damagedOrWrongIsRefused() {
        val dir = temp.newFolder()
        val library = Library(dir)
        library.merge(sample(), ROOT)
        val bytes = packed(library, dir, "pw")
        assertThrows(WrongPassword::class.java) { Backup.read(bytes.inputStream(), temp.newFolder(), "no") }
        assertThrows(WrongPassword::class.java) { Backup.read(bytes.inputStream(), temp.newFolder(), null) }
        assertThrows(IOException::class.java) {
            Backup.read(bytes.copyOf(bytes.size - 100).inputStream(), temp.newFolder(), "pw")
        }
        val changed = bytes.clone().also { it[it.size - 40] = (it[it.size - 40] + 1).toByte() }
        assertThrows(IOException::class.java) { Backup.read(changed.inputStream(), temp.newFolder(), "pw") }
        assertThrows(IOException::class.java) { Backup.read("hello".byteInputStream(), temp.newFolder()) }
    }

    @Test fun snippets() {
        val text = "x".repeat(50) + " one two damping three " + "y".repeat(80)
        val at = text.indexOf("damping")
        val (line, found) = snippet(text, at until at + 7)
        assertEquals("damping", line.substring(found.first, found.last + 1))
        assertTrue(line.startsWith("…") && line.endsWith("…"))
    }

    @Test fun lockedBackupsFromEarlierVersionsStillOpen() {
        // Written by version 0.0.3 with the password "old pass".
        val old = java.util.Base64.getDecoder().decode(
            "Uk5CRazE5KbFoWl5wzL6u0rkRV8BAAAAyOeBbeRdqa8kqalxQAOJrCVBgEBcolB89o62lkZFTiKiMlAuPZPts+0/Dan9vSYj7M4I" +
            "C20giGestzlUFIPW71yvRiPmoeQQJgVwpqZ41R8TxUPFQ7xwzZMLfocgwIRc1xWLHb6D4qurSpMWqHlTjY45YKuPyRJ6xtPCFw2r" +
            "gjz4UR5Dgo5zs8R2cOuDdaqkLbk7LxrkQ5CtEEocvEFMNiIiuTZeQEIwjboeu7UdVw7MwreB4xBtHeEqXtP6/1/nWAevvI7IJBqq",
        )
        assertTrue(Backup.needsPassword(old.inputStream()))
        assertThrows(WrongPassword::class.java) { Backup.read(old.inputStream(), temp.newFolder(), "no") }
        val out = temp.newFolder()
        Backup.read(old.inputStream(), out, "old pass")
        assertEquals("From 0.0.3", Library(out).all().single().name)
    }
}
