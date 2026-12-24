/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.annotation.TargetApi
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.models.selection.SelectionBoundary
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import app.penable.core.PdfRef
import app.penable.core.findAll
import app.penable.core.pdf.PdfFile
import app.penable.core.pdf.PdfWriter
import app.penable.core.pdf.TextLine
import app.penable.core.pdf.notes
import app.penable.core.pdf.text
import java.io.File
import java.util.concurrent.Executors

/** What a search of one page gave: [hasText] is false for a page that is only pictures. */
class Found(val rects: List<RectF>, val hasText: Boolean)

/** Android's PDF engine, one document at a time: it is not thread safe. */
object Pdf {
    private val open = LinkedHashMap<Long, PdfRenderer>()
    private const val KEEP = 2

    fun load(file: File, password: String?): PdfRenderer {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            if (password != null && Build.VERSION.SDK_INT >= 35) {
                PdfRenderer(descriptor, LoadParams.Builder().setPassword(password).build())
            } else PdfRenderer(descriptor)
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
    }

    /** Runs [use] on a stored PDF, keeping the last few documents open. */
    @Synchronized
    fun <T> with(doc: Long, use: (PdfRenderer) -> T): T {
        val renderer = open.remove(doc) ?: run {
            val view = Store.library.viewFile(doc)
            if (view.isFile) load(view, null) else load(Store.library.pdfFile(doc), Store.library.password(doc))
        }
        open[doc] = renderer
        while (open.size > KEEP) open.remove(open.keys.first())?.close()
        return use(renderer)
    }

    /**
     * Where [query] is on a page. The engine's own search wants the exact letters,
     * which Arabic seldom survives, so the page's text is matched here too.
     */
    fun search(ref: PdfRef, query: String): Found {
        val page = pageSearch(ref, query)
        // Typed boxes from other apps (or from here, shared and brought back).
        val notes = runCatching {
            PdfFile.open(Store.library.pdfFile(ref.doc)).notes(ref.index)
        }.getOrNull().orEmpty()
        val more = matches(notes, query).filter { r -> page.rects.none { RectF.intersects(it, r) } }
        return Found(page.rects + more, page.hasText || notes.isNotEmpty())
    }

    private fun pageSearch(ref: PdfRef, query: String): Found {
        // Our own reading of the page comes first: see PdfText.
        val lines = runCatching { reader(ref.doc)?.text(ref.index) }
            .onFailure { Log.w("Penable", "text not read: $it") }.getOrNull().orEmpty()
        val read = lines.any { it.text.isNotBlank() }
        if (read && (lines.first().exact || Build.VERSION.SDK_INT < 35)) return Found(matches(lines, query), true)
        // Protected files and the like, which only the engine can read.
        if (Build.VERSION.SDK_INT < 35) return Found(emptyList(), true)
        val engine = engineSearch(ref, query)
        // Rough places from our reading beat none from the engine.
        return if (read && engine.rects.isEmpty()) Found(matches(lines, query), true) else engine
    }

    /** The words of a page, for searching every notebook at once. */
    fun words(ref: PdfRef): String {
        val lines = runCatching { reader(ref.doc)?.text(ref.index) }.getOrNull().orEmpty()
        val notes = runCatching { PdfFile.open(Store.library.pdfFile(ref.doc)).notes(ref.index) }.getOrNull().orEmpty()
        var page = lines.joinToString("\n") { it.text }
        // Where our own reading finds nothing, or guesses, the engine may do better.
        if (Build.VERSION.SDK_INT >= 35 && (page.isBlank() || !lines.first().exact)) {
            val engine = runCatching {
                with(ref.doc) { r -> r.openPage(ref.index).use { p -> p.textContents.joinToString("\n") { it.text } } }
            }.getOrNull().orEmpty()
            if (engine.isNotBlank()) page = engine
        }
        return (listOf(page) + notes.map { it.text }).joinToString("\n")
    }

    private fun matches(lines: List<TextLine>, query: String): List<RectF> {
        // Lines are joined so that a phrase may run from one to the next.
        val all = lines.joinToString("\n") { it.text }
        val starts = IntArray(lines.size)
        for (i in 1 until lines.size) starts[i] = starts[i - 1] + lines[i - 1].text.length + 1
        return findAll(all, query).flatMap { range ->
            lines.indices.mapNotNull { i ->
                val from = maxOf(range.first - starts[i], 0)
                val to = minOf(range.last - starts[i], lines[i].text.length - 1)
                if (from > to) null else lines[i].around(from, to).let { RectF(it[0], it[1], it[2], it[3]) }
            }
        }
    }

    private var read: Pair<Long, PdfFile?>? = null

