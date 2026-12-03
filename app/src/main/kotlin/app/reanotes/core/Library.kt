/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Collator
import java.util.zip.CRC32

/** Stored by position: only ever add at the end. */
enum class Paper { PLAIN, RULED, GRID, DOTS }

/** Portrait page in PDF points. Stored by position: only ever add at the end. */
enum class PageSize(val width: Float, val height: Float) {
    A4(595f, 842f), A5(420f, 595f), LETTER(612f, 792f)
}

data class Page(val id: Long, val paper: Paper, val size: PageSize)

/** A folder or a notebook. */
class Entry(
    val id: Long,
    var parent: Long,
    var name: String,
    val isFolder: Boolean,
    var modified: Long,
    var cover: Int = 0,
    val pages: MutableList<Page> = mutableListOf(),
    /** When it was moved to Recently deleted, or 0. */
    var deleted: Long = 0,
    /** The page last looked at. */
    var lastPage: Long = 0,
)

enum class Sort { NAME, MODIFIED, SIZE }

const val ROOT = 0L
const val KEEP_DELETED_MS = 30L * 24 * 60 * 60 * 1000

/**
 * The tree of folders and notebooks, kept in one small index file that is
 * replaced atomically, with the previous one kept as a fallback. Each page's
 * ink is its own journal. Methods are synchronized: the UI changes the tree and
 * a background thread reads it.
 */
