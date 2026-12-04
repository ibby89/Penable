/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import app.reanotes.core.Archived
import app.reanotes.core.Edit
import app.reanotes.core.Journal
import app.reanotes.core.Lost
import app.reanotes.core.Note
import app.reanotes.core.NotePage
import app.reanotes.core.PdfRef
import app.reanotes.core.notesIn
import app.reanotes.core.readNotability
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipFile

private const val MAX_NOTE = 512L shl 20
private const val MAX_ARCHIVE = 8L shl 30
private const val MAX_SESSION = 64L shl 20
private const val MAX_PICTURE = 32L shl 20

private class Imported(val name: String, val notebook: Long?, val note: Note?)

private const val REPORTS = "imports"

/** What an import is doing now, then what it came to. Read and written on the main thread. */
private class Job {
    var done = 0
    var total = 0
    var name = ""
    var results: List<Imported>? = null
    @Volatile var cancelled = false
}

/**
 * Makes a notebook from each Notability file, in one dialog that shows how far it has
 * got and then what came across. Each notebook's own report waits for its first opening.
 */
object NotabilityImport {
    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var job: Job? = null
    private var dialog: AlertDialog? = null
    private var update: (() -> Unit)? = null

    fun run(activity: Activity, uris: List<Uri>, parent: Long, open: (Long) -> Unit, refresh: () -> Unit) {
        if (uris.isEmpty() || (job != null && job?.results == null)) return
        val app = activity.applicationContext
        val now = Job().apply { total = uris.size }
        job = now
        attach(activity, open, refresh)
        worker.execute {
            fun step(name: String) = ui.post {
                now.name = name
                update?.invoke()
            }
            fun finished() = ui.post {
                now.done++
                update?.invoke()
            }
            val results = uris.flatMap { uri ->
                if (now.cancelled) return@flatMap emptyList()
                val file = runCatching {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment.orEmpty()
                val title = file.removeSuffix(".note").removeSuffix(".zip").ifBlank { "Notability" }
                val temp = File(app.cacheDir, "note.zip")
                step(title)
                try {
                    app.contentResolver.openInputStream(uri)!!.use { input ->
                        temp.outputStream().use { copy(input, it, MAX_ARCHIVE) }
                    }
                    val inside = ZipFile(temp).use { zip -> notesIn(zip.entries().asSequence().map { it.name }) }
                    if (inside.isEmpty()) {
                        listOf(one(app, temp, title, parent)).also { finished() }
                    } else {
                        // The zip counted as one; it is really this many.
                        ui.post { now.total += inside.size - 1 }
                        archive(app, temp, title, parent, inside, now, ::step, ::finished)
                    }
                } catch (e: Exception) {
                    Log.e("ReaNotes", "note not imported", e)
                    finished()
                    listOf(Imported(title, null, null))
                } catch (e: OutOfMemoryError) {
                    Log.e("ReaNotes", "note too large", e)
                    finished()
                    listOf(Imported(title, null, null))
                } finally {
                    temp.delete()
                }
            }
            ui.post {
                now.results = results
                update?.invoke()
            }
        }
    }

    /** Shows the import that is running, or its unread result, over [activity]. */
    fun attach(activity: Activity, open: (Long) -> Unit, refresh: () -> Unit) {
        val shown = job ?: return
        // The window of a destroyed activity is gone already.
        runCatching { dialog?.dismiss() }
        val status = TextView(activity).apply {
            textSize = 16f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(24), activity.dp(16), activity.dp(24), 0)
            addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(12) })
            addView(status)
        }
        val made = AlertDialog.Builder(activity)
            .setTitle(R.string.note_report)
            .setView(ScrollView(activity).apply { addView(body) })
            .setCancelable(false)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.open_notebook, null)
            .create()
        made.show()
        made.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog = made
        val stop = made.getButton(AlertDialog.BUTTON_NEGATIVE)
        val go = made.getButton(AlertDialog.BUTTON_POSITIVE)
        fun close() {
            job = null
            update = null
            dialog = null
            made.dismiss()
        }
        var told = false
        update = update@{
            if (activity.isDestroyed) return@update
            val results = shown.results
            if (results == null) {
                bar.max = shown.total
                bar.progress = shown.done
                bar.isIndeterminate = shown.total == 1
                status.text = if (shown.cancelled) activity.getString(R.string.import_stopping)
                else activity.getString(
                    R.string.import_status, minOf(shown.done + 1, shown.total), shown.total, shown.name,
                )
                go.visibility = View.GONE
                stop.isEnabled = !shown.cancelled
                // Replaces the dialog's own handler, which would close it.
                stop.setOnClickListener {
                    shown.cancelled = true
                    update?.invoke()
                }
            } else if (!told) {
                told = true
                bar.visibility = View.GONE
                status.text = summary(activity, results, shown.cancelled)
                stop.isEnabled = true
                stop.setText(R.string.done)
                stop.setOnClickListener { close() }
                val only = results.singleOrNull()?.notebook
                go.visibility = if (only != null) View.VISIBLE else View.GONE
                go.setOnClickListener {
                    close()
                    only?.let(open)
                }
                refresh()
            }
        }
        update?.invoke()
    }

    /** The first time an imported notebook is opened, says what came across. */
    fun firstOpening(activity: Activity, notebook: Long) {
        val reports = activity.getSharedPreferences(REPORTS, Context.MODE_PRIVATE)
        val saved = reports.getString(notebook.toString(), null) ?: return
        val (counts, names) = saved.split(';', limit = 2)
        val n = counts.split(',').map { it.toInt() }
        val name = Store.library.get(notebook)?.name.orEmpty()
        val text = activity.getString(R.string.note_counts, name, n[0], n[1], n[2], n[3], n[4])
        val lost = names.split(',').mapNotNull { saw -> Lost.entries.firstOrNull { it.name == saw } }
            .joinToString("") { "\n• " + activity.getString(reason(it)) }
        AlertDialog.Builder(activity)
            .setTitle(R.string.note_report)
            .setMessage(if (lost.isEmpty()) text else text + "\n\n" + activity.getString(R.string.note_changed) + lost)
            .setPositiveButton(R.string.done, null)
            .setOnDismissListener { reports.edit().remove(notebook.toString()).apply() }
            .show()
    }

    private fun copy(from: InputStream, to: OutputStream, limit: Long) {
        val buffer = ByteArray(65536)
        var total = 0L
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return
            total += n
            if (total > limit) throw IOException("file too large")
            to.write(buffer, 0, n)
        }
    }

    /**
     * Every note in a zip, under a new folder named after it so nothing already
     * here is touched. One bad note does not stop the rest.
     */
    private fun archive(
        app: Context, file: File, title: String, parent: Long, notes: List<Archived>,
        job: Job, step: (String) -> Unit, finished: () -> Unit,
    ): List<Imported> =
        ZipFile(file).use { zip ->
            fun folder(inside: Long, name: String) = Store.onDisk { Store.library.createFolder(inside, name).id }
            val top = folder(parent, title)
            val made = HashMap<List<String>, Long>()
            // A zip of one folder named like itself needs no second level.
            val skip = if (notes.all { it.folders.firstOrNull().equals(title, ignoreCase = true) }) 1 else 0
            val temp = File(app.cacheDir, "note-inside.zip")
            notes.mapNotNull { note ->
                if (job.cancelled) return@mapNotNull null
                step(note.name)
                try {
                    var at = top
                    val folders = note.folders.drop(skip)
                    for (i in folders.indices) {
                        at = made.getOrPut(folders.subList(0, i + 1)) { folder(at, folders[i]) }
                    }
                    zip.getInputStream(zip.getEntry(note.entry)).use { input ->
                        temp.outputStream().use { copy(input, it, MAX_NOTE) }
                    }
                    one(app, temp, note.name, at)
                } catch (e: Exception) {
                    Log.e("ReaNotes", "note not imported", e)
                    Imported(note.name, null, null)
                } catch (e: OutOfMemoryError) {
                    Log.e("ReaNotes", "note too large", e)
                    Imported(note.name, null, null)
                } finally {
                    temp.delete()
                    finished()
                }
            }
        }

    private fun one(app: Context, file: File, title: String, parent: Long): Imported = ZipFile(file).use { zip ->
        val cache = app.cacheDir
        val session = zip.entries().asSequence().firstOrNull { it.name.endsWith("/Session.plist") }
            ?: throw IOException("not a Notability note")
        val folder = session.name.removeSuffix("Session.plist")
        val bytes = java.io.ByteArrayOutputStream().also { out ->
            zip.getInputStream(session).use { copy(it, out, MAX_SESSION) }
        }.toByteArray()
        // Entry names are only looked up, never used as paths of ours.
        val pictures = HashMap<String, File?>()
        fun extract(path: String): File? = pictures.getOrPut(path) {
            val entry = zip.getEntry(folder + path)?.takeIf { it.size in 1..MAX_PICTURE } ?: return@getOrPut null
            val out = File(cache, "note-picture-${pictures.size}")
            zip.getInputStream(entry).use { input -> out.outputStream().use { copy(input, it, MAX_PICTURE) } }
            out
        }
        // PDFs go straight to where the library keeps them; unused ones are removed.
        val documents = HashMap<String, Pair<Long, List<Pair<Float, Float>>>?>()
        val used = HashSet<Long>()
        fun pdf(path: String): Pair<Long, List<Pair<Float, Float>>>? = documents.getOrPut(path) {
            val entry = zip.getEntry(folder + path)?.takeIf { it.size in 1..MAX_NOTE } ?: return@getOrPut null
            val doc = Store.library.newDocument()
            val out = Store.library.pdfFile(doc)
            val sizes = runCatching {
                zip.getInputStream(entry).use { input -> out.outputStream().use { copy(input, it, MAX_NOTE) } }
                Pdf.load(out, null).use { renderer ->
                    (0 until renderer.pageCount).map { i ->
                        renderer.openPage(i).use { it.width.toFloat() to it.height.toFloat() }
                    }
                }
            }.onFailure { Log.w("ReaNotes", "PDF not read: $it") }.getOrNull()
            if (sizes == null) {
                out.delete()
                null
            } else doc to sizes
        }
        try {
            val sizes = HashMap<String, Pair<String, Pair<Int, Int>>>()
            val note = readNotability(bytes, pixels = pixels@{ path ->
                val picture = extract(path) ?: return@pixels null
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(picture.path, options)
                val type = when (options.outMimeType) {
                    "image/png" -> "png"
                    "image/jpeg" -> "jpg"
                    "image/webp" -> "webp"
                    "image/gif" -> "gif"
                    else -> return@pixels null
                }
                (options.outWidth to options.outHeight).also { sizes[path] = type to it }
            }, pdfPages = { path -> pdf(path)?.second })
            // Recordings sit beside their list; the list alone means there are none.
            val audio = zip.entries().asSequence().any {
                it.name.startsWith(folder + "Recordings/") && !it.isDirectory && !it.name.endsWith("library.plist")
            }
            val lost = if (audio) note.lost + Lost.AUDIO else note.lost
            val full = Note(note.paper, note.pages, note.strokes, note.shapes, note.pictures, note.boxes, lost)
            val stored = HashMap<String, String>()
            val pages = full.pages.map { page ->
                NotePage(
                    page.strokes,
                    pdf = page.pdf, index = page.index, width = page.width, height = page.height,
                    bookmarked = page.bookmarked,
                    texts = page.texts.map { box ->
                        val picture = box.picture ?: return@map box
                        val name = stored.getOrPut(picture.file) {
                            Pictures.store(pictures.getValue(picture.file)!!, sizes.getValue(picture.file).first)
                        }
                        box.copy(picture = picture.copy(file = name))
                    },
                )
            }
            val refs = pages.map { page ->
                val doc = page.pdf?.let { documents[it]?.first }
                val ref = doc?.let { PdfRef(it, page.index, page.width, page.height) }
                doc?.let(used::add)
                ref to page.bookmarked
            }
            val id = save(title, parent, full, pages, refs)
            used.forEach(Pdf::prepare)
            app.getSharedPreferences(REPORTS, Context.MODE_PRIVATE).edit().putString(
                id.toString(),
                listOf(full.pages.size, full.strokes, full.shapes, full.pictures, full.boxes).joinToString(",") +
                    ";" + full.lost.sorted().joinToString(",") { it.name },
            ).apply()
            Imported(title, id, full)
        } catch (e: Throwable) {
            used.clear()
            throw e
        } finally {
            documents.values.filterNotNull().filter { it.first !in used }
                .forEach { Store.library.pdfFile(it.first).delete() }
            pictures.values.forEach { it?.delete() }
        }
    }

    private fun save(
        title: String, parent: Long, note: Note, pages: List<NotePage>, refs: List<Pair<PdfRef?, Boolean>>,
    ): Long = Store.onDisk {
        val library = Store.library
        val book = library.createImported(parent, title, note.paper, refs)
        try {
            pages.forEachIndexed { i, page ->
                if (page.strokes.isEmpty() && page.texts.isEmpty()) return@forEachIndexed
                Journal(library.pageFile(book.pages[i].id)).apply {
                    load()
                    append(Edit(page.strokes, emptyList(), addedText = page.texts))
                    close()
                }
            }
        } catch (e: Exception) {
            library.delete(book.id)
            throw e
        }
        book.id
    }

    /** Totals, the notes that failed and, for several, what changed anywhere. */
    private fun summary(activity: Activity, results: List<Imported>, stopped: Boolean): String {
        val done = results.mapNotNull { it.note }
        val parts = mutableListOf<String>()
        if (stopped) parts += activity.getString(R.string.import_stopped)
        parts += activity.getString(R.string.import_done, done.size, done.sumOf { it.pages.size })
        results.filter { it.note == null }.forEach { parts += activity.getString(R.string.note_failed, it.name) }
        val lost = done.flatMap { it.lost }.groupingBy { it }.eachCount().toSortedMap()
        if (results.size > 1 && lost.isNotEmpty()) {
            parts += activity.getString(R.string.note_changed) +
                lost.entries.joinToString("") { "\n• " + activity.getString(reason(it.key)) + " (" + it.value + ")" }
        }
        if (done.isNotEmpty()) parts += activity.getString(R.string.import_each)
        return parts.joinToString("\n\n")
    }

    private fun reason(lost: Lost) = when (lost) {
        Lost.FONTS -> R.string.lost_fonts
        Lost.PAGE_TEXT -> R.string.lost_page_text
        Lost.AUDIO -> R.string.lost_audio
        Lost.PDF -> R.string.lost_pdf
        Lost.PDF_MARKS -> R.string.lost_pdf_marks
        Lost.SHAPES -> R.string.lost_shapes
        Lost.PICTURE_DRAWING -> R.string.lost_picture_drawing
        Lost.PICTURE -> R.string.lost_picture
        Lost.PAPER -> R.string.lost_paper
        Lost.LIST_MARKERS -> R.string.lost_list_markers
        Lost.CAPTION -> R.string.lost_caption
    }
}