    @Synchronized
    private fun reader(doc: Long): PdfFile? {
        read?.let { if (it.first == doc) return it.second }
        // The display copy, where there is one, also holds the text of annotations.
        val view = Store.library.viewFile(doc)
        val file = runCatching {
            PdfFile.open(if (view.isFile) view else Store.library.pdfFile(doc))
        }.getOrNull()
        read = doc to file
        return file
    }

    @TargetApi(35)
    private fun engineSearch(ref: PdfRef, query: String): Found = with(ref.doc) { renderer ->
        renderer.openPage(ref.index).use { page ->
            val text = page.textContents.joinToString("\n") { it.text }
            val found = findAll(text, query, extracted = true).flatMap { range ->
                page.selectContent(SelectionBoundary(range.first), SelectionBoundary(range.last + 1))
                    ?.selectedTextContents?.flatMap { it.bounds }.orEmpty()
            }.toMutableList()
            // Text the engine cuts short can still be searched by the engine itself.
            for (rect in page.searchText(query).flatMap { it.bounds }) {
                if (found.none { RectF.intersects(it, rect) }) found += rect
            }
            Found(found, text.isNotBlank())
        }
    }

    /**
     * Android's engine leaves out most annotations, such as ink made elsewhere, so
     * a PDF that has them is shown from a copy with them drawn in. The original is
     * kept as it came and is what sharing starts from. Protected files are shown
     * as the engine draws them.
     */
    fun prepare(doc: Long) {
        val view = Store.library.viewFile(doc)
        runCatching {
            val source = PdfFile.open(Store.library.pdfFile(doc))
            var made = false
            view.outputStream().buffered().use { made = PdfWriter(it).writeForDisplay(source) }
            if (!made) view.delete()
        }.onFailure {
            Log.w("Penable", "annotations not drawn: $it")
            view.delete()
        }
    }

