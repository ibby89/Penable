/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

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
import kotlin.math.abs
import kotlin.math.sqrt

/** Stored by position: only ever add at the end. */
enum class Paper {
    PLAIN, RULED, GRID, DOTS,
    /** School exercise book: 8 mm feint lines, or 7 mm squares, with a red margin. */
    UK_RULED, UK_SQUARED,
    /** Japanese study notebook: ruled lines carrying guide dots, 7 mm or 6 mm apart. */
    JP_A, JP_B,
    /** Notability's ruled, wide ruled and squared paper; only imported notes have them. */
    NOTABILITY_RULED, NOTABILITY_WIDE, NOTABILITY_GRID,
}

/** Portrait page in PDF points. Stored by position: only ever add at the end. */
enum class PageSize(val width: Float, val height: Float) {
    A4(595f, 842f), A5(420f, 595f), LETTER(612f, 792f),
    /** The Japanese B5 (182 x 257 mm) and the UK exercise book (178 x 229 mm). */
    B5(516f, 729f), EXERCISE(504f, 648f),
    /** The page Notability's exports use. Only imported notes have it, so it is not offered. */
    NOTABILITY(612f, 803.25f),
}

val OFFERED_SIZES = PageSize.entries - PageSize.NOTABILITY

/** A page of an imported PDF, shown instead of paper. [doc] names the stored file. */
data class PdfRef(val doc: Long, val index: Int, val width: Float, val height: Float) {
    /** This page, or an A4 one where the file gave a size no page can have. */
    fun sane() = if (width in SIDES && height in SIDES) this else copy(width = PageSize.A4.width, height = PageSize.A4.height)

    /**
     * Pixels across for a picture of the whole page, [width] at most. Fewer for a
     * very long page, because Android will not draw a bitmap over 100 MB.
     */
    fun pixelsAcross(width: Int): Int {
        val shape = this.width / height
        return minOf(width.toFloat(), sqrt(MAX_PIXELS * shape), MAX_TALL * shape).toInt().coerceAtLeast(1)
    }

    private companion object {
        val SIDES = 3f..200_000f
        const val MAX_PIXELS = 12_000_000f
        const val MAX_TALL = 16_000f
    }
}

