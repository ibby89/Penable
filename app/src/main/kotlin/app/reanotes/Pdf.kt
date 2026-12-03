/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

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
import android.util.Log
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import app.reanotes.core.PdfRef
import app.reanotes.core.findAll
import app.reanotes.core.pdf.PdfFile
import app.reanotes.core.pdf.PdfWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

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
    @TargetApi(35)
    fun search(ref: PdfRef, query: String): List<RectF> = with(ref.doc) { renderer ->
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
            found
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
            val source = PdfFile(Store.library.pdfFile(doc).readBytes())
            val bytes = ByteArrayOutputStream()
            if (PdfWriter(bytes).writeForDisplay(source)) view.writeBytes(bytes.toByteArray())
        }.onFailure {
            Log.w("ReaNotes", "annotations not drawn: $it")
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
    }.onFailure { Log.e("ReaNotes", "page ${ref.index} not rendered", it) }.isSuccess
}

/** Copies PDFs in and makes a notebook of each, asking for a password where needed. */
class PdfImport(private val activity: Activity, private val parent: Long, private val done: (Long?) -> Unit) {
    private val ui = Handler(Looper.getMainLooper())
    private var last: Long? = null

    fun run(uris: List<Uri>) {
        if (uris.isEmpty()) return done(last)
        val uri = uris.first()
        val rest = uris.drop(1)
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
            if (sizes.isSuccess && password == null) Pdf.prepare(doc)
            ui.post {
                val pages = sizes.getOrNull()
                when {
                    pages != null && pages.isNotEmpty() -> {
                        var id = 0L
                        Store.change({ id = createPdfNotebook(parent, name, doc, pages, password).id }) {
                            last = id.takeIf { it != 0L }
                            run(rest)
                        }
                    }
                    // Android answers a protected file, or a wrong password, this way.
                    sizes.exceptionOrNull() is SecurityException && Build.VERSION.SDK_INT >= 35 ->
                        ask(doc, name, password != null, rest)
                    else -> failed(file, rest)
                }
            }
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

    private companion object {
        val io = Executors.newSingleThreadExecutor()
    }
}
