/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import app.reanotes.core.Page
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import app.reanotes.core.TextBox
import app.reanotes.core.pdf.Annot
import app.reanotes.core.pdf.OutPage
import app.reanotes.core.pdf.PdfFile
import app.reanotes.core.pdf.PdfWriter
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Writes pages of a notebook out as a PDF. Call off the UI thread. */
class Export(private val context: Context, private val progress: (Int, Int) -> Unit) {
    /**
     * The original PDF pages with the ink and typed text added as standard
     * annotations. Throws [app.reanotes.core.pdf.Encrypted] for a protected PDF.
     */
    fun selectable(pages: List<Pair<Int, Page>>, to: File) {
        val contents = pages.map { read(it.second) }
        val sources = HashMap<Long, PdfFile>()
        // Pages with no PDF behind them get their paper drawn into one.
        val blank = pages.filter { it.second.pdf == null }.map { it.second }
        val paper = if (blank.isEmpty()) null else drawn(blank.map { it.width to it.height }) { i, canvas ->
            PaperDrawing().draw(canvas, blank[i])
        }
        // The look of every typed box, a page each.
        val all = contents.flatMap { it.texts }
        val boxes = all.map { TextItem(it) }
        val typed = boxes.filter { it.box.picture == null }
        val under = contents.flatMap { page ->
            val highlights = page.strokes.filter { it.tool.behind }.map { it.toItem() }
            page.texts.map { highlights }
        }
        // Typed boxes are drawn together as shapes and text; each picture is written
        // by us, because Android's PDF writer makes pictures its engine miscolours.
        val styled = if (typed.isEmpty()) null else drawn(typed.map { it.bounds.width() to it.bounds.height() }) { i, canvas ->
            val item = typed[i]
            canvas.translate(-item.bounds.left, -item.bounds.top)
            item.draw(canvas) { c -> highlight(c, under[boxes.indexOf(item)]) }
        }
        val looks = boxes.mapIndexed { i, item ->
            if (item.box.picture == null) styled!! to typed.indexOf(item)
            else pictureLook(item.box, under[i], File(to.parentFile, "look$i.pdf")) to 0
        }
        var nextBlank = 0
        var nextBox = 0
        val out = pages.mapIndexed { i, (number, page) ->
            progress(i + 1, pages.size)
            val marks = ArrayList<Annot>()
            // As on screen: highlighting, then typed text, then ink.
            val (behind, front) = contents[i].strokes.partition { it.tool.behind }
            behind.forEach { marks += annotation(it) }
            for (box in contents[i].texts) {
                val look = boxes[nextBox].bounds
                val (file, number) = looks[nextBox++]
                marks += Annot.Box(
                    file, number, look.left, look.top,
                    look.left + ceil(look.width()), look.top + ceil(look.height()), box.text,
                )
            }
            front.forEach { marks += annotation(it) }
            val ref = page.pdf
            val source = if (ref == null) paper!! else sources.getOrPut(ref.doc) {
                PdfFile.open(Store.library.pdfFile(ref.doc))
            }
            OutPage(source, ref?.index ?: nextBlank++, marks, bookmark(number, page))
        }
        write(out, to)
        boxes.indices.forEach { File(to.parentFile, "look$it.pdf").delete() }
    }

    private fun highlight(canvas: Canvas, items: List<Item>) {
        val paint = highlightPaint()
        for (item in items) {
            paint.color = item.data.color
            canvas.drawPath(item.path, paint)
        }
    }

