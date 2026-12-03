/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core.pdf

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

class Encrypted : IOException("encrypted PDF")

/** One entry of the PDF's own table of contents. [page] counts from 0, or is -1. */
data class Contents(val title: String, val page: Int, val level: Int)

/**
 * A PDF: enough to find its pages, text and contents and to copy them into a new
 * file. A file on disk is mapped, not loaded, so its size does not count against
 * the app's memory, and streams are copied out only while they are in use.
 */
class PdfFile(private val bytes: ByteBuffer) {
    constructor(bytes: ByteArray) : this(ByteBuffer.wrap(bytes))

    private val size = bytes.limit()

    /** Where an object is: at an offset, or [index]th in an object stream. */
    private class At(val offset: Int, val stream: Int = 0, val index: Int = 0)

    private val where = HashMap<Int, At>()
    private val cache = HashMap<Int, Any?>()
    private val streams = HashMap<Int, Pair<ByteArray, IntArray>>()
    private var recovered = false

    val trailer: Dict

    init {
        trailer = runCatching { readTables() }.getOrNull()?.takeIf { it["Root"] != null } ?: recover()
        if (trailer["Encrypt"] != null) throw Encrypted()
    }

    val catalog: Dict get() = dict(trailer["Root"]) ?: throw IOException("PDF has no catalog")

    /** The page objects in order. */
    val pages: List<Ref> by lazy {
        val out = ArrayList<Ref>()
        val seen = HashSet<Int>()
        fun walk(node: Any?) {
            val ref = node as? Ref ?: return
            if (!seen.add(ref.num)) return
            val d = dict(ref) ?: return
            val kids = resolve(d["Kids"]) as? List<*>
            if (kids != null) kids.forEach { walk(it) } else out += ref
        }
        walk(catalog["Pages"])
        out
    }

    /** A page's dictionary with what it inherits from the nodes above it. */
    fun page(index: Int): Dict {
        val page = dict(pages[index]) ?: throw IOException("missing page")
        val out = LinkedHashMap(page)
        var parent = dict(page["Parent"])
        var depth = 0
        while (parent != null && depth++ < 60) {
            for (key in INHERITED) if (out[key] == null && parent[key] != null) out[key] = parent[key]
            parent = dict(parent["Parent"])
        }
        return out
    }

    fun resolve(value: Any?): Any? {
        var v = value
        var hops = 0
        while (v is Ref && hops++ < 20) v = get(v.num)
        return if (v is Ref) null else v
    }

    @Suppress("UNCHECKED_CAST")
    fun dict(value: Any?): Dict? = when (val v = resolve(value)) {
        is Stream -> v.dict
        is Map<*, *> -> v as Dict
        else -> null
    }

    fun numbers(value: Any?): List<Double>? =
        (resolve(value) as? List<*>)?.map { (resolve(it) as? Number)?.toDouble() ?: return null }

