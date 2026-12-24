/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 1_000_000L
    private fun open() = Library(folder.root) { now }
    private fun Library.book(parent: Long = ROOT, name: String = "n") =
        createNotebook(parent, name, 0, Paper.RULED, PageSize.A4)
    private fun Library.ink(page: Page, text: String) = pageFile(page.id).writeText(text)
    private fun Library.names(parent: Long = ROOT, sort: Sort = Sort.NAME, reverse: Boolean = false) =
        children(parent, sort, reverse).map { it.name }

    @Test fun survivesReopening() {
        val a = open().run {
            val f = createFolder(ROOT, "الجامعة")
            book(f.id, "النحو")
        }
        val again = open()
        assertFalse(again.isNew)
        assertEquals(listOf("الجامعة", "النحو"), again.path(a.id).map { it.name })
        assertEquals(a.pages, again.get(a.id)!!.pages)
    }

    @Test fun pinnedNotebooksComeFirstAndSurviveReopening() {
        val lib = open()
        val f = lib.createFolder(ROOT, "z folder")
        lib.book(name = "a")
        val b = lib.book(name = "b")
        lib.pin(b.id, true)
        lib.pin(f.id, true) // folders cannot be pinned
        assertEquals(listOf("z folder", "b", "a"), lib.names())
        assertEquals(listOf("z folder", "b", "a"), open().names())
        assertTrue(open().get(b.id)!!.pinned)
        assertFalse(open().get(f.id)!!.pinned)
        lib.pin(b.id, false)
        assertEquals(listOf("z folder", "a", "b"), open().names())
    }

    @Test fun damagedIndexFallsBackToThePreviousOne() {
        open().run { createFolder(ROOT, "one"); createFolder(ROOT, "two") }
        File(folder.root, "library.rnl").writeText("rubbish")
        assertEquals(listOf("one"), open().names())
    }

    @Test fun unreadableIndexIsKeptNotOverwritten() {
        File(folder.root, "library.rnl").writeText("from the future")
        val library = open()
        library.createFolder(ROOT, "x")
        assertFalse(library.isNew)
        assertTrue(folder.root.list()!!.any { it.startsWith("library.rnl.unreadable-") })
    }

    @Test fun foldersComeFirstInEveryOrder() {
        val l = open()
        now = 1; l.book(name = "b")
        now = 2; l.book(name = "A")
        now = 3; l.createFolder(ROOT, "z")
        assertEquals(listOf("z", "A", "b"), l.names())
        assertEquals(listOf("z", "b", "A"), l.names(reverse = true))
        assertEquals(listOf("z", "A", "b"), l.names(sort = Sort.MODIFIED))
    }

    @Test fun cannotMoveAFolderIntoItself() {
        val l = open()
        val a = l.createFolder(ROOT, "a")
        val b = l.createFolder(a.id, "b")
        val n = l.book()
        assertFalse(l.move(a.id, a.id))
        assertFalse(l.move(a.id, b.id))
        assertFalse(l.move(a.id, n.id))
        assertTrue(l.move(n.id, b.id))
        assertTrue(l.move(b.id, ROOT))
    }

    @Test fun deletedItemsWaitThirtyDays() {
        val l = open()
        val f = l.createFolder(ROOT, "f")
        val n = l.book(f.id)
        l.ink(n.pages[0], "ink")
        l.delete(f.id)
        assertEquals(emptyList<String>(), l.names())
        now += KEEP_DELETED_MS - 1
        l.purgeExpired()
        assertTrue(l.pageFile(n.pages[0].id).exists())
        now += 2
        l.purgeExpired()
        assertNull(l.get(n.id))
        assertFalse(l.pageFile(n.pages[0].id).exists())
    }

    @Test fun restoreGoesToTopLevelWhenTheFolderIsGone() {
        val l = open()
        val f = l.createFolder(ROOT, "f")
        val n = l.book(f.id)
        l.delete(n.id)
        l.delete(f.id)
        l.restore(n.id)
        assertEquals(ROOT, l.get(n.id)!!.parent)
    }

    @Test fun destroyingAFolderSparesWhatWasDeletedSeparately() {
        val l = open()
        val f = l.createFolder(ROOT, "f")
        val n = l.book(f.id)
        l.delete(n.id)
        l.delete(f.id)
        l.destroy(f.id)
        assertEquals(listOf(n.id), l.deleted().map { it.id })
    }

    @Test fun duplicatingCopiesInkAndNestedFolders() {
        val l = open()
        val f = l.createFolder(ROOT, "f")
        val n = l.book(l.createFolder(f.id, "g").id, "n")
        l.ink(n.pages[0], "ink")
        val copy = l.duplicate(f.id, "f 2")!!
        val inner = l.children(l.children(copy.id)[0].id)[0]
        assertFalse(inner.pages[0].id == n.pages[0].id)
        assertEquals("ink", l.pageFile(inner.pages[0].id).readText())
    }

    @Test fun pagesCanBeAddedMovedAndDeletedWithoutLosingInk() {
        val l = open()
        val n = l.book()
        val first = n.pages[0]
        val second = l.addPage(n.id, 1, Paper.DOTS, PageSize.A5)
        l.ink(second, "second")
        l.movePage(n.id, 1, 0)
        assertEquals(listOf(second, first), l.get(n.id)!!.pages)
        assertTrue(l.deletePages(n.id, setOf(second.id), "removed"))
        assertEquals(listOf(first), l.get(n.id)!!.pages)
        val bin = l.deleted().single()
        assertEquals("second", l.pageFile(bin.pages[0].id).readText())
        // The last page is replaced by a blank one.
        l.deletePages(n.id, setOf(first.id), "also")
        assertEquals(1, l.get(n.id)!!.pages.size)
        assertFalse(l.get(n.id)!!.pages[0].id == first.id)
    }

    @Test fun severalPagesMoveCopyAndDeleteTogether() {
        val l = open()
        val n = l.book()
        repeat(4) { l.addPage(n.id, it + 1, Paper.RULED, PageSize.A4) }
        val (a, b, c, d, e) = l.get(n.id)!!.pages.map { it.id }
        fun order() = l.get(n.id)!!.pages.map { it.id }
        l.movePages(n.id, setOf(a, c), d)
        assertEquals(listOf(b, d, a, c, e), order())
        l.movePages(n.id, setOf(c, e), b)
        assertEquals(listOf(c, e, b, d, a), order())
        l.movePages(n.id, setOf(c, e), e)
        assertEquals(listOf(c, e, b, d, a), order())
        l.duplicatePages(n.id, setOf(c, b))
        assertEquals(7, order().size)
        assertEquals(listOf(c, e, b), listOf(order()[0], order()[2], order()[3]))
        l.setPaper(n.id, setOf(c, e), Paper.DOTS)
        assertEquals(2, l.get(n.id)!!.pages.count { it.paper == Paper.DOTS })
        l.deletePages(n.id, order().toSet(), "all")
        assertEquals(1, order().size)
        assertEquals(7, l.deleted().single().pages.size)
    }

    @Test fun adoptingTheFirstReleaseLeavesTheOriginalAlone() {
        val old = File(folder.root, "page.rnj").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val l = open()
        assertTrue(l.isNew)
        val book = l.adopt(old, "Untitled note")
        assertArrayEquals(byteArrayOf(1, 2, 3), l.pageFile(book.pages[0].id).readBytes())
        assertTrue(old.exists())
    }

    @Test fun bookmarksAndPdfPagesSurviveReopening() {
        val l = open()
        val doc = l.newDocument()
        l.pdfFile(doc).writeText("%PDF")
        val book = l.createPdfNotebook(ROOT, "paper", doc, listOf(100f to 200f, 300f to 150f), "secret")
        l.bookmark(book.id, book.pages[1].id, "فصل ٤")
        l.bookmark(book.id, book.pages[0].id, "")
        val again = open()
        val pages = again.get(book.id)!!.pages
        assertEquals(listOf("", "فصل ٤"), pages.map { it.bookmark })
        assertEquals(300f, pages[1].width)
        assertEquals("secret", again.password(doc))
        again.bookmark(book.id, pages[0].id, null)
        assertNull(open().get(book.id)!!.pages[0].bookmark)
    }

    @Test fun pdfIsKeptWhileAnyPageShowsIt() {
        val l = open()
        val doc = l.newDocument()
        l.pdfFile(doc).writeText("%PDF")
        val book = l.createPdfNotebook(ROOT, "p", doc, listOf(10f to 10f), "pw")
        val copy = l.duplicate(book.id, "copy")!!
        l.destroy(book.id)
        assertTrue(l.pdfFile(doc).exists())
        l.destroy(copy.id)
        assertFalse(l.pdfFile(doc).exists())
        assertNull(open().password(doc))
    }

    @Test fun readsTheFirstIndexFormatAndKeepsACopy() {
        val body = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(body).apply {
            writeLong(3); writeInt(1)
            writeLong(1); writeLong(ROOT); writeUTF("old"); writeBoolean(false); writeLong(5); writeInt(2)
            writeLong(0); writeLong(0); writeInt(1)
            writeLong(2); writeByte(1); writeByte(0)
        }
        val crc = java.util.zip.CRC32().apply { update(body.toByteArray()) }.value.toInt()
        File(folder.root, "library.rnl").writeBytes(
            java.nio.ByteBuffer.allocate(8).putInt(0x524E4C31).putInt(crc).array() + body.toByteArray(),
        )
        val l = open()
        assertEquals(listOf(Page(2, Paper.RULED, PageSize.A4)), l.get(1)!!.pages)
        assertTrue(File(folder.root, "library.rnl.v1").exists())
    }

    /** An index as a hand-made file could hold it: folders given as id and parent. */
    private fun crafted(folders: List<Pair<Long, Long>>, count: Int = folders.size): Library {
        val body = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(body).apply {
            writeLong(1_000_000)
            writeInt(count)
            for ((id, parent) in folders) {
                writeLong(id); writeLong(parent); writeUTF("f$id"); writeBoolean(true)
                writeLong(0); writeInt(0); writeLong(0); writeLong(0); writeInt(0)
            }
            writeInt(0)
        }
        val bytes = body.toByteArray()
        val crc = java.util.zip.CRC32().apply { update(bytes) }.value.toInt()
        val dir = folder.newFolder()
        File(dir, "library.rnl").writeBytes(java.nio.ByteBuffer.allocate(8 + bytes.size).putInt(0x524E4C32).putInt(crc).put(bytes).array())
        return Library(dir)
    }

    @Test fun craftedIndexesAreRefused() {
        assertEquals(1, crafted(listOf(5L to 0L)).all().size)
        assertTrue(crafted(listOf(0L to 0L, 5L to 0L)).all().isEmpty())
        assertTrue(crafted(listOf(5L to 0L), count = Int.MAX_VALUE).all().isEmpty())
    }

    @Test fun mergeThatFailsLeavesNothingBehind() {
        val lib = open()
        lib.book(name = "mine")
        val before = lib.all().map { it.name }
        val deep = crafted((1L..5000L).map { it to it - 1 })
        assertThrows(java.io.IOException::class.java) { lib.merge(deep, ROOT) }

        val source = Library(folder.newFolder())
        val doc = source.newDocument()
        source.pdfFile(doc).writeText("%PDF")
        source.createPdfNotebook(ROOT, "a", doc, listOf(100f to 200f), "secret")
        val bad = source.createNotebook(ROOT, "b", 0, Paper.RULED, PageSize.A4)
        source.createNotebook(ROOT, "c", 0, Paper.RULED, PageSize.A4)
        // A journal whose one record passes its checksum and is no text box.
        val payload = byteArrayOf(6, 1, 1, 0, 1)
        val crc = java.util.zip.CRC32().apply { update(payload) }.value.toInt()
        source.pageFile(bad.pages[0].id).writeBytes(
            java.nio.ByteBuffer.allocate(12 + payload.size).putInt(0x524E4A32).putInt(payload.size).putInt(crc).put(payload).array(),
        )
        val files = { listOf("pages", "pdf").flatMap { File(folder.root, it).list().orEmpty().toList() }.toSet() }
        val held = files()
        assertThrows(Exception::class.java) { lib.merge(source, ROOT) }
        assertEquals(before, lib.all().map { it.name })
        assertEquals(before, open().all().map { it.name })
        assertEquals(held, files())
        assertFalse(lib.hasPasswords())
    }

    @Test fun restoringKeepsPinsAndPasswordsButSharingDoesNot() {
        val source = Library(folder.newFolder())
        val doc = source.newDocument()
        source.pdfFile(doc).writeText("%PDF")
        val book = source.createPdfNotebook(ROOT, "a", doc, listOf(100f to 200f), "secret")
        source.pin(book.id, true)
        val restored = Library(folder.newFolder()).apply { merge(source, ROOT) }
        assertTrue(restored.children(ROOT).single().pinned)
        assertTrue(restored.hasPasswords())
        val shared = Library(folder.newFolder()).apply { merge(source, ROOT, listOf(book.id), shared = true) }
        assertFalse(shared.children(ROOT).single().pinned)
        assertFalse(shared.hasPasswords())
    }

    @Test fun impossiblePageSizesBecomeA4() {
        val lib = open()
        val sizes = listOf(0f to 800f, 100f to -1f, Float.NaN to 5f, 100f to Float.POSITIVE_INFINITY, 226f to 2835f)
        val pages = lib.createPdfNotebook(ROOT, "p", lib.newDocument(), sizes).pages
        assertEquals(List(4) { 595f to 842f } + (226f to 2835f), pages.map { it.width to it.height })
        assertEquals(pages, open().all().single().pages)
    }

    @Test fun picturesOfLongPagesStaySmallEnoughToDraw() {
        fun bytes(w: Float, h: Float): Long {
            val across = PdfRef(1, 0, w, h).pixelsAcross(1700)
            return across * Math.ceil((h * (across / w)).toDouble()).toLong() * 4
        }
        assertEquals(1700, PdfRef(1, 0, 595f, 842f).pixelsAcross(1700))
        for ((w, h) in listOf(226f to 2835f, 100f to 14_400f, 3f to 200_000f, 200_000f to 3f)) {
            assertTrue("$w x $h", bytes(w, h) in 1..60_000_000)
        }
    }

    @Test fun whatIsBroughtInCountsAsAChangeButLookingDoesNot() {
        val source = Library(folder.newFolder()) { 5L }
        val book = source.createNotebook(ROOT, "old", 0, Paper.RULED, PageSize.A4)
        val lib = open()
        val mine = lib.book()
        now += 1000
        lib.merge(source, ROOT, listOf(book.id))
        assertEquals(now, lib.lastModified())
        now += 1000
        lib.remember(mine.id, mine.pages[0].id)
        assertEquals(now - 1000, lib.lastModified())
        assertEquals(now - 1000, open().lastModified())
    }

    @Test fun deletingForeverTakesWordsAndPreviewsToo() {
        val cache = folder.newFolder()
        val lib = Library(folder.newFolder(), cache)
        val books = List(2) {
            lib.createPdfNotebook(ROOT, "p$it", lib.newDocument().also { d -> lib.pdfFile(d).writeText("%PDF") }, listOf(100f to 200f))
        }
        val kept = books.map { book ->
            val page = book.pages[0]
            listOf(lib.wordsFile(page.pdf!!)!!, File(lib.pictureDir()!!, "${page.id}-x"), lib.pdfFile(page.pdf.doc)).onEach { it.writeText("x") }
        }
        lib.destroy(books[0].id)
        assertEquals(listOf(false, false, false), kept[0].map { it.exists() })
        assertEquals(listOf(true, true, true), kept[1].map { it.exists() })
    }

    @Test fun leftoversOfAnInterruptedImportGoAtTheNextStart() {
        val lib = open()
        val doc = lib.newDocument().also { lib.pdfFile(it).writeText("used") }
        lib.createPdfNotebook(ROOT, "p", doc, listOf(100f to 200f))
        val lost = lib.newDocument().also { lib.pdfFile(it).writeText("lost") }
        val again = open()
        // One being imported right now is not a leftover, and gets a number of its own.
        val importing = again.newDocument().also { again.pdfFile(it).writeText("new") }
        assertTrue(importing > lost)
        again.purgeExpired()
        assertEquals(listOf(true, false, true), listOf(doc, lost, importing).map { again.pdfFile(it).exists() })
        // With only the older index to go by, nothing is known to be unused.
        File(folder.root, "library.rnl").writeText("rubbish")
        open().purgeExpired()
        assertTrue(lib.pdfFile(importing).exists())
    }

    @Test fun newPagesNeverTakeTheInkOfForgottenOnes() {
        val old = open().run { book(); book() }.pages[0]
        open().ink(old, "ink")
        listOf("library.rnl", "library.rnl.bak").forEach { File(folder.root, it).writeText("rubbish") }
        val page = open().book().pages[0]
        assertTrue(page.id > old.id)
        assertFalse(open().pageFile(page.id).exists())
    }
}