data class Page(
    val id: Long,
    val paper: Paper,
    val size: PageSize,
    /** Null when not bookmarked; empty when bookmarked without a name. */
    val bookmark: String? = null,
    val pdf: PdfRef? = null,
) {
    val width get() = pdf?.width ?: size.width
    val height get() = pdf?.height ?: size.height

    /** The size for a blank page added beside this one. */
    val blankSize: PageSize
        get() = if (pdf == null) size
        else OFFERED_SIZES.minBy { abs(it.width - pdf.width) + abs(it.height - pdf.height) }
}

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
    /** Notebooks only: kept at the top of their folder. */
    var pinned: Boolean = false,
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
class Library(
    private val dir: File,
    /** Where screens keep what they worked out from a page or PDF, named after its number. */
    private val cache: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val entries = LinkedHashMap<Long, Entry>()
    private var nextId = 1L
    private val index = File(dir, "library.rnl")
    private val previous = File(dir, "library.rnl.bak")
    private val pageDir = File(dir, "pages")
    private val pdfDir = File(dir, "pdf")
    private val imageDir = File(dir, "images")
    /** Present when a picture was taken off a page, so a file may now be unused. */
    private val sweepWanted = File(dir, "images.sweep")
    /** Passwords of protected PDFs, kept in the app's private storage so they open again. */
    private val passwords = HashMap<Long, String>()

    /** When anything a backup holds last changed, by this clock: what is brought in keeps its own older dates. */
    private var changed = 0L
    /** PDFs here before anything was opened, one of which an interrupted import may have left. */
    private val foundPdfs: List<String>

    /** True when there was no library yet. */
    var isNew = false
        private set

    init {
        pageDir.mkdirs()
        pdfDir.mkdirs()
        imageDir.mkdirs()
        val whole = read(index)
        if (!whole && !read(previous)) {
            isNew = !index.exists() && !previous.exists()
            // Never overwrite something we do not understand.
            if (index.exists()) index.renameTo(File(dir, "library.rnl.unreadable-" + clock()))
        }
        val pdfs = pdfDir.list().orEmpty().toList()
        // An older index may not know the newest PDFs, so then none is called unused.
        foundPdfs = if (whole) pdfs else emptyList()
        // A file whose notebook is not known keeps its number: a new page must never show old ink.
        nextId = maxOf(nextId, 1 + ((pdfs + pageDir.list().orEmpty()).maxOfOrNull(::numberOf) ?: 0))
    }

    /** The page or PDF a file is named after. */
    private fun numberOf(name: String) = name.takeWhile { it in '0'..'9' }.toLongOrNull() ?: 0

    fun pageFile(pageId: Long) = File(pageDir, "$pageId.rnj")

    fun pdfFile(doc: Long) = File(pdfDir, "$doc.pdf")
    fun imageFile(name: String) = File(imageDir, name)

    fun wantSweep() {
        sweepWanted.createNewFile()
    }

    /** Deletes pictures no page shows. [keep] names any still held elsewhere. */
    @Synchronized fun sweepImages(keep: Set<String> = emptySet()) {
        sweepWanted.delete()
        val files = imageDir.listFiles().orEmpty()
        if (files.isEmpty()) return
        // A page that could not be read might show any of them.
        if (pageDir.list().orEmpty().any { "unreadable" in it }) return
        val used = HashSet(keep)
        for (page in entries.values.flatMap { it.pages }) {
            // Only looked at, never loaded: loading may replace a file that is open elsewhere.
            val journal = Journal(pageFile(page.id))
            if (!journal.isKnown()) return
            val texts = runCatching { journal.peekTexts() }.getOrNull() ?: return
            texts.forEach { box -> box.picture?.let { used += it.file } }
        }
        files.filter { it.name !in used }.forEach { it.delete() }
    }

    /** A copy made only for showing a PDF, where one is needed. */
    fun viewFile(doc: Long) = File(pdfDir, "$doc.view.pdf")

    @Synchronized fun password(doc: Long): String? = passwords[doc]

    @Synchronized fun setPassword(doc: Long, password: String) {
        passwords[doc] = password
        save()
    }

    /** Whether any protected PDF's password is stored, and so would go into a backup. */
    @Synchronized fun hasPasswords() = passwords.isNotEmpty()

    /** When anything was last changed. */
    @Synchronized fun lastModified() =
        maxOf(changed, entries.values.maxOfOrNull { maxOf(it.modified, it.deleted) } ?: 0)

    @Synchronized fun all(): List<Entry> =
        entries.values.filter { path(it.id).none { p -> p.deleted != 0L } }

    /** A number for a new PDF's file, to copy it to before [createPdfNotebook]. */
    @Synchronized fun newDocument(): Long = nextId++

    /** A notebook with one page for each page of the PDF already stored as [doc]. */
    @Synchronized fun createPdfNotebook(
        parent: Long, name: String, doc: Long, sizes: List<Pair<Float, Float>>, password: String? = null,
    ): Entry {
        if (!password.isNullOrEmpty()) passwords[doc] = password
        val pages = sizes.mapIndexed { i, (w, h) ->
            Page(nextId++, Paper.PLAIN, PageSize.A4, pdf = PdfRef(doc, i, w, h).sane())
        }
        return add(Entry(nextId++, parent, name, false, clock(), 0, pages.toMutableList()))
    }

    /** An empty notebook for an imported note: each page's PDF, if any, and whether it is bookmarked. */
    @Synchronized fun createImported(parent: Long, name: String, paper: Paper, pages: List<Pair<PdfRef?, Boolean>>): Entry {
        val made = pages.map { (pdf, bookmarked) ->
            val bookmark = if (bookmarked) "" else null
            if (pdf == null) Page(nextId++, paper, PageSize.NOTABILITY, bookmark)
            else Page(nextId++, Paper.PLAIN, PageSize.A4, bookmark, pdf.sane())
        }
        return add(Entry(nextId++, parent, name, false, clock(), 0, made.toMutableList()))
    }

    /** [name] null removes the bookmark. */
    @Synchronized fun bookmark(notebook: Long, pageId: Long, name: String?) = change(notebook) {
        val i = it.pages.indexOfFirst { p -> p.id == pageId }
        if (i >= 0) it.pages[i] = it.pages[i].copy(bookmark = name)
    }

    @Synchronized fun get(id: Long): Entry? = entries[id]

    @Synchronized fun children(folder: Long, sort: Sort = Sort.NAME, reverse: Boolean = false): List<Entry> =
        arranged(entries.values.filter { it.parent == folder && it.deleted == 0L }, sort, reverse)

    /** [list] in the order chosen: folders, then pinned notebooks, then the others. */
    @Synchronized fun arranged(list: List<Entry>, sort: Sort, reverse: Boolean): List<Entry> {
        val order: Comparator<Entry> = when (sort) {
            // The language's own alphabetical order, which matters for Arabic.
            Sort.NAME -> compareBy(Collator.getInstance()) { it.name }
            Sort.MODIFIED -> compareByDescending { it.modified }
            Sort.SIZE -> compareByDescending { if (it.isFolder) count(it.id) else it.pages.size }
        }
        val sorted = list.sortedWith(order.thenBy { it.id })
        // Folders stay first whichever way the list runs.
        val (folders, books) = (if (reverse) sorted.asReversed() else sorted).partition { it.isFolder }
        // Pinned notebooks come first, each group in the order chosen.
        return folders + books.filter { it.pinned } + books.filter { !it.pinned }
    }

    /** The notebooks to go on with: those last [opened], newest first, then those last written in. */
    @Synchronized fun recent(opened: List<Long>, most: Int): List<Entry> {
        val books = all().filter { !it.isFolder }
        val order = opened.withIndex().associate { it.value to it.index }
        return books.sortedWith(compareBy<Entry> { order[it.id] ?: Int.MAX_VALUE }.thenByDescending { it.modified }).take(most)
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

    @Synchronized fun pin(id: Long, on: Boolean) = change(id, touch = false) { if (!it.isFolder) it.pinned = on }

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
    @Synchronized fun destroy(id: Long, keep: Set<String> = emptySet()) {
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
        val pages = gone.flatMap { it.pages }
        deletePageFiles(pages.mapTo(HashSet()) { it.id })
        // A PDF goes once no page anywhere shows it.
        val used = usedPdfs()
        val unused = pages.mapNotNullTo(HashSet()) { it.pdf?.doc } - used
        unused.forEach {
            pdfFile(it).delete()
            viewFile(it).delete()
        }
        if (passwords.keys.removeAll(unused)) save()
        forget(WORDS) { it in unused }
        sweepImages(keep)
    }

    private fun usedPdfs() = entries.values.flatMap { it.pages }.mapNotNullTo(HashSet()) { it.pdf?.doc }

    /** The words read from a PDF page, kept so that searching again is quick. Null without a cache. */
    fun wordsFile(ref: PdfRef): File? = cache?.let { File(File(it, WORDS).apply { mkdirs() }, "${ref.doc}-${ref.index}.txt") }

    /** Small pictures of pages, each name starting with the page's number and a dash. */
    fun pictureDir(): File? = cache?.let { File(it, PICTURES).apply { mkdirs() } }

    private fun forget(folder: String, gone: (Long) -> Boolean) {
        cache?.let { File(it, folder) }?.listFiles()?.filter { gone(numberOf(it.name)) }?.forEach { it.delete() }
    }

    @Synchronized fun purgeExpired() {
        val limit = clock() - KEEP_DELETED_MS
        entries.values.filter { it.deleted != 0L && it.deleted < limit }.map { it.id }.forEach { destroy(it) }
        if (sweepWanted.exists()) sweepImages()
        // What an import that never finished left behind: no notebook shows it.
        val used = usedPdfs()
        foundPdfs.filter { numberOf(it) !in used }.forEach { File(pdfDir, it).delete() }
        forget(WORDS) { it !in used }
        val pages = entries.values.flatMap { it.pages }.mapTo(HashSet()) { it.id }
        forget(PICTURES) { it !in pages }
    }

    /**
     * Copies [ids] of [from], with everything in them, into [parent] here, files
     * and all. Without [ids], everything not in Recently deleted. [shared] leaves out
     * what is the owner's alone: pins and PDF passwords. Returns how many notebooks
     * arrived. If anything fails, nothing has changed.
     */
    @Synchronized fun merge(from: Library, parent: Long, ids: List<Long>? = null, shared: Boolean = false): Int {
        val documents = HashMap<Long, Long>()
        val brought = mutableListOf<Entry>()
        fun bring(source: Entry, into: Long, depth: Int) {
            if (depth > MAX_DEPTH) throw IOException("folders nested too deeply")
            val entry = Entry(
                nextId++, into, source.name, source.isFolder, source.modified, source.cover, pinned = source.pinned && !shared,
            )
            brought += entry
            var last = 0L
            source.pages.forEach { page ->
                val pdf = page.pdf?.let { ref ->
                    val doc = documents[ref.doc] ?: nextId++.also { doc ->
                        documents[ref.doc] = doc
                        copyFile(from.pdfFile(ref.doc), pdfFile(doc))
                        copyFile(from.viewFile(ref.doc), viewFile(doc))
                        if (!shared) from.password(ref.doc)?.let { passwords[doc] = it }
                    }
                    ref.copy(doc = doc)
                }
                val copy = page.copy(id = nextId++, pdf = pdf)
                entry.pages += copy
                val file = from.pageFile(page.id)
                copyFile(file, pageFile(copy.id))
                // Pictures are named after their contents, so one of the same name is the same.
                if (file.exists()) Journal(file).peekTexts().forEach { box ->
                    box.picture?.let { if (!imageFile(it.file).exists()) copyFile(from.imageFile(it.file), imageFile(it.file)) }
                }
                if (page.id == source.lastPage) last = copy.id
            }
            entry.lastPage = last
            from.children(source.id).forEach { bring(it, entry.id, depth + 1) }
        }
        val roots = ids?.mapNotNull { from.get(it) } ?: from.children(ROOT)
        try {
            roots.forEach { bring(it, parent, 1) }
            brought.forEach { entries[it.id] = it }
            save()
        } catch (e: Throwable) {
            brought.forEach { entries.remove(it.id) }
            deletePageFiles(brought.flatMap { it.pages }.mapTo(HashSet()) { it.id })
            documents.values.forEach {
                passwords.remove(it)
                pdfFile(it).delete()
                viewFile(it).delete()
            }
            // Pictures may be shown elsewhere too, so those wait for the next start.
            runCatching { wantSweep() }
            throw e
        }
        return brought.count { !it.isFolder }
    }

    /** Renamed only once whole: a picture cut short would pass for the real one next time. */
    private fun copyFile(from: File, to: File) {
        if (!from.isFile) return
        val part = File(to.path + ".part")
        try {
            from.copyTo(part, overwrite = true)
            Files.move(part.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            part.delete()
        }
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
        val copy = page.copy(id = nextId++, bookmark = null)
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

    /** Each copy goes straight after its original. */
    @Synchronized fun duplicatePages(notebook: Long, ids: Set<Long>) = change(notebook) {
        for (i in it.pages.indices.reversed()) {
            if (it.pages[i].id in ids) it.pages.add(i + 1, copyPage(it.pages[i]))
        }
    }

    /** Pages from a PDF keep the PDF as their paper. */
    @Synchronized fun setPaper(notebook: Long, ids: Set<Long>, paper: Paper) = change(notebook) {
        it.pages.replaceAll { p -> if (p.id in ids && p.pdf == null) p.copy(paper = paper) else p }
    }

    @Synchronized fun movePage(notebook: Long, from: Int, to: Int) = change(notebook) {
        if (from in it.pages.indices && to in it.pages.indices) it.pages.add(to, it.pages.removeAt(from))
    }

    /**
     * Gathers [ids], in their present order, where [target] is: after it when the
     * first of them comes from before it, otherwise before it.
     */
    @Synchronized fun movePages(notebook: Long, ids: Set<Long>, target: Long) {
        val pages = entries[notebook]?.pages ?: return
        val to = pages.indexOfFirst { it.id == target }
        val from = pages.indexOfFirst { it.id in ids }
        if (to < 0 || from < 0 || target in ids) return
        change(notebook) {
            val moving = it.pages.filter { p -> p.id in ids }
            it.pages.removeAll(moving)
            val at = it.pages.indexOfFirst { p -> p.id == target }
            it.pages.addAll(if (from < to) at + 1 else at, moving)
        }
    }

    /**
     * Moves pages to Recently deleted, together as one notebook named [name].
     * A notebook always keeps at least one page.
     */
    @Synchronized fun deletePages(notebook: Long, ids: Set<Long>, name: String): Boolean {
        val book = entries[notebook] ?: return false
        val gone = book.pages.filterTo(mutableListOf()) { it.id in ids }
        if (gone.isEmpty()) return false
        book.pages.removeAll(gone)
        if (book.pages.isEmpty()) book.pages += Page(nextId++, gone[0].paper, gone[0].size)
        book.modified = clock()
        entries[nextId] = Entry(nextId, book.parent, name, false, clock(), book.cover, gone, clock())
        nextId++
        save()
        return true
    }

    /** Ink on a page of [notebook] changed, or it was looked at. */
    @Synchronized fun touch(notebook: Long) = change(notebook) {}

    @Synchronized fun remember(notebook: Long, pageId: Long) {
        val entry = entries[notebook] ?: return
        entry.lastPage = pageId
        // Only looked at: no reason for another backup.
        save(changed)
    }

    /** Makes the single page of the first release into a notebook. The old file is left as it is. */
    @Synchronized fun adopt(oldPage: File, name: String): Entry {
        val book = Entry(nextId++, ROOT, name, false, oldPage.lastModified(), 0,
            mutableListOf(Page(nextId++, Paper.RULED, PageSize.A4)))
        oldPage.copyTo(pageFile(book.pages[0].id), overwrite = true)
        return add(book)
    }

    private fun deletePageFiles(ids: Set<Long>) {
        if (ids.isEmpty()) return
        pageDir.list().orEmpty().filter { numberOf(it) in ids }.forEach { File(pageDir, it).delete() }
        forget(PICTURES) { it in ids }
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

    private fun save(at: Long = clock()) {
        changed = at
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
                    writeBoolean(p.bookmark != null)
                    p.bookmark?.let { writeUTF(it) }
                    writeBoolean(p.pdf != null)
                    p.pdf?.let {
                        writeLong(it.doc)
                        writeInt(it.index)
                        writeFloat(it.width)
                        writeFloat(it.height)
                    }
                }
            }
            writeInt(passwords.size)
            passwords.forEach { (doc, password) ->
                writeLong(doc)
                writeUTF(password)
            }
            // Added later, so it comes last: older readers stop before it.
            val pinned = entries.values.filter { it.pinned }
            writeInt(pinned.size)
            pinned.forEach { writeLong(it.id) }
            writeLong(changed)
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
            val magic = header.int
            if (magic != MAGIC && magic != MAGIC_V1) return false
            val v2 = magic == MAGIC
            val expected = header.int
            val body = bytes.copyOfRange(8, bytes.size)
            if (crc(body) != expected) return false
            val d = DataInputStream(body.inputStream())
            val next = d.readLong()
            val loaded = List(d.count()) {
                val entry = Entry(d.readLong(), d.readLong(), d.readUTF(), d.readBoolean(), d.readLong(),
                    d.readInt(), deleted = d.readLong(), lastPage = d.readLong())
                // The top level is 0, so an item with that number would hold itself.
                if (entry.id <= ROOT) throw IOException("bad id ${entry.id}")
                repeat(d.count()) {
                    val pageId = d.readLong()
                    val paper = Paper.entries[d.readByte().toInt()]
                    val size = PageSize.entries[d.readByte().toInt()]
                    val bookmark = if (v2 && d.readBoolean()) d.readUTF() else null
                    val pdf = if (v2 && d.readBoolean()) {
                        PdfRef(d.readLong(), d.readInt(), d.readFloat(), d.readFloat()).sane()
                    } else null
                    entry.pages += Page(pageId, paper, size, bookmark, pdf)
                }
                entry
            }
            val secrets = if (v2) List(d.count()) { d.readLong() to d.readUTF() } else emptyList()
            if (v2 && d.available() > 0) List(d.count()) { d.readLong() }.forEach { id -> loaded.find { it.id == id }?.pinned = true }
            changed = if (v2 && d.available() >= 8) d.readLong() else 0
            loaded.forEach { entries[it.id] = it }
            passwords.putAll(secrets)
            nextId = next
            // The first save would replace the old format; keep a copy of it.
            if (!v2) file.copyTo(File(dir, "library.rnl.v1"), overwrite = true)
            true
        } catch (e: IOException) {
            false
        } catch (e: RuntimeException) {
            false
        }
    }

    /** How many things follow, which can never be more than the bytes left to read. */
    private fun DataInputStream.count(): Int {
        val n = readInt()
        if (n < 0 || n > available()) throw IOException("bad count $n")
        return n
    }

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private companion object {
        const val MAGIC = 0x524E4C32 // "RNL2"
        const val MAGIC_V1 = 0x524E4C31 // "RNL1"
        /** Folders within folders in a file being brought in; a made-up one could go on for ever. */
        const val MAX_DEPTH = 200
        const val WORDS = "text"
        const val PICTURES = "pages"
    }
}
