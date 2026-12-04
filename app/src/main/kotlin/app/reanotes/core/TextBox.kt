/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Stored by position: only ever add at the end. */
enum class Font { SANS, NASKH, SERIF, MONO }

enum class Align { START, CENTER, END }

enum class ListKind { NONE, BULLET, NUMBER, CHECK, CHECKED }

/** Stored by position: only ever add at the end. */
enum class Mark {
    BOLD, ITALIC, UNDERLINE, COLOR, SIZE;

    val valued get() = this == COLOR || this == SIZE
}

/** [mark] applies to characters [start] until [end]. [value] is a colour, or a size in [SIZE_STEPS]ths of a point. */
const val SIZE_STEPS = 100
const val MAX_INDENT = 8

data class Span(val start: Int, val end: Int, val mark: Mark, val value: Int = 0)

/**
 * A typed text box in page points. Immutable: every change makes a new box with a
 * new id. A paragraph's direction comes from its own characters by the Unicode
 * rules; forcing it puts a direction mark in the text, so nothing here depends on
 * the language. [rtl] only decides paragraphs that have no letters to go by.
 */
data class TextBox(
    val id: Long,
    val order: Long,
    val x: Float,
    val y: Float,
    val width: Float,
    val text: String,
    val spans: List<Span> = emptyList(),
    /** One per paragraph; missing entries are plain. */
    val lists: List<ListKind> = emptyList(),
    val font: Font = Font.SANS,
    val size: Float = 14f,
    val color: Int = 0xFF17202A.toInt(),
    val background: Int = 0,
    val align: Align = Align.START,
    val rtl: Boolean = false,
    /** A box with a picture shows it instead of words. */
    val picture: Picture? = null,
    /** Clockwise turn in radians about the box's middle. */
    val angle: Float = 0f,
    /** How far in each paragraph sits; missing entries are not indented. */
    val indents: List<Int> = emptyList(),
)

val textOrder: Comparator<TextBox> = compareBy({ it.order }, { it.id })

const val LRM = '‎'
const val RLM = '‏'

fun paragraphs(text: CharSequence) = 1 + text.count { it == '\n' }

/** The direction forced on every paragraph, or null if any is automatic or they differ. */
fun forcedDirection(text: String): Char? = text.split('\n').map { it.firstOrNull() }
    .distinct().singleOrNull()?.takeIf { it == LRM || it == RLM }

/** Forces every paragraph one way with [mark], or back to automatic with null. Spans keep their words. */
fun withDirection(box: TextBox, mark: Char?): TextBox {
    val out = StringBuilder()
    // Where each old position, and the end, has moved to.
    val at = IntArray(box.text.length + 1)
    var start = true
    for ((i, c) in box.text.withIndex()) {
        if (start) mark?.let { out.append(it) }
        at[i] = out.length
        if (!(start && (c == LRM || c == RLM))) out.append(c)
        start = c == '\n'
    }
    if (start) mark?.let { out.append(it) }
    at[box.text.length] = out.length
    return box.copy(text = out.toString(), spans = box.spans.map { it.copy(start = at[it.start], end = at[it.end]) })
}

/** [lists] with exactly one entry per paragraph of [text]. */
fun fitted(lists: List<ListKind>, text: CharSequence) =
    List(paragraphs(text)) { lists.getOrElse(it) { ListKind.NONE } }

/**
 * Keeps list kinds with their paragraphs through an edit in paragraph [at] that
 * took out [removed] line breaks and put in [added]. New paragraphs continue the
 * list they were split from, unticked.
 */
fun editLists(lists: List<ListKind>, at: Int, removed: Int, added: Int) =
    editParagraphs(lists, ListKind.NONE, at, removed, added) { if (it == ListKind.CHECKED) ListKind.CHECK else it }

fun editIndents(indents: List<Int>, at: Int, removed: Int, added: Int) =
    editParagraphs(indents, 0, at, removed, added) { it }

private fun <T> editParagraphs(of: List<T>, blank: T, at: Int, removed: Int, added: Int, next: (T) -> T): List<T> {
    val out = of.toMutableList()
    while (out.size <= at + removed) out += blank
    repeat(removed) { out.removeAt(at + 1) }
    val new = next(out[at])
    repeat(added) { out.add(at + 1, new) }
    return out
}

/** The number to show beside paragraph [index] of a numbered list. */
fun listNumber(lists: List<ListKind>, index: Int, indents: List<Int> = emptyList()): Int {
    val level = indents.getOrElse(index) { 0 }
    var n = 1
    for (i in index - 1 downTo 0) {
        val other = indents.getOrElse(i) { 0 }
        // Sub-points do not break the count of the list around them.
        if (other > level) continue
        if (other < level || lists.getOrNull(i) != ListKind.NUMBER) break
        n++
    }
    return n
}

/** Is every character of [start] until [end] marked? */
fun covered(spans: List<Span>, start: Int, end: Int, mark: Mark): Boolean {
    var reached = start
    for (s in spans.filter { it.mark == mark }.sortedBy { it.start }) {
        if (s.start <= reached) reached = maxOf(reached, s.end)
    }
    return end > start && reached >= end
}

/** Marks or unmarks a range, keeping spans merged and non-overlapping per mark. */
fun mark(spans: List<Span>, start: Int, end: Int, mark: Mark, on: Boolean, value: Int = 0): List<Span> {
    val out = mutableListOf<Span>()
    for (s in spans) {
        if (s.mark != mark || s.end <= start || s.start >= end) out += s
        else {
            if (s.start < start) out += s.copy(end = start)
            if (s.end > end) out += s.copy(start = end)
        }
    }
    if (on) out += Span(start, end, mark, value)
    return merged(out)
}