    /**
     * Paints a PDF page into [bitmap]. [toBitmap] maps page points to its pixels.
     * False if it could not be read.
     */
    fun render(ref: PdfRef, bitmap: Bitmap, toBitmap: Matrix): Boolean = runCatching {
        with(ref.doc) { renderer ->
            renderer.openPage(ref.index).use { page ->
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, toBitmap, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }.onFailure { Log.e("Penable", "page ${ref.index} not rendered", it) }.isSuccess
}

/**
 * Asks for the password of a protected PDF that came without it, as in a notebook
 * someone shared, and calls [done] once it is known. Does nothing if none is needed.
 */
fun unlockPdf(activity: Activity, doc: Long, typed: String? = null, done: () -> Unit) {
    // Older Android cannot open protected files at all.
    if (Build.VERSION.SDK_INT < 35) return
    PdfImport.io.execute {
        val error = runCatching { Pdf.load(Store.library.pdfFile(doc), typed).close() }.exceptionOrNull()
        activity.runOnUiThread {
            if (activity.isDestroyed) return@runOnUiThread
            if (error is SecurityException) {
                val message = if (typed == null) R.string.password_needed else R.string.wrong_password
                askPassword(activity, R.string.password, message) { if (it != null) unlockPdf(activity, doc, it, done) }
            } else if (error == null && typed != null) Store.change({ setPassword(doc, typed) }, done)
        }
    }
}

/** Copies PDFs in and makes a notebook of each, asking for a password where needed. */
class PdfImport(private val activity: Activity, private val parent: Long, private val done: (Long?) -> Unit) {
    private val ui = Handler(Looper.getMainLooper())
    private var last: Long? = null
    private var remaining = listOf<Uri>()

    fun run(uris: List<Uri>) {
        if (uris.isEmpty()) return done(last)
        val uri = uris.first()
        val rest = uris.drop(1)
        remaining = rest
        val doc = Store.library.newDocument()
        val file = Store.library.pdfFile(doc)
        io.execute {
            val name = runCatching {
                activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            val copied = runCatching {
                activity.contentResolver.openInputStream(uri)!!.use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }.isSuccess
            ui.post { if (copied) open(doc, title(name), null, rest) else failed(file, rest) }
        }
    }

    private fun title(name: String) = name.replace(Regex("(?i)\\.pdf$"), "").trim().take(200)
        .ifEmpty { activity.getString(R.string.title) }

    private fun open(doc: Long, name: String, password: String?, rest: List<Uri>) {
        val file = Store.library.pdfFile(doc)
        io.execute {
            val sizes = runCatching {
                Pdf.load(file, password).use { renderer ->
                    (0 until renderer.pageCount).map { i ->
                        renderer.openPage(i).use { it.width.toFloat() to it.height.toFloat() }
                    }
                }
            }
            val found = sizes.getOrNull()
            val large = password == null && found != null && found.isNotEmpty() &&
                Shrink.worthAsking(file.length(), found.size)
            if (large) {
                offer(doc, name, found!!)
                return@execute
            }
            if (sizes.isSuccess && password == null) Pdf.prepare(doc)
            ui.post {
                val pages = sizes.getOrNull()
                when {
                    pages != null && pages.isNotEmpty() -> create(doc, name, pages, password, rest)
                    // Android answers a protected file, or a wrong password, this way.
                    sizes.exceptionOrNull() is SecurityException && Build.VERSION.SDK_INT >= 35 ->
                        ask(doc, name, password != null, rest)
                    else -> failed(file, rest)
                }
            }
        }
    }

    private fun create(doc: Long, name: String, pages: List<Pair<Float, Float>>, password: String?, rest: List<Uri>) {
        var id = 0L
        Store.change({ id = createPdfNotebook(parent, name, doc, pages, password).id }) {
            last = id.takeIf { it != 0L }
            run(rest)
        }
    }

    /**
     * For a large file: makes both smaller copies, so that the choice shows real
     * sizes, and keeps the one chosen. The file picked is never changed.
     * Runs on the importing thread.
     */
    private fun offer(doc: Long, name: String, pages: List<Pair<Float, Float>>) {
        val file = Store.library.pdfFile(doc)
        var waiting: AlertDialog? = null
        // Settled in Settings: only the copy wanted is made, and nothing is asked.
        val always = Settings(activity).largeFiles
        ui.post {
            if (!activity.isDestroyed && always == LargeFiles.ASK) {
                waiting = AlertDialog.Builder(activity).setTitle(name).setMessage(R.string.checking_size)
                    .setCancelable(false).show()
            }
        }
        val longest = pages.maxOf { maxOf(it.first, it.second) }
        val wanted = when (always) {
            LargeFiles.ASK -> Shrink.Level.entries.toList()
            LargeFiles.ORIGINAL -> emptyList()
            LargeFiles.HIGH -> listOf(Shrink.Level.HIGH)
            LargeFiles.COMPACT -> listOf(Shrink.Level.COMPACT)
        }
        val copies = wanted.map { level ->
            File(file.path + ".${level.name}").also { copy ->
                runCatching { Shrink.write(file, copy, longest, level) }.onFailure {
                    Log.w("Penable", "not reduced: $it")
                    copy.delete()
                }
            }
        }
        // A copy that failed or came out no smaller counts as the original.
        val choices = listOf(file) + copies.map { if (it.isFile && it.length() < file.length()) it else file }

        fun keep(chosen: File, password: String? = null) {
            io.execute {
                if (chosen != file) chosen.renameTo(file)
                copies.forEach { it.delete() }
                Pdf.prepare(doc)
                ui.post { create(doc, name, pages, password, remaining) }
            }
        }
        if (always != LargeFiles.ASK) {
            keep(choices.last())
            return
        }
        ui.post {
            waiting?.dismiss()
            if (activity.isDestroyed) return@post keep(file)
            val labels = listOf(R.string.keep_original, R.string.high_quality, R.string.compact)
                .mapIndexed { i, label ->
                    activity.getString(label, Formatter.formatShortFileSize(activity, choices[i].length()))
                }
            var picked = 0
            AlertDialog.Builder(activity)
                .setTitle(name)
                .setSingleChoiceItems(labels.toTypedArray(), 0) { _, which -> picked = which }
                .setPositiveButton(R.string.import_pdf) { _, _ -> keep(choices[picked]) }
                .setOnCancelListener { keep(file) }
                .show()
        }
    }

    private fun ask(doc: Long, name: String, wrong: Boolean, rest: List<Uri>) {
        if (activity.isDestroyed) return
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHint(R.string.password)
        }
        val frame = FrameLayout(activity).apply {
            setPadding(activity.dp(20), activity.dp(8), activity.dp(20), 0)
            addView(input)
        }
        fun skip() {
            Store.library.pdfFile(doc).delete()
            run(rest)
        }
        AlertDialog.Builder(activity)
            .setTitle(name)
            .setMessage(if (wrong) R.string.wrong_password else R.string.password_needed)
            .setView(frame)
            .setPositiveButton(R.string.open) { _, _ -> open(doc, name, input.text.toString(), rest) }
            .setNegativeButton(R.string.cancel) { _, _ -> skip() }
            .setOnCancelListener { skip() }
            .show()
    }

    private fun failed(file: File, rest: List<Uri>) {
        file.delete()
        Toast.makeText(activity, R.string.import_failed, Toast.LENGTH_LONG).show()
        run(rest)
    }

    companion object {
        internal val io = Executors.newSingleThreadExecutor()
    }
}
