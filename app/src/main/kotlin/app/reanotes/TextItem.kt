/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.Matrix
import android.graphics.Bitmap
import app.reanotes.core.Picture
import app.reanotes.core.SIZE_STEPS
import kotlin.math.roundToInt
import android.graphics.Typeface
import android.graphics.fonts.Font as FontFile
import android.graphics.fonts.FontFamily
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.text.style.UpdateLayout
import app.reanotes.core.Align
import app.reanotes.core.Font
import app.reanotes.core.ListKind
import app.reanotes.core.Mark
import app.reanotes.core.Span
import app.reanotes.core.TextBox
import app.reanotes.core.fitted
import app.reanotes.core.listNumber
import java.io.File

/**
 * Text is laid out in thirds of a point, in the page and in the editor alike, and
 * scaled to the screen. One layout means a line never breaks differently when
 * editing ends or the page is zoomed.
 */
const val UNITS = 3f
const val PAD_X = 18 // layout units
const val PAD_Y = 12

object Fonts {
    private lateinit var app: Context

    fun open(context: Context) {
        app = context.applicationContext
    }

    /** Bundled, so Arabic looks the same on every device. Other scripts use the system's fonts. */
    private fun naskhFamily(vararg weights: String): Typeface = runCatching {
        val files = weights.map { FontFile.Builder(app.assets, "fonts/NotoNaskhArabic-$it.ttf").build() }
        val family = FontFamily.Builder(files.first())
        files.drop(1).forEach { family.addFont(it) }
        Typeface.CustomFallbackBuilder(family.build()).setSystemFallback("sans-serif").build()
    }.getOrDefault(Typeface.DEFAULT)

    val naskh by lazy { naskhFamily("Regular", "Bold") }

    /** Nunito Sans, then IBM Plex Sans Arabic, then the system's fonts for other scripts. */
    val ui: Typeface by lazy {
        fun family(name: String) = FontFamily.Builder(FontFile.Builder(app.assets, "fonts/$name-Regular.ttf").build())
            .addFont(FontFile.Builder(app.assets, "fonts/$name-Bold.ttf").build())
            .build()
        runCatching {
            Typeface.CustomFallbackBuilder(family("NunitoSans"))
                .addCustomFallback(family("IBMPlexSansArabic"))
                .setSystemFallback("sans-serif")
                .build()
        }.getOrDefault(Typeface.DEFAULT)
    }

    /**
     * Some systems (ColorOS among them) answer "serif" with their sans face, so
     * Android's own serif files are used directly where they exist.
     */
    private val serif by lazy {
        runCatching {
            val files = listOf("Regular", "Bold", "Italic", "BoldItalic")
                .map { FontFile.Builder(File("/system/fonts/NotoSerif-$it.ttf")).build() }
            val family = FontFamily.Builder(files.first())
            files.drop(1).forEach { family.addFont(it) }
            Typeface.CustomFallbackBuilder(family.build()).setSystemFallback("serif").build()
        }.getOrDefault(Typeface.SERIF)
    }

    private val mono by lazy {
        val file = File("/system/fonts/DroidSansMono.ttf")
        runCatching {
            Typeface.CustomFallbackBuilder(FontFamily.Builder(FontFile.Builder(file).build()).build())
                .setSystemFallback("monospace").build()
        }.getOrDefault(Typeface.MONOSPACE)
    }

    fun face(font: Font): Typeface = when (font) {
        Font.SANS -> Typeface.SANS_SERIF
        Font.NASKH -> naskh
        Font.SERIF -> serif
        Font.MONO -> mono
    }
}

class BoldSpan : StyleSpan(Typeface.BOLD)
class ItalicSpan : StyleSpan(Typeface.ITALIC)
class UnderSpan : UnderlineSpan()
class ColorSpan(color: Int) : ForegroundColorSpan(color)

/** A size for some words, [value] as a [Span] stores it. */
class SizeSpan(val value: Int) : AbsoluteSizeSpan((value * UNITS / SIZE_STEPS).roundToInt())