    fun get(num: Int): Any? {
        if (cache.containsKey(num)) return cache[num]
        val at = where[num] ?: return null
        cache[num] = null // a loop back to here reads as null
        val value = try {
            if (at.stream != 0) fromStream(at.stream, at.index) else objectAt(at.offset, num)
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        // A stream's bytes are let go again; everything else is worth keeping.
        if (value is Stream) cache.remove(num) else cache[num] = value
        return value
    }

    private fun objectAt(offset: Int, num: Int): Any? {
        val p = Parser(bytes, offset)
        if (p.word().toIntOrNull() != num) throw IOException("object $num is not where listed")
        p.word()
        if (p.word() != "obj") throw IOException("bad object $num")
        val value = p.value()
        val back = p.at
        if (value is Map<*, *> && p.word() == "stream") {
            var start = p.at
            if (start < size && bytes.get(start) == '\r'.code.toByte()) start++
            if (start < size && bytes.get(start) == '\n'.code.toByte()) start++
            @Suppress("UNCHECKED_CAST")
            val dict = value as Dict
            val length = (resolve(dict["Length"]) as? Number)?.toInt()
            val end = if (length != null && length >= 0 && start + length <= size && endsAt(start + length)) {
                start + length
            } else {
                var e = indexOf(END, start)
                if (e < 0) throw IOException("unterminated stream")
                if (e > start && bytes.get(e - 1) == '\n'.code.toByte()) e--
                if (e > start && bytes.get(e - 1) == '\r'.code.toByte()) e--
                e
            }
            return Stream(dict, bytes.bytes(start, end - start))
        }
        p.at = back
        return value
    }

    private fun endsAt(position: Int): Boolean {
        var i = position
        while (i < size && isSpace(bytes.get(i).toInt())) i++
        return matches(END, i)
    }

    private fun fromStream(number: Int, index: Int): Any? {
        val (data, offsets) = streams.getOrPut(number) {
            val stream = get(number) as? Stream ?: throw IOException("missing object stream")
            val data = decode(stream)
            val count = (stream.dict["N"] as Number).toInt()
            val first = (stream.dict["First"] as Number).toInt()
            val p = Parser(data)
            data to IntArray(count) {
                p.word()
                first + p.word().toInt()
            }
        }
        return Parser(data, offsets[index]).value()
    }

    /** Undoes the filters used by tables, page drawing and font maps. Pictures are left alone. */
    fun decode(stream: Stream): ByteArray {
        val filter = resolve(stream.dict["Filter"])
        val filters = if (filter is List<*>) filter.map { resolve(it) } else listOfNotNull(filter)
        val parms = resolve(stream.dict["DecodeParms"])
        var data = stream.data
        filters.forEachIndexed { i, name ->
            data = when (name) {
                Name("FlateDecode") -> predicted(inflate(data), dict(if (parms is List<*>) parms.getOrNull(i) else parms))
                Name("ASCII85Decode") -> ascii85(data)
                Name("ASCIIHexDecode") -> asciiHex(data)
                else -> throw IOException("unsupported filter $name")
            }
        }
        return data
    }

    private fun predicted(data: ByteArray, parms: Dict?): ByteArray {
        val predictor = (parms?.get("Predictor") as? Number)?.toInt() ?: 1
        if (predictor < 10) {
            if (predictor != 1) throw IOException("unsupported predictor $predictor")
            return data
        }
        val columns = (parms?.get("Columns") as? Number)?.toInt() ?: 1
        return unpredict(data, columns)
    }

    /** PNG's row filters, one byte a sample, as used by cross-reference streams. */
    private fun unpredict(data: ByteArray, columns: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var previous = ByteArray(columns)
        var at = 0
        while (at + columns < data.size) {
            val type = data[at].toInt()
            val row = data.copyOfRange(at + 1, at + 1 + columns)
            for (i in 0 until columns) {
                val a = if (i > 0) row[i - 1].toInt() and 0xFF else 0
                val b = previous[i].toInt() and 0xFF
                val c = if (i > 0) previous[i - 1].toInt() and 0xFF else 0
                val add = when (type) {
                    1 -> a
                    2 -> b
                    3 -> (a + b) / 2
                    4 -> {
                        val p = a + b - c
                        val pa = Math.abs(p - a)
                        val pb = Math.abs(p - b)
                        val pc = Math.abs(p - c)
                        if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    }
                    else -> 0
                }
                row[i] = (row[i] + add).toByte()
            }
            out.write(row)
            previous = row
            at += columns + 1
        }
        return out.toByteArray()
    }

    /** Follows the cross-reference tables from the newest back, newest entries winning. */
    private fun readTables(): Dict {
        val start = lastIndexOf("startxref".toByteArray())
        if (start < 0) throw IOException("no startxref")
        var offset: Int? = Parser(bytes, start + 9).word().toInt()
        val trailer = LinkedHashMap<String, Any?>()
        val seen = HashSet<Int>()
        while (offset != null && seen.add(offset)) {
            val p = Parser(bytes, offset)
            p.skipSpace()
            val here: Dict
            if (matches("xref".toByteArray(), p.at)) {
                p.word()
                while (true) {
                    val first = p.word()
                    if (first == "trailer") break
                    var num = first.toInt()
                    repeat(p.word().toInt()) {
                        val at = p.word().toLong()
                        p.word()
                        if (p.word() == "n" && at > 0) where.putIfAbsent(num, At(at.toInt()))
                        num++
                    }
                }
                @Suppress("UNCHECKED_CAST")
                here = p.value() as Dict
                // A hybrid file lists compressed objects in a second table.
                (here["XRefStm"] as? Number)?.let { readStreamTable(it.toInt()) }
            } else {
                here = readStreamTable(offset)
            }
            here.forEach { (k, v) -> trailer.putIfAbsent(k, v) }
            offset = (here["Prev"] as? Number)?.toInt()
        }
        return trailer
    }

    private fun readStreamTable(offset: Int): Dict {
        val number = Parser(bytes, offset).word().toInt()
        val stream = objectAt(offset, number) as? Stream ?: throw IOException("bad cross-reference")
        val data = decode(stream)
        val widths = (stream.dict["W"] as List<*>).map { (it as Number).toInt() }
        val size = (stream.dict["Size"] as Number).toInt()
        val ranges = (stream.dict["Index"] as? List<*>)?.map { (it as Number).toInt() } ?: listOf(0, size)
        var at = 0
        fun field(width: Int, missing: Long): Long {
            if (width == 0) return missing
            var v = 0L
            repeat(width) { v = v shl 8 or (data[at++].toLong() and 0xFF) }
            return v
        }
        for (r in ranges.indices step 2) {
            for (num in ranges[r] until ranges[r] + ranges[r + 1]) {
                if (at >= data.size) return stream.dict
                val type = field(widths[0], 1)
                val a = field(widths[1], 0)
                val b = field(widths[2], 0)
                if (type == 1L && a > 0) where.putIfAbsent(num, At(a.toInt()))
                if (type == 2L) where.putIfAbsent(num, At(0, a.toInt(), b.toInt()))
            }
        }
        return stream.dict
    }

    /** For damaged files: finds every object by reading the whole file. */
    private fun recover(): Dict {
        recovered = true
        where.clear()
        cache.clear()
        // The file seen as characters, without a copy of it.
        val text = object : CharSequence {
            override val length get() = size
            override fun get(index: Int) = (bytes.get(index).toInt() and 0xFF).toChar()
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                String(bytes.bytes(startIndex, endIndex - startIndex), Charsets.ISO_8859_1)
        }
        for (m in Regex("(?<![0-9])([0-9]{1,9})[ \\r\\n\\t]+([0-9]{1,5})[ \\r\\n\\t]+obj(?![a-z])").findAll(text)) {
            // Later definitions replace earlier ones.
            where[m.groupValues[1].toInt()] = At(m.range.first)
        }
        val trailer = LinkedHashMap<String, Any?>()
        for (m in Regex("trailer").findAll(text)) {
            val d = runCatching { Parser(bytes, m.range.last + 1).value() }.getOrNull() as? Map<*, *> ?: continue
            d.forEach { (k, v) -> trailer[k as String] = v }
        }
        // Objects held in object streams, and the root, if there was no usable trailer.
        for (num in where.keys.toList()) {
            val stream = get(num) as? Stream ?: continue
            when (stream.dict["Type"]) {
                Name("ObjStm") -> runCatching {
                    val data = decode(stream)
                    val p = Parser(data)
                    repeat((stream.dict["N"] as Number).toInt()) { i ->
                        val inside = p.word().toInt()
                        p.word()
                        where.putIfAbsent(inside, At(0, num, i))
                    }
                }
                Name("XRef") -> stream.dict.forEach { (k, v) -> trailer.putIfAbsent(k, v) }
            }
        }
        cache.clear()
        if (trailer["Root"] == null) {
            val root = where.keys.firstOrNull { (get(it) as? Map<*, *>)?.get("Type") == Name("Catalog") }
                ?: throw IOException("not a PDF")
            trailer["Root"] = Ref(root)
        }
        return trailer
    }

    private fun matches(wanted: ByteArray, at: Int) =
        at >= 0 && at + wanted.size <= size && wanted.indices.all { bytes.get(at + it) == wanted[it] }

    private fun indexOf(wanted: ByteArray, from: Int): Int {
        for (i in from..size - wanted.size) if (matches(wanted, i)) return i
        return -1
    }

    private fun lastIndexOf(wanted: ByteArray): Int {
        for (i in size - wanted.size downTo 0) if (matches(wanted, i)) return i
        return -1
    }

    // The PDF's table of contents.

    fun contents(): List<Contents> {
        val out = ArrayList<Contents>()
        val index = HashMap<Int, Int>()
        pages.forEachIndexed { i, ref -> index[ref.num] = i }
        val seen = HashSet<Int>()
        fun walk(first: Any?, level: Int) {
            var node = first
            while (node is Ref && seen.add(node.num) && out.size < MAX_CONTENTS) {
                val item = dict(node) ?: return
                val title = (resolve(item["Title"]) as? Str)?.text()?.trim().orEmpty()
                val target = destination(item["Dest"] ?: dict(item["A"])?.takeIf { it["S"] == Name("GoTo") }?.get("D"))
                val page = (target?.firstOrNull() as? Ref)?.let { index[it.num] } ?: -1
                if (title.isNotEmpty()) out += Contents(title, page, level)
                if (level < 8) walk(item["First"], level + 1)
                node = item["Next"]
            }
        }
        walk(dict(catalog["Outlines"])?.get("First"), 0)
        return out
    }

    /** A destination array, following a name to it if need be. */
    fun destination(value: Any?): List<*>? {
        var v = resolve(value)
        if (v is Name) v = resolve(dict(catalog["Dests"])?.get(v.value))
        if (v is Str) v = resolve(namedDestination(dict(dict(catalog["Names"])?.get("Dests")), v, 0))
        if (v is Map<*, *>) v = resolve(v["D"])
        return v as? List<*>
    }

    private fun namedDestination(node: Dict?, key: Str, depth: Int): Any? {
        if (node == null || depth > 30) return null
        (resolve(node["Names"]) as? List<*>)?.let { names ->
            for (i in 0 until names.size - 1 step 2) {
                if ((resolve(names[i]) as? Str)?.bytes?.contentEquals(key.bytes) == true) return names[i + 1]
            }
        }
        for (kid in resolve(node["Kids"]) as? List<*> ?: return null) {
            namedDestination(dict(kid), key, depth + 1)?.let { return it }
        }
        return null
    }

    companion object {
        /** Maps [file]; it must not be changed while the result is in use. */
        fun open(file: File) = PdfFile(
            RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) },
        )

        private val END = "endstream".toByteArray()
        private val INHERITED = listOf("Resources", "MediaBox", "CropBox", "Rotate")
        private const val MAX_CONTENTS = 5000
    }
}