class Library(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val entries = LinkedHashMap<Long, Entry>()
    private var nextId = 1L
    private val index = File(dir, "library.rnl")
    private val previous = File(dir, "library.rnl.bak")
    private val pageDir = File(dir, "pages")

    /** True when there was no library yet. */
    var isNew = false
        private set

    init {
        pageDir.mkdirs()
        if (!read(index) && !read(previous)) {
            isNew = !index.exists() && !previous.exists()
            // Never overwrite something we do not understand.
            if (index.exists()) index.renameTo(File(dir, "library.rnl.unreadable-" + clock()))
        }
    }

    fun pageFile(pageId: Long) = File(pageDir, "$pageId.rnj")

    @Synchronized fun get(id: Long): Entry? = entries[id]

    @Synchronized fun children(folder: Long, sort: Sort = Sort.NAME, reverse: Boolean = false): List<Entry> {
        val order: Comparator<Entry> = when (sort) {
            // The language's own alphabetical order, which matters for Arabic.
            Sort.NAME -> compareBy(Collator.getInstance()) { it.name }
            Sort.MODIFIED -> compareByDescending { it.modified }
            Sort.SIZE -> compareByDescending { if (it.isFolder) count(it.id) else it.pages.size }
        }
        val sorted = entries.values.filter { it.parent == folder && it.deleted == 0L }
            .sortedWith(order.thenBy { it.id })
        // Folders stay first whichever way the list runs.
        val (folders, books) = (if (reverse) sorted.asReversed() else sorted).partition { it.isFolder }
        return folders + books
    }

    /** Number of items directly inside a folder. */
    @Synchronized fun count(folder: Long) = entries.values.count { it.parent == folder && it.deleted == 0L }

    /** From the top level down to [id], not including the top level itself. */
    @Synchronized fun path(id: Long): List<Entry> =
        generateSequence(entries[id]) { entries[it.parent] }.take(entries.size).toList().asReversed()

    @Synchronized fun folders(): List<Entry> =
        entries.values.filter { it.isFolder && path(it.id).none { p -> p.deleted != 0L } }

    @Synchronized fun createFolder(parent: Long, name: String): Entry =
        add(Entry(nextId++, parent, name, true, clock()))

    @Synchronized fun createNotebook(parent: Long, name: String, cover: Int, paper: Paper, size: PageSize): Entry =
        add(Entry(nextId++, parent, name, false, clock(), cover, mutableListOf(Page(nextId++, paper, size))))

    @Synchronized fun rename(id: Long, name: String) = change(id) { it.name = name }

    @Synchronized fun recolour(id: Long, cover: Int) = change(id) { it.cover = cover }

    @Synchronized fun canMove(id: Long, to: Long): Boolean {
        val entry = entries[id] ?: return false
        if (to == entry.parent || to == id) return false
        if (to == ROOT) return true
        return entries[to]?.isFolder == true && path(to).none { it.id == id || it.deleted != 0L }
    }

    @Synchronized fun move(id: Long, to: Long): Boolean {
        if (!canMove(id, to)) return false
        change(id) { it.parent = to }
        return true
    }

    @Synchronized fun delete(id: Long) = change(id, touch = false) { it.deleted = clock() }

    /** Items in Recently deleted, newest first. */
    @Synchronized fun deleted(): List<Entry> =
        entries.values.filter { it.deleted != 0L }.sortedByDescending { it.deleted }

    /** Puts an item back where it was, or at the top level if that folder has gone. */
    @Synchronized fun restore(id: Long) = change(id, touch = false) {
        it.deleted = 0
        if (it.parent != ROOT && path(it.parent).let { p -> p.isEmpty() || p.any { f -> f.deleted != 0L } }) {
            it.parent = ROOT
        }
    }

    /** Removes an item and everything inside it for good. */
    @Synchronized fun destroy(id: Long) {
        val gone = mutableListOf<Entry>()
        fun collect(e: Entry) {
            gone += e
            // Anything deleted separately keeps its own 30 days.
            entries.values.filter { it.parent == e.id }.forEach {
                if (it.deleted == 0L) collect(it) else it.parent = ROOT
            }
        }
        collect(entries[id] ?: return)
        gone.forEach { entries.remove(it.id) }
        save()
        gone.flatMap { it.pages }.forEach { deletePageFiles(it.id) }
    }

    @Synchronized fun purgeExpired() {
        val limit = clock() - KEEP_DELETED_MS
        entries.values.filter { it.deleted != 0L && it.deleted < limit }.map { it.id }.forEach { destroy(it) }
    }

    /** Copies a notebook or folder and everything in it. */
    @Synchronized fun duplicate(id: Long, name: String): Entry? {
        val source = entries[id] ?: return null
        val copy = copy(source, source.parent, name)
        save()
        return copy
    }

    private fun copy(source: Entry, parent: Long, name: String): Entry {
        val children = entries.values.filter { it.parent == source.id && it.deleted == 0L }
        val copy = Entry(nextId++, parent, name, source.isFolder, clock(), source.cover)
        source.pages.forEach { copy.pages += copyPage(it) }
        entries[copy.id] = copy
        children.forEach { copy(it, copy.id, it.name) }
        return copy
    }

    private fun copyPage(page: Page): Page {
        val copy = page.copy(id = nextId++)
        val from = pageFile(page.id)
        if (from.exists()) from.copyTo(pageFile(copy.id), overwrite = true)
        return copy
    }

    /** Adds a blank page at [index]. */
    @Synchronized fun addPage(notebook: Long, index: Int, paper: Paper, size: PageSize): Page {
        val page = Page(nextId++, paper, size)
        change(notebook) { it.pages.add(index.coerceIn(0, it.pages.size), page) }
        return page
    }

    @Synchronized fun duplicatePage(notebook: Long, pageId: Long) = change(notebook) {
        val i = it.pages.indexOfFirst { p -> p.id == pageId }
        if (i >= 0) it.pages.add(i + 1, copyPage(it.pages[i]))
    }

    @Synchronized fun setPaper(notebook: Long, pageId: Long, paper: Paper) = change(notebook) {
        val i = it.pages.indexOfFirst { p -> p.id == pageId }
        if (i >= 0) it.pages[i] = it.pages[i].copy(paper = paper)
    }

    @Synchronized fun movePage(notebook: Long, from: Int, to: Int) = change(notebook) {
        if (from in it.pages.indices && to in it.pages.indices) it.pages.add(to, it.pages.removeAt(from))
    }

    /**
     * Moves a page to Recently deleted, as a one-page notebook named [name].
     * A notebook always keeps at least one page.
     */
    @Synchronized fun deletePage(notebook: Long, pageId: Long, name: String): Boolean {
        val book = entries[notebook] ?: return false
        val i = book.pages.indexOfFirst { it.id == pageId }
        if (i < 0) return false
        val page = book.pages.removeAt(i)
        if (book.pages.isEmpty()) book.pages += Page(nextId++, page.paper, page.size)
        book.modified = clock()
        entries[nextId] = Entry(nextId, book.parent, name, false, clock(), book.cover, mutableListOf(page), clock())
        nextId++
        save()
        return true
    }

    /** Ink on a page of [notebook] changed, or it was looked at. */
    @Synchronized fun touch(notebook: Long) = change(notebook) {}

    @Synchronized fun remember(notebook: Long, pageId: Long) = change(notebook, touch = false) { it.lastPage = pageId }

    /** Makes the single page of the first release into a notebook. The old file is left as it is. */
    @Synchronized fun adopt(oldPage: File, name: String): Entry {
        val book = Entry(nextId++, ROOT, name, false, oldPage.lastModified(), 0,
            mutableListOf(Page(nextId++, Paper.RULED, PageSize.A4)))
        oldPage.copyTo(pageFile(book.pages[0].id), overwrite = true)
        return add(book)
    }

    private fun deletePageFiles(pageId: Long) {
        pageDir.listFiles { f -> f.name == "$pageId.rnj" || f.name.startsWith("$pageId.rnj.") }?.forEach { it.delete() }
    }

    private fun add(entry: Entry): Entry {
        entries[entry.id] = entry
        save()
        return entry
    }

    private fun change(id: Long, touch: Boolean = true, edit: (Entry) -> Unit) {
        val entry = entries[id] ?: return
        edit(entry)
        if (touch) entry.modified = clock()
        save()
    }

    private fun save() {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).apply {
            writeLong(nextId)
            writeInt(entries.size)
            for (e in entries.values) {
                writeLong(e.id)
                writeLong(e.parent)
                writeUTF(e.name)
                writeBoolean(e.isFolder)
                writeLong(e.modified)
                writeInt(e.cover)
                writeLong(e.deleted)
                writeLong(e.lastPage)
                writeInt(e.pages.size)
                for (p in e.pages) {
                    writeLong(p.id)
                    writeByte(p.paper.ordinal)
                    writeByte(p.size.ordinal)
                }
            }
        }
        val bytes = body.toByteArray()
        val temp = File(dir, "library.rnl.tmp")
        FileOutputStream(temp).use {
            it.write(ByteBuffer.allocate(8).putInt(MAGIC).putInt(crc(bytes)).array())
            it.write(bytes)
            it.fd.sync()
        }
        if (index.exists()) Files.move(index.toPath(), previous.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Files.move(temp.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun read(file: File): Boolean {
        if (!file.exists()) return false
        return try {
            val bytes = file.readBytes()
            val header = ByteBuffer.wrap(bytes)
            if (header.int != MAGIC) return false
            val expected = header.int
            val body = bytes.copyOfRange(8, bytes.size)
            if (crc(body) != expected) return false
            val d = DataInputStream(body.inputStream())
            val next = d.readLong()
            val loaded = List(d.readInt()) {
                val entry = Entry(d.readLong(), d.readLong(), d.readUTF(), d.readBoolean(), d.readLong(),
                    d.readInt(), deleted = d.readLong(), lastPage = d.readLong())
                repeat(d.readInt()) {
                    entry.pages += Page(d.readLong(), Paper.entries[d.readByte().toInt()],
                        PageSize.entries[d.readByte().toInt()])
                }
                entry
            }
            loaded.forEach { entries[it.id] = it }
            nextId = next
            true
        } catch (e: IOException) {
            false
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private companion object {
        const val MAGIC = 0x524E4C31 // "RNL1"
    }
}
