/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.os.Bundle
import app.penable.core.Align
import app.penable.core.pdf.text
import app.penable.core.Edit
import app.penable.core.Font
import app.penable.core.ListKind
import app.penable.core.Mark
import app.penable.core.Span
import app.penable.core.TextBox
import app.penable.core.Journal
import app.penable.core.Library
import app.penable.core.PageSize
import app.penable.core.Paper
import app.penable.core.ROOT
import app.penable.core.STRIDE
import app.penable.core.StrokeData
import app.penable.core.Tool
import kotlin.math.cos
import kotlin.math.sin

/** Replaces the bench app's notes with one notebook of `--ei strokes N` synthetic strokes, left open. */
class SeedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(packageName.endsWith(".bench"))
        // `--es dump yes` copies the last shared PDF out, changing nothing else.
        if (intent.hasExtra("dump")) {
            ShareProvider.folder(this).listFiles()?.forEach { it.copyTo(java.io.File(getExternalFilesDir(null), "out.pdf"), true) }
            return finish()
        }
        getSharedPreferences("tools", MODE_PRIVATE).edit().clear().commit()
        filesDir.listFiles()?.forEach { it.deleteRecursively() }
        val library = Library(filesDir)
        val book = library.createNotebook(ROOT, "Bench", 0, Paper.RULED, PageSize.A4)
        // `--ei pages N` makes the notebook N pages long.
        repeat(intent.getIntExtra("pages", 1) - 1) { library.addPage(book.id, 1, Paper.RULED, PageSize.A4) }
        val page = book.pages[0].id
        val strokes = (0 until intent.getIntExtra("strokes", 0)).map { n ->
            val x = 20 + (n % 50) * 11f
            val y = 60 + (n / 50) % 32 * 24f
            val samples = FloatArray(60 * STRIDE)
            for (i in 0 until 60) {
                val o = i * STRIDE
                samples[o] = x + i * 0.15f + 4 * sin(i / 5f)
                samples[o + 1] = y + 7 * cos(i / 4f)
                samples[o + 2] = i * 3f
                samples[o + 3] = 0.5f
                samples[o + 4] = 0.5f
                samples[o + 5] = 1f
            }
            StrokeData(n + 1L, Tool.PEN, 0xFF17202A.toInt(), 1.2f, samples)
        }
        // `--ei marks N` adds N broad highlighter strokes across the top rows.
        val marks = (0 until intent.getIntExtra("marks", 0)).map { n ->
            val samples = FloatArray(40 * STRIDE)
            for (i in 0 until 40) {
                val o = i * STRIDE
                samples[o] = 30f + i * 13f
                samples[o + 1] = 60f + n * 48f
                samples[o + 2] = i * 5f
                samples[o + 3] = 0.5f
                samples[o + 4] = 0.5f
                samples[o + 5] = 1f
            }
            StrokeData(50_000L + n, Tool.HIGHLIGHTER, 0x80FFD60A.toInt(), 16f, samples)
        }
        Journal(library.pageFile(page)).apply {
            load()
            append(Edit(strokes + marks, emptyList(), addedText = texts(intent.getIntExtra("texts", 0))))
            close()
        }
        getSharedPreferences("library", MODE_PRIVATE).edit().putLong("open", book.id).commit()
        // `--es pdf name` imports a file pushed to the app's external files folder and opens it.
        intent.getStringExtra("pdf")?.let { name ->
            val source = java.io.File(getExternalFilesDir(null), name)
            val password = intent.getStringExtra("password")
            // Opened first: a PDF already there that no notebook shows is cleared away as a leftover.
            Store.open(this)
            val doc = Store.library.newDocument()
            source.copyTo(library.pdfFile(doc))
            val sizes = Pdf.load(library.pdfFile(doc), password).use { r ->
                (0 until r.pageCount).map { i -> r.openPage(i).use { it.width.toFloat() to it.height.toFloat() } }
            }
            Pdf.prepare(doc)
            val imported = Store.library.createPdfNotebook(ROOT, name.removeSuffix(".pdf"), doc, sizes, password)
            getSharedPreferences("library", MODE_PRIVATE).edit().putLong("open", imported.id).commit()
        }
        // `--es find "a,b"` logs how often each is found on page 1 of the imported pdf.
        intent.getStringExtra("find")?.takeIf { android.os.Build.VERSION.SDK_INT >= 35 }?.let { queries ->
            Store.open(this)
            val doc = java.io.File(filesDir, "pdf").listFiles()!!.first { !it.name.endsWith(".view.pdf") }.nameWithoutExtension.toLong()
            app.penable.core.pdf.PdfFile.open(Store.library.viewFile(doc).takeIf { it.isFile } ?: Store.library.pdfFile(doc)).text(0).forEach { android.util.Log.i("Probe", "LINE ${it.text}") }
            for (q in queries.split(",")) {
                android.util.Log.i("Probe", "$q: ${Pdf.search(app.penable.core.PdfRef(doc, 0, 595f, 842f), q).rects.size}")
            }
        }
        // `--es picture yes` adds a made-up picture: coloured quarters on a large canvas.
        if (intent.hasExtra("picture")) {
            Store.open(this)
            val bitmap = android.graphics.Bitmap.createBitmap(4000, 3000, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            val paint = android.graphics.Paint()
            listOf(0xFFB3261E, 0xFF1E6B45, 0xFF1D4E89, 0xFFFFD60A).forEachIndexed { i, c ->
                paint.color = c.toInt()
                val x = (i % 2) * 2000f
                val y = (i / 2) * 1500f
                canvas.drawRect(x, y, x + 2000, y + 1500, paint)
            }
            val source = java.io.File(getExternalFilesDir(null), "made.jpg")
            source.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            val name = "made.jpg"
            source.copyTo(Store.library.imageFile(name), true)
            val id = getSharedPreferences("library", MODE_PRIVATE).getLong("open", 0)
            val at = Library(filesDir).get(id)!!.pages[0].id
            Journal(library.pageFile(at)).apply {
                load()
                append(Edit(emptyList(), emptyList(), addedText = listOf(
                    TextBox(900_000, 900_000, 100f, 330f, 320f, "", picture = app.penable.core.Picture(name, 0.75f), angle = intent.getFloatExtra("angle", 0f)),
                )))
                close()
            }
        }
        // `--es export selectable|flat` also writes the notebook to out.pdf there.
        intent.getStringExtra("export")?.let { mode ->
            Store.open(this)
            val id = getSharedPreferences("library", MODE_PRIVATE).getLong("open", 0)
            val pages = Store.library.get(id)!!.pages.withIndex().map { it.index to it.value }
            val to = java.io.File(getExternalFilesDir(null), "out.pdf")
            to.delete()
            val context = applicationContext
            kotlin.concurrent.thread {
                val export = Export(context) { _, _ -> }
                val started = System.currentTimeMillis()
                runCatching { if (mode == "flat") export.flattened(pages, to) else export.selectable(pages, to) }
                    .onSuccess { android.util.Log.i("Penable", "exported in ${System.currentTimeMillis() - started} ms") }
                    .onFailure { android.util.Log.e("Penable", "export failed", it) }
            }
        }
        // `--es backup pw` backs up with that password (empty for none) and restores it alongside.
        intent.getStringExtra("backup")?.let { password ->
            Store.open(this)
            val file = android.net.Uri.fromFile(java.io.File(getExternalFilesDir(null), "made.reanotes"))
            val app = applicationContext
            val started = System.currentTimeMillis()
            Backups.write(app, file, password) { ok ->
                android.util.Log.i("Penable", "backup $ok in ${System.currentTimeMillis() - started} ms")
                Backups.read(app, file, password, 0, "Restored", false) {
                    android.util.Log.i("Penable", "restore $it in ${System.currentTimeMillis() - started} ms")
                }
            }
        }
        // `--es notebook yes` writes the notebook as a shareable file and opens it again.
        if (intent.hasExtra("notebook")) {
            Store.open(this)
            val id = getSharedPreferences("library", MODE_PRIVATE).getLong("open", 0)
            val file = java.io.File(getExternalFilesDir(null), "one.reanotes")
            val app = applicationContext
            Backups.notebook(app, id, file) { ok ->
                Backups.read(app, android.net.Uri.fromFile(file), null, 0, null, false) {
                    val names = Store.library.children(0).map { e -> e.name + ":" + e.pages.size }
                    android.util.Log.i("Penable", "notebook $ok, ${file.length()} bytes, $it, now $names")
                }
            }
        }
        // `--es notability name` imports a file from the app's external files folder, as the picker would.
        intent.getStringExtra("notability")?.let { name ->
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Store.open(this)
            val started = android.os.SystemClock.uptimeMillis()
            val source = android.net.Uri.fromFile(java.io.File(getExternalFilesDir(null), name))
            NotabilityImport.run(this, listOf(source), ROOT, {}) {
                // The tree that came out, one line each, to compare with what went in.
                fun path(id: Long): String = Store.library.get(id)?.let { path(it.parent) + "/" + it.name }.orEmpty()
                java.io.File(getExternalFilesDir(null), "tree.txt").writeText(
                    Store.library.all().joinToString("\n") { (if (it.isFolder) "D" else "N") + "\t" + path(it.id) + "\t" + it.pages.size },
                )
                android.util.Log.i("Probe", "$name done in ${android.os.SystemClock.uptimeMillis() - started} ms")
            }
            return
        }
        // `--es compare n` imports t1..tn from the external files folder one at a time,
        // writes each as o1..on.pdf, and removes it again.
        intent.getStringExtra("compare")?.let { range ->
            Store.open(this)
            val (first, last) = range.split("-").map { it.toInt() }
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            compare(first, last)
            return
        }
        // `--es import yes` runs the made picture through the real import, dialog and all.
        if (intent.hasExtra("import")) {
            Store.open(this)
            val source = android.net.Uri.fromFile(java.io.File(getExternalFilesDir(null), "made.jpg"))
            Pictures.import(this, source, 357f) {
                android.util.Log.i("Probe", "imported ${it.file} ${it.aspect} ${Store.library.imageFile(it.file).length()}")
                finish()
            }
            return
        }
        finish()
    }

    private fun compare(i: Int, last: Int) {
        if (i > last) {
            android.util.Log.i("Probe", "compare finished")
            return finish()
        }
        val folder = getExternalFilesDir(null)
        val before = Store.library.all().map { it.id }.toSet()
        var moved = false
        fun next() {
            if (moved) return
            moved = true
            val made = Store.library.all().firstOrNull { it.id !in before }
            val context = applicationContext
            kotlin.concurrent.thread {
                runCatching {
                    val pages = made!!.pages.withIndex().map { it.index to it.value }
                    Export(context) { _, _ -> }.flattened(pages, java.io.File(folder, "o$i.pdf"))
                }.onSuccess { android.util.Log.i("Probe", "$i ok ${made!!.pages.size}") }
                    .onFailure { android.util.Log.e("Probe", "$i failed $it") }
                runOnUiThread {
                    made?.let { Store.library.delete(it.id) }
                    compare(i + 1, last)
                }
            }
        }
        NotabilityImport.run(this, listOf(android.net.Uri.fromFile(java.io.File(folder, "t$i"))), ROOT, {}) { next() }
    }

    /** Boxes in several scripts and directions, repeated to make [n]. */
    private fun texts(n: Int): List<TextBox> {
        val samples = listOf(
            TextBox(0, 0, 0f, 0f, 260f,
                "الاهتزاز المخمَّد\nتتناقص سعة الاهتزاز مع الزمن، ويُسمّى ذلك التخميد (damping).\nWhen damping is light, the period T = 2π/ω barely changes.\nمعامل الجودة Q = 25 في هذا المثال",
                listOf(Span(0, 16, Mark.BOLD), Span(0, 16, Mark.SIZE, 2800)), font = Font.NASKH),
            TextBox(0, 0, 0f, 0f, 260f, "خطة المراجعة\nقراءة الفصل الرابع\nحل أسئلة Problem sheet 6\nShopping first\nثانياً",
                lists = listOf(ListKind.NONE, ListKind.NUMBER, ListKind.NUMBER, ListKind.NUMBER, ListKind.CHECKED),
                font = Font.NASKH, rtl = true, background = 0xFFFFF4C2.toInt(), indents = listOf(0, 0, 1)),
            TextBox(0, 0, 0f, 0f, 260f, "עברית עם English\n中文与日本語のテキスト\nहिन्दी पाठ 😀\n\u200Fforced right to left.",
                lists = listOf(ListKind.BULLET, ListKind.BULLET, ListKind.CHECK), indents = listOf(0, 1, 2)),
            TextBox(0, 0, 0f, 0f, 260f, "Serif, centred, italic and underlined words wrap onto further lines here.",
                listOf(Span(15, 21, Mark.ITALIC), Span(26, 36, Mark.UNDERLINE), Span(37, 42, Mark.COLOR, 0xFFB3261E.toInt())),
                font = Font.SERIF, align = Align.CENTER),
        )
        return (0 until n).map {
            samples[it % samples.size].copy(
                id = 100_000L + it, order = 100_000L + it, x = 20f + (it / 4 % 2) * 285, y = 30f + (it % 4) * 190 + (it / 8) * 6,
            )
        }
    }
}