fun spanFor(mark: Mark, value: Int): Any = when (mark) {
    Mark.BOLD -> BoldSpan()
    Mark.ITALIC -> ItalicSpan()
    Mark.UNDERLINE -> UnderSpan()
    Mark.COLOR -> ColorSpan(value)
    Mark.SIZE -> SizeSpan(value)
}

/** Our own character styles on [text]; anything else (the keyboard's, say) is ignored. */
fun marksIn(text: Spanned): List<Span> = text.getSpans(0, text.length, Any::class.java).mapNotNull {
    val start = text.getSpanStart(it)
    val end = text.getSpanEnd(it)
    when (it) {
        is BoldSpan -> Span(start, end, Mark.BOLD)
        is ItalicSpan -> Span(start, end, Mark.ITALIC)
        is UnderSpan -> Span(start, end, Mark.UNDERLINE)
        is ColorSpan -> Span(start, end, Mark.COLOR, it.foregroundColor)
        is SizeSpan -> Span(start, end, Mark.SIZE, it.value)
        else -> null
    }
}

fun applyMarks(text: Spannable, spans: List<Span>) {
    text.getSpans(0, text.length, Any::class.java)
        .filter { it is BoldSpan || it is ItalicSpan || it is UnderSpan || it is ColorSpan || it is SizeSpan }
        .forEach { text.removeSpan(it) }
    for (s in spans) {
        // Typing at the end of a styled word carries the style on.
        text.setSpan(spanFor(s.mark, s.value), s.start, s.end, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
    }
}

/**
 * The bullet, number or tick box beside a paragraph. The layout gives the side:
 * [dir] is -1 for a right-to-left paragraph, so lists mirror in any language.
 */
class ListSpan(private val kind: ListKind, private val number: Int, private val size: Float) :
    LeadingMarginSpan, UpdateLayout {
    val indent = (size * 1.6f).toInt()

    override fun getLeadingMargin(first: Boolean) = indent

    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?,
    ) {
        if (text !is Spanned || text.getSpanStart(this) != start) return
        val centre = x + dir * indent / 2f
        val middle = baseline - size * 0.35f
        val style = p.style
        val width = p.strokeWidth
        when (kind) {
            ListKind.BULLET -> c.drawCircle(centre, middle, size * 0.16f, p)
            ListKind.NUMBER -> {
                val label = "$number."
                val half = p.measureText(label) / 2
                c.drawTextRun(label, 0, label.length, 0, label.length, centre - half, baseline.toFloat(), dir < 0, p)
            }
            ListKind.CHECK, ListKind.CHECKED -> {
                val r = size * 0.36f
                p.style = Paint.Style.STROKE
                p.strokeWidth = size * 0.09f
                c.drawRoundRect(centre - r, middle - r, centre + r, middle + r, r / 3, r / 3, p)
                if (kind == ListKind.CHECKED) {
                    c.drawLine(centre - r * 0.55f, middle, centre - r * 0.1f, middle + r * 0.45f, p)
                    c.drawLine(centre - r * 0.1f, middle + r * 0.45f, centre + r * 0.6f, middle - r * 0.45f, p)
                }
            }
            ListKind.NONE -> {}
        }
        p.style = style
        p.strokeWidth = width
    }
}

/** How far one indent level moves a paragraph, in layout units. */
fun indentStep(box: TextBox) = (box.size * UNITS * 1.6f).toInt()

// UpdateLayout makes the live editor re-flow when a margin comes or goes.
private class IndentSpan(margin: Int) : LeadingMarginSpan.Standard(margin), UpdateLayout