    /**
     * What a picture box shows, cropped and turned, with the highlighting over it.
     * Only pixels go in: nothing the camera recorded, such as the place, is shared.
     */
    private fun pictureLook(box: TextBox, highlights: List<Item>, to: File): PdfFile {
        val picture = checkNotNull(box.picture)
        val full = Pictures.decode(Store.library.imageFile(picture.file), MAX_PIXELS.toInt() * 4 / 3)
        val item = TextItem(box, full)
        // As many pixels as the part shown has.
        val across = if (picture.turn % 2 == 0) full.width * (picture.right - picture.left)
        else full.height * (picture.bottom - picture.top)
        val scale = minOf(across / item.frame.width(), MAX_PIXELS / maxOf(item.bounds.width(), item.bounds.height()))
        val bitmap = Bitmap.createBitmap(
            maxOf(1, (item.bounds.width() * scale).roundToInt()),
            maxOf(1, (item.bounds.height() * scale).roundToInt()), Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        // See-through parts become white.
        canvas.drawColor(Color.WHITE)
        canvas.scale(bitmap.width / item.bounds.width(), bitmap.height / item.bounds.height())
        canvas.translate(-item.bounds.left, -item.bounds.top)
        item.draw(canvas) { highlight(it, highlights) }
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        to.outputStream().use {
            // A turned picture is clipped to itself, so the corners around it stay clear.
            val corners = if (box.angle == 0f) null else item.corners()
            PdfWriter(it).writeJpeg(item.bounds.width(), item.bounds.height(), bitmap.width, bitmap.height, jpeg, corners)
        }
        bitmap.recycle()
        full.recycle()
        return PdfFile.open(to)
    }

    /** Every page as one picture: looks the same everywhere, nothing can be picked out. */
    fun flattened(pages: List<Pair<Int, Page>>, to: File) {
        val scratch = File(to.parentFile, "pages").apply { mkdirs() }
        val out = pages.mapIndexed { i, (number, page) ->
            progress(i + 1, pages.size)
            val content = read(page)
            val scale = minOf(DPI / 72f, MAX_PIXELS / maxOf(page.width, page.height))
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).roundToInt(), (page.height * scale).roundToInt(), Bitmap.Config.ARGB_8888,
            )
            val ref = page.pdf
            if (ref != null) check(Pdf.render(ref, bitmap, Matrix().apply { setScale(scale, scale) })) { "page not read" }
            val canvas = Canvas(bitmap)
            canvas.scale(scale, scale)
            if (ref == null) PaperDrawing().draw(canvas, page)
            paintPage(canvas, content.texts.map { TextItem(it) }, content.strokes.map { it.toItem() })
            // Written here and not by Android's PDF writer, whose pictures its own
            // PDF engine draws in the wrong colours.
            val single = File(scratch, "$i.pdf")
            val pixels = IntArray(bitmap.width)
            single.outputStream().buffered().use { out ->
                PdfWriter(out).writePicture(page.width, page.height, bitmap.width, bitmap.height) { y, row ->
                    bitmap.getPixels(pixels, 0, pixels.size, 0, y, pixels.size, 1)
                    pixels.forEachIndexed { x, c ->
                        row[x * 3] = (c shr 16).toByte()
                        row[x * 3 + 1] = (c shr 8).toByte()
                        row[x * 3 + 2] = c.toByte()
                    }
                }
            }
            val one = PdfFile.open(single)
            bitmap.recycle()
            OutPage(one, 0, emptyList(), bookmark(number, page))
        }
        write(out, to)
        scratch.deleteRecursively()
    }

    private fun bookmark(number: Int, page: Page) =
        page.bookmark?.ifEmpty { context.getString(R.string.page_number, number + 1) }

    private fun write(pages: List<OutPage>, to: File) {
        to.outputStream().buffered().use { PdfWriter(it, context.getString(R.string.bookmarks)).write(pages) }
    }

    private fun read(page: Page): PageContent {
        var content: PageContent? = null
        val done = java.util.concurrent.CountDownLatch(1)
        Store.read(page.id, { it.run() }) {
            content = it
            done.countDown()
        }
        done.await()
        return checkNotNull(content) { "page not read" }
    }

    /** Draws pages with Android's PDF writer, which keeps shapes and text as such. */
    private fun drawn(sizes: List<Pair<Float, Float>>, draw: (Int, Canvas) -> Unit): PdfFile {
        val document = PdfDocument()
        try {
            sizes.forEachIndexed { i, (width, height) ->
                val page = document.startPage(
                    PdfDocument.PageInfo.Builder(ceil(width).toInt(), ceil(height).toInt(), i + 1).create(),
                )
                draw(i, page.canvas)
                document.finishPage(page)
            }
            val bytes = ByteArrayOutputStream()
            document.writeTo(bytes)
            return PdfFile(bytes.toByteArray())
        } finally {
            document.close()
        }
    }

    private fun annotation(stroke: StrokeData): Annot {
        if (stroke.tool.isMark) {
            val rects = FloatArray(stroke.count / 2 * 4)
            for (i in 0 until stroke.count / 2) {
                rects[i * 4] = stroke.x(i * 2)
                rects[i * 4 + 1] = stroke.y(i * 2)
                rects[i * 4 + 2] = stroke.x(i * 2 + 1)
                rects[i * 4 + 3] = stroke.y(i * 2 + 1)
            }
            val kind = when (stroke.tool) {
                Tool.UNDERLINE -> Annot.TextKind.UNDERLINE
                Tool.STRIKE_OUT -> Annot.TextKind.STRIKE_OUT
                else -> Annot.TextKind.HIGHLIGHT
            }
            return Annot.Text(kind, rects, stroke.color)
        }
        // The outline as drawn, its curves followed to a twentieth of a point.
        val points = stroke.toItem().path.approximate(0.05f)
        val rings = ArrayList<FloatArray>()
        val ring = ArrayList<Float>()
        for (i in points.indices step 3) {
            // Length does not advance across a jump to the next ring.
            val jump = i > 0 && points[i] == points[i - 3] &&
                (points[i + 1] != points[i - 2] || points[i + 2] != points[i - 1])
            if (jump) {
                rings += ring.toFloatArray()
                ring.clear()
            }
            ring += points[i + 1]
            ring += points[i + 2]
        }
        if (ring.isNotEmpty()) rings += ring.toFloatArray()
        val centre = FloatArray(stroke.count * 2) { if (it % 2 == 0) stroke.x(it / 2) else stroke.y(it / 2) }
        return Annot.Ink(rings, centre, stroke.size, stroke.color, stroke.tool == Tool.HIGHLIGHTER)
    }

    private companion object {
        const val DPI = 180
        const val MAX_PIXELS = 3000f
    }
}