fun merged(spans: List<Span>): List<Span> {
    val out = mutableListOf<Span>()
    for (s in spans.filter { it.end > it.start }.sortedWith(compareBy({ it.mark }, { it.value }, { it.start }))) {
        val last = out.lastOrNull()
        if (last != null && last.mark == s.mark && last.value == s.value && s.start <= last.end) {
            out[out.lastIndex] = last.copy(end = maxOf(last.end, s.end))
        } else out += s
    }
    return out.sortedWith(compareBy({ it.start }, { it.mark }))
}

private const val GRID = 128f // steps per point, as for ink
private const val DEFLATED = 1
private const val MAX_TEXT_BYTES = 4 shl 20

/** Everything but the id and order, deflated when that is smaller. */
fun encodeText(box: TextBox): ByteArray {
    val plain = ByteArrayOutputStream()
    DataOutputStream(plain).apply {
        for (v in floatArrayOf(box.x, box.y, box.width, box.size)) writeSigned(Math.round(v * GRID).toLong())
        writeByte(box.font.ordinal)
        writeByte(box.align.ordinal)
        writeByte(if (box.rtl) 1 else 0)
        writeInt(box.color)
        writeInt(box.background)
        val text = box.text.toByteArray(Charsets.UTF_8)
        writeVar(text.size.toLong())
        write(text)
        writeVar(box.spans.size.toLong())
        for (s in box.spans) {
            writeVar(s.start.toLong())
            writeVar((s.end - s.start).toLong())
            writeByte(s.mark.ordinal)
            if (s.mark.valued) writeInt(s.value)
        }
        val lists = box.lists.dropLastWhile { it == ListKind.NONE }
        writeVar(lists.size.toLong())
        lists.forEach { writeByte(it.ordinal) }
        // Only pictures, turned and indented boxes carry more, so others are stored exactly as before.
        val indents = box.indents.dropLastWhile { it == 0 }
        val angled = box.angle != 0f || indents.isNotEmpty()
        if (box.picture == null && angled) writeUTF("")
        box.picture?.let {
            writeUTF(it.file)
            writeFloat(it.aspect)
            writeByte(it.turn)
            for (v in floatArrayOf(it.left, it.top, it.right, it.bottom)) writeShort(Math.round(v * 65535))
        }
        if (angled) writeFloat(box.angle)
        if (indents.isNotEmpty()) {
            writeVar(indents.size.toLong())
            indents.forEach { writeByte(it) }
        }
    }
    val raw = plain.toByteArray()
    val packed = deflate(raw)
    return if (packed.size < raw.size) byteArrayOf(DEFLATED.toByte()) + packed else byteArrayOf(0) + raw
}

fun decodeText(id: Long, order: Long, bytes: ByteArray): TextBox {
    val body = bytes.copyOfRange(1, bytes.size)
    val d = DataInputStream((if (bytes[0].toInt() == DEFLATED) inflate(body) else body).inputStream())
    val (x, y, width, size) = List(4) { d.readSigned() / GRID }
    val font = Font.entries[d.readByte().toInt()]
    val align = Align.entries[d.readByte().toInt()]
    val rtl = d.readByte().toInt() != 0
    val color = d.readInt()
    val background = d.readInt()
    val length = d.count()
    val text = String(ByteArray(length).also { d.readFully(it) }, Charsets.UTF_8)
    val spans = List(d.count()) {
        val start = d.readVar().toInt()
        val end = start + d.readVar().toInt()
        val mark = Mark.entries[d.readByte().toInt()]
        if (start < 0 || end > text.length || end < start) throw IOException("bad span")
        Span(start, end, mark, if (mark.valued) d.readInt() else 0)
    }
    val lists = List(d.count()) { ListKind.entries[d.readByte().toInt()] }
    val name = if (d.available() == 0) "" else d.readUTF()
    val picture = if (name.isEmpty()) null else {
        // A name, never a path.
        if (name.any { it == '/' || it == '\\' } || name.startsWith(".")) throw IOException("bad picture name")
        val aspect = d.readFloat()
        val turn = d.readByte().toInt()
        val crop = FloatArray(4) { d.readUnsignedShort() / 65535f }
        Picture(name, aspect, turn, crop[0], crop[1], crop[2], crop[3])
    }
    val angle = if (d.available() >= 4) d.readFloat() else 0f
    val indents = if (d.available() == 0) emptyList() else List(d.count()) { d.readUnsignedByte().coerceAtMost(MAX_INDENT) }
    return TextBox(id, order, x, y, width, text, spans, lists, font, size, color, background, align, rtl, picture, angle, indents)
}

/** A length or count, which can never exceed what is left to read. */
private fun DataInputStream.count(): Int {
    val n = readVar()
    if (n < 0 || n > available()) throw IOException("bad count $n")
    return n.toInt()
}

private fun deflate(raw: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
    deflater.setInput(raw)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
    deflater.end()
    return out.toByteArray()
}

private fun inflate(packed: ByteArray): ByteArray {
    val inflater = Inflater(true)
    inflater.setInput(packed)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (!inflater.finished()) {
        val n = inflater.inflate(buffer)
        if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
        out.write(buffer, 0, n)
        if (out.size() > MAX_TEXT_BYTES) throw IOException("text too large")
    }
    inflater.end()
    return out.toByteArray()
}