/** Puts the indent and list spans on each paragraph. [box] gives the base size. */
fun applyLists(text: Spannable, lists: List<ListKind>, indents: List<Int>, box: TextBox) {
    text.getSpans(0, text.length, LeadingMarginSpan::class.java)
        .filter { it is ListSpan || it is IndentSpan }
        .forEach { text.removeSpan(it) }
    val kinds = fitted(lists, text)
    var start = 0
    for ((i, kind) in kinds.withIndex()) {
        val newline = text.indexOf('\n', start)
        val end = if (newline < 0) text.length else newline + 1
        // Android would give an empty last line's span to the line above instead.
        if (start < end) {
            // The indent goes on first, so the bullet is drawn inside it.
            val level = indents.getOrElse(i) { 0 }
            if (level > 0) text.setSpan(IndentSpan(level * indentStep(box)), start, end, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            if (kind != ListKind.NONE) {
                val own = text.getSpans(start, start + 1, SizeSpan::class.java).lastOrNull()
                    ?.let { it.value.toFloat() / SIZE_STEPS } ?: box.size
                text.setSpan(ListSpan(kind, listNumber(kinds, i, indents), own * UNITS), start, end, Spanned.SPAN_INCLUSIVE_EXCLUSIVE)
            }
        }
        start = end
    }
}

fun styled(box: TextBox) = SpannableStringBuilder(box.text).also {
    applyMarks(it, box.spans)
    applyLists(it, box.lists, box.indents, box)
}

fun textPaint(box: TextBox) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
    textSize = box.size * UNITS
    typeface = Fonts.face(box.font)
    color = box.color
}

/** Paragraph direction from its first strong character, by the Unicode rules. */
fun directionOf(box: TextBox) =
    if (box.rtl) TextDirectionHeuristics.FIRSTSTRONG_RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR

fun alignmentOf(box: TextBox) = when (box.align) {
    Align.START -> Layout.Alignment.ALIGN_NORMAL
    Align.CENTER -> Layout.Alignment.ALIGN_CENTER
    Align.END -> Layout.Alignment.ALIGN_OPPOSITE
}

fun innerWidth(box: TextBox) = maxOf(1, (box.width * UNITS).toInt() - 2 * PAD_X)

/** A text box laid out and ready to paint, in page coordinates. */
/** [pixels] stands in for a picture's screen-sized pixels, for export. */
class TextItem(val box: TextBox, pixels: Bitmap? = null) {
    // Decoded here, off the UI thread when a page loads.
    private val bitmap = box.picture?.let { pixels ?: Pictures.bitmap(it.file) }
    private val text = styled(box)
    private val layout: StaticLayout = StaticLayout.Builder
        .obtain(text, 0, text.length, textPaint(box), innerWidth(box))
        .setTextDirection(directionOf(box))
        .setAlignment(alignmentOf(box))
        .setIncludePad(false)
        .setUseLineSpacingFromFallbacks(true)
        .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
        .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        .build()
    /** The box as it would lie unturned. */
    val frame = RectF(
        box.x, box.y, box.x + box.width,
        box.y + (box.picture?.let { box.width * it.shape } ?: ((layout.height + 2 * PAD_Y) / UNITS)),
    )
    private val turn = Matrix().apply {
        setRotate(Math.toDegrees(box.angle.toDouble()).toFloat(), frame.centerX(), frame.centerY())
    }
    /** Everything the turned box covers. */
    val bounds = RectF(frame).also { if (box.angle != 0f) turn.mapRect(it) }

    /** A page point as it lies on the unturned box. */
    fun unturned(x: Float, y: Float): FloatArray {
        val p = floatArrayOf(x, y)
        if (box.angle != 0f) Matrix().also { turn.invert(it) }.mapPoints(p)
        return p
    }

    /** The turned box's corners, measured from the top left of [bounds]. */
    fun corners(): FloatArray {
        val p = floatArrayOf(
            frame.left, frame.top, frame.right, frame.top, frame.right, frame.bottom, frame.left, frame.bottom,
        )
        turn.mapPoints(p)
        for (i in p.indices) p[i] -= if (i % 2 == 0) bounds.left else bounds.top
        return p
    }

    fun contains(x: Float, y: Float) = unturned(x, y).let { frame.contains(it[0], it[1]) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = box.background }

    /** The paragraph whose tick box is at page position (x, y), if any. */
    /** Where [ranges] of the words are; for a picture, the picture itself. */
    fun found(ranges: List<IntRange>): List<RectF> =
        if (box.picture != null) listOf(RectF(bounds)) else ranges.flatMap { rects(it) }

    fun checkboxAt(x: Float, y: Float): Int? {
        if (box.picture != null) return null
        val (px, py) = unturned(x, y)
        val u = (px - box.x) * UNITS - PAD_X
        val v = (py - box.y) * UNITS - PAD_Y
        if (v < 0 || v >= layout.height) return null
        val line = layout.getLineForVertical(v.toInt())
        val start = layout.getLineStart(line)
        if (start > 0 && box.text[start - 1] != '\n') return null
        val paragraph = box.text.take(start).count { it == '\n' }
        val kind = box.lists.getOrNull(paragraph)
        if (kind != ListKind.CHECK && kind != ListKind.CHECKED) return null
        val margin = box.size * UNITS * 1.6f
        val indent = box.indents.getOrElse(paragraph) { 0 } * indentStep(box)
        val right = layout.getParagraphDirection(line) < 0
        val across = if (right) innerWidth(box) - u else u
        val hit = across >= indent && across < indent + margin
        return if (hit) paragraph else null
    }

    /** Where characters [range] of the text are, in page points, one rectangle a line. */
    fun rects(range: IntRange): List<RectF> {
        val first = layout.getLineForOffset(range.first)
        val last = layout.getLineForOffset(range.last)
        return (first..last).map { line ->
            val path = Path()
            layout.getSelectionPath(
                maxOf(range.first, layout.getLineStart(line)), minOf(range.last + 1, layout.getLineEnd(line)), path,
            )
            val r = RectF().also {
                @Suppress("DEPRECATION")
                path.computeBounds(it, true)
            }
            r.offset(PAD_X.toFloat(), PAD_Y.toFloat())
            RectF(r.left / UNITS, r.top / UNITS, r.right / UNITS, r.bottom / UNITS).apply {
                offset(box.x, box.y)
                if (box.angle != 0f) turn.mapRect(this)
            }
        }
    }

    /** The tile painter and the screen may both draw, and a layout is not thread safe. */
    /** [onBackground] paints what belongs between a box's colour and its words. */
    @Synchronized
    fun draw(canvas: Canvas, onBackground: ((Canvas) -> Unit)? = null) {
        canvas.save()
        canvas.concat(turn)
        // What lies behind or over the box stays where it is on the page.
        val page = onBackground?.let { paint ->
            { c: Canvas ->
                c.save()
                c.concat(Matrix().also { turn.invert(it) })
                paint(c)
                c.restore()
            }
        }
        drawUnturned(canvas, page)
        canvas.restore()
    }

    private fun drawUnturned(canvas: Canvas, onBackground: ((Canvas) -> Unit)?) {
        box.picture?.let {
            drawPicture(canvas, it)
            // Highlighting goes over a picture, as ink does.
            if (onBackground != null) {
                canvas.save()
                canvas.clipRect(frame)
                onBackground(canvas)
                canvas.restore()
            }
            return
        }
        if (box.background != 0) {
            canvas.drawRoundRect(frame, 4f, 4f, fill)
            if (onBackground != null) {
                canvas.save()
                canvas.clipRect(frame)
                onBackground(canvas)
                canvas.restore()
            }
        }
        canvas.save()
        canvas.translate(box.x, box.y)
        canvas.scale(1 / UNITS, 1 / UNITS)
        canvas.translate(PAD_X.toFloat(), PAD_Y.toFloat())
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawPicture(canvas: Canvas, picture: Picture) {
        val pixels = bitmap
        if (pixels == null) {
            // A missing picture is shown as the space it took.
            canvas.drawRect(frame, Paint().apply { color = 0xFFD5DADD.toInt() })
            return
        }
        val source = Rect(
            (picture.left * pixels.width).toInt(), (picture.top * pixels.height).toInt(),
            (picture.right * pixels.width).toInt(), (picture.bottom * pixels.height).toInt(),
        )
        val sideways = picture.turn % 2 == 1
        val w = if (sideways) frame.height() else frame.width()
        val h = if (sideways) frame.width() else frame.height()
        canvas.save()
        canvas.translate(frame.centerX(), frame.centerY())
        canvas.rotate(picture.turn * 90f)
        canvas.drawBitmap(pixels, source, RectF(-w / 2, -h / 2, w / 2, h / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        canvas.restore()
    }
}
