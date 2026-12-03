/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core.pdf

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/*
 * Writes a new PDF from pages of other PDFs, adding marks as standard
 * annotations and bookmarks as the document outline. A source page's own
 * streams are copied byte for byte, so its text stays text.
 *
 * Annot positions are given as the app sees a page: points from the top left of
 * the page as displayed, after cropping and rotation.
 */

sealed class Annot {
    /** Freehand ink: [outline] is the exact filled shape, [path] the centre line. */
    class Ink(
        val outline: List<FloatArray>,
        val path: FloatArray,
        val width: Float,
        val color: Int,
        val highlighter: Boolean,
    ) : Annot()

    enum class TextKind(val subtype: String) { HIGHLIGHT("Highlight"), UNDERLINE("Underline"), STRIKE_OUT("StrikeOut") }

    /** A mark on the page's text; [rects] holds left, top, right, bottom for each line. */
    class Text(val kind: TextKind, val rects: FloatArray, val color: Int) : Annot()

    /**
     * A typed box, whose look is page [page] of [look], covering
     * ([left], [top]) to ([right], [bottom]).
     */
    class Box(
        val look: PdfFile, val page: Int, val left: Float, val top: Float, val right: Float, val bottom: Float,
        val contents: String,
    ) : Annot()
}

class OutPage(val source: PdfFile, val index: Int, val marks: List<Annot>, val bookmark: String?)

class PdfWriter(private val out: OutputStream, private val bookmarks: String = "Bookmarks") {
    private var written = 0
    private val offsets = ArrayList<Int>()
    /** Where each source object went. */
    private val copied = HashMap<PdfFile, HashMap<Int, Ref>>()
    private val queue = ArrayDeque<Triple<PdfFile, Int, Ref>>()

    private fun reserve(): Ref {
        offsets += 0
        return Ref(offsets.size)
    }

    private fun emit(text: String) = emit(text.toByteArray(Charsets.ISO_8859_1))

    private fun emit(bytes: ByteArray) {
        out.write(bytes)
        written += bytes.size
    }

    private fun put(ref: Ref, value: Any?) {
        offsets[ref.num - 1] = written
        emit("${ref.num} 0 obj\n")
        if (value is Stream) {
            val buffer = ByteArrayOutputStream()
            serialise(value.dict + ("Length" to value.data.size), buffer)
            emit(buffer.toByteArray())
            emit("\nstream\n")
            emit(value.data)
            emit("\nendstream")
        } else {
            val buffer = ByteArrayOutputStream()
            serialise(value, buffer)
            emit(buffer.toByteArray())
        }
        emit("\nendobj\n")
    }

    private fun add(value: Any?): Ref = reserve().also { put(it, value) }

    private fun compressed(dict: Dict, content: String): Stream {
        val buffer = ByteArrayOutputStream()
        DeflaterOutputStream(buffer, Deflater(Deflater.BEST_COMPRESSION)).use {
            it.write(content.toByteArray(Charsets.ISO_8859_1))
        }
        return Stream(dict + ("Filter" to Name("FlateDecode")), buffer.toByteArray())
    }

    /** Rewrites references in [value] to those of the new file, queueing what they point to. */
    private fun moved(source: PdfFile, value: Any?, depth: Int = 0): Any? = when {
        depth > 60 -> null
        value is Ref -> {
            val map = copied.getOrPut(source) { HashMap() }
            map[value.num] ?: run {
                val target = source.resolve(value)
                val type = ((target as? Map<*, *>)?.get("Type") as? Name)?.value
                // Pages left out, and the old page tree, are not dragged along.
                if (target == null || type == "Page" || type == "Pages") null
                else reserve().also {
                    map[value.num] = it
                    queue.add(Triple(source, value.num, it))
                }
            }
        }
        value is List<*> -> value.map { moved(source, it, depth + 1) }
        value is Map<*, *> -> value.entries.associate { (k, v) -> k as String to moved(source, v, depth + 1) }
        value is Stream -> {
            @Suppress("UNCHECKED_CAST")
            Stream(moved(source, value.dict - "Length", depth + 1) as Dict, value.data)
        }
        else -> value
    }

    private fun drain() {
        while (queue.isNotEmpty()) {
            val (source, num, ref) = queue.removeFirst()
            var value = source.get(num)
            if (value is Stream && value.dict["Subtype"] == Name("Image")) value = picture?.invoke(value) ?: value
            put(ref, moved(source, value))
        }
    }

    /** Draw annotations into the pages rather than keeping them as annotations. */
    private var flatten = false

    /**
     * A copy for display, for engines that do not draw annotations: each visible
     * one becomes part of its page. False, writing nothing, if there are none.
     */
    fun writeForDisplay(source: PdfFile): Boolean {
        val needed = source.pages.indices.any { i ->
            (source.resolve(source.page(i)["Annots"]) as? List<*>)?.any { appearance(source, source.dict(it)) != null } == true
        }
        if (!needed) return false
        flatten = true
        write(source.pages.indices.map { OutPage(source, it, emptyList(), null) })
        return true
    }

    /** The stream that draws an annotation, if it is one that is seen. */
    private fun appearance(source: PdfFile, annotation: Dict?): Any? {
        if (annotation == null) return null
        val subtype = (annotation["Subtype"] as? Name)?.value
        if (subtype == "Link" || subtype == "Popup") return null
        // Hidden, or not to be shown on screen.
        val flags = (source.resolve(annotation["F"]) as? Number)?.toInt() ?: 0
        if (flags and (2 or 32) != 0) return null
        var normal = source.dict(annotation["AP"])?.get("N") ?: return null
        val target = source.resolve(normal)
        if (target is Map<*, *>) {
            normal = target[(annotation["AS"] as? Name)?.value] ?: return null
        }
        return normal.takeIf { source.resolve(it) is Stream }
    }

    /** Moves the visible annotations of a page into its content. */
    private fun draw(source: PdfFile, old: Dict, page: MutableMap<String, Any?>) {
        val annotations = source.resolve(old["Annots"]) as? List<*> ?: return
        val forms = LinkedHashMap<String, Any?>()
        val content = StringBuilder("Q\n")
        for (entry in annotations) {
            val annotation = source.dict(entry) ?: continue
            val normal = appearance(source, annotation) ?: continue
            val stream = source.resolve(normal) as Stream
            val rect = source.numbers(annotation["Rect"])?.takeIf { it.size == 4 } ?: continue
            val box = source.numbers(stream.dict["BBox"])?.takeIf { it.size == 4 } ?: continue
            val m = source.numbers(stream.dict["Matrix"])?.takeIf { it.size == 6 } ?: listOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
            // The appearance's box, as its matrix leaves it, is fitted to the annotation's.
            val xs = ArrayList<Double>()
            val ys = ArrayList<Double>()
            for (x in listOf(box[0], box[2])) for (y in listOf(box[1], box[3])) {
                xs += m[0] * x + m[2] * y + m[4]
                ys += m[1] * x + m[3] * y + m[5]
            }
            val width = xs.maxOrNull()!! - xs.minOrNull()!!
            val height = ys.maxOrNull()!! - ys.minOrNull()!!
            if (width <= 0 || height <= 0) continue
            val sx = Math.abs(rect[2] - rect[0]) / width
            val sy = Math.abs(rect[3] - rect[1]) / height
            val dx = minOf(rect[0], rect[2]) - xs.minOrNull()!! * sx
            val dy = minOf(rect[1], rect[3]) - ys.minOrNull()!! * sy
            val name = "ReaA${forms.size}"
            @Suppress("UNCHECKED_CAST")
            val copy = moved(source, Stream(stream.dict + ("Subtype" to Name("Form")), stream.data))
            forms[name] = add(copy)
            content.append("q ${num(sx)} 0 0 ${num(sy)} ${num(dx)} ${num(dy)} cm /$name Do Q\n")
        }
        if (forms.isEmpty()) return
        val resources = LinkedHashMap(source.dict(old["Resources"]) ?: emptyMap())
        val xobjects = LinkedHashMap(source.dict(resources["XObject"]) ?: emptyMap())
        resources.remove("XObject")
        @Suppress("UNCHECKED_CAST")
        val kept = LinkedHashMap(moved(source, resources) as Map<String, Any?>)
        @Suppress("UNCHECKED_CAST")
        kept["XObject"] = (moved(source, xobjects) as Map<String, Any?>) + forms
        page["Resources"] = kept
        val contents = page["Contents"]
        val original = if (contents is Ref && source.resolve(old["Contents"]) is List<*>) {
            @Suppress("UNCHECKED_CAST")
            moved(source, source.resolve(old["Contents"])) as List<Any?>
        } else if (contents is List<*>) contents else listOfNotNull(contents)
        // The page's own drawing is fenced off, so that its state does not leak into ours.
        page["Contents"] = listOf(add(Stream(emptyMap(), "q\n".toByteArray()))) + original +
            add(compressed(emptyMap(), content.toString()))
    }

    /** Changes a picture as it is copied, or null to leave it. */
    private var picture: ((Stream) -> Stream?)? = null

    /** A copy of every page of [source], with pictures passed through [change]. */
    fun writeCopy(source: PdfFile, change: (Stream) -> Stream?) {
        picture = change
        write(source.pages.indices.map { OutPage(source, it, emptyList(), null) })
    }

    /**
     * A one page file holding a picture of [columns] by [rows] pixels filling it.
     * [row] gives a row's red, green and blue bytes.
     */
    fun writePicture(width: Float, height: Float, columns: Int, rows: Int, row: (Int, ByteArray) -> Unit) {
        val data = ByteArrayOutputStream()
        val line = ByteArray(columns * 3)
        DeflaterOutputStream(data).use { out ->
            for (y in 0 until rows) {
                row(y, line)
                out.write(line)
            }
        }
        picturePage(width, height, columns, rows, "FlateDecode", data.toByteArray())
    }

    /** The same for a three-colour JPEG, which goes in as it is. */
    fun writeJpeg(width: Float, height: Float, columns: Int, rows: Int, jpeg: ByteArray, clip: FloatArray? = null) =
        picturePage(width, height, columns, rows, "DCTDecode", jpeg, clip)

    /** [clip] is x,y pairs from the top left; only inside it is the picture seen. */
    private fun picturePage(
        width: Float, height: Float, columns: Int, rows: Int, filter: String, data: ByteArray, clip: FloatArray? = null,
    ) {
        emit("%PDF-1.7\n")
        val catalog = reserve()
        val tree = reserve()
        val picture = add(
            Stream(
                mapOf(
                    "Type" to Name("XObject"), "Subtype" to Name("Image"), "Width" to columns, "Height" to rows,
                    "ColorSpace" to Name("DeviceRGB"), "BitsPerComponent" to 8, "Filter" to Name(filter),
                ),
                data,
            ),
        )
        val w = num(width.toDouble())
        val h = num(height.toDouble())
        val path = if (clip == null) "" else (clip.indices step 2).joinToString("") {
            "${num(clip[it].toDouble())} ${num((height - clip[it + 1]).toDouble())} ${if (it == 0) "m" else "l"} "
        } + "h W n "
        val content = add(compressed(emptyMap(), "q $path$w 0 0 $h 0 0 cm /P Do Q\n"))
        val page = add(
            mapOf(
                "Type" to Name("Page"), "Parent" to tree, "MediaBox" to listOf(0, 0, width.toDouble(), height.toDouble()),
                "Resources" to mapOf("XObject" to mapOf("P" to picture)), "Contents" to content,
            ),
        )
        put(tree, mapOf("Type" to Name("Pages"), "Count" to 1, "Kids" to listOf(page)))
        put(catalog, mapOf("Type" to Name("Catalog"), "Pages" to tree))
        finish(catalog)
    }

    fun write(pages: List<OutPage>) {
        require(pages.isNotEmpty())
        emit("%PDF-1.7\n%âãÏÓ\n")
        val catalog = reserve()
        val tree = reserve()
        // Numbered first, so that links between kept pages still arrive.
        val refs = pages.map { reserve() }
        pages.forEachIndexed { i, p ->
            copied.getOrPut(p.source) { HashMap() }.putIfAbsent(p.source.pages[p.index].num, refs[i])
        }
        pages.forEachIndexed { i, p -> page(p, refs[i], tree) }
        put(tree, mapOf("Type" to Name("Pages"), "Count" to pages.size, "Kids" to refs))

        val root = LinkedHashMap<String, Any?>()
        root["Type"] = Name("Catalog")
        root["Pages"] = tree
        // What links, forms and layers rely on, from the first PDF that has it.
        for (key in listOf("Names", "Dests", "AcroForm", "OCProperties", "Lang")) {
            val source = pages.map { it.source }.firstOrNull { it.catalog[key] != null } ?: continue
            root[key] = moved(source, source.catalog[key])
        }
        outline(pages, refs)?.let {
            root["Outlines"] = it
            root["PageMode"] = Name("UseOutlines")
        }
        drain()
        put(catalog, root)
        finish(catalog)
    }

    private fun page(p: OutPage, ref: Ref, tree: Ref) {
        val old = p.source.page(p.index)
        val dict = LinkedHashMap<String, Any?>()
        for ((key, value) in old) {
            if (key == "Parent" || key == "Annots" || key == "StructParents" || key == "B") continue
            dict[key] = moved(p.source, value)
        }
        dict["Type"] = Name("Page")
        dict["Parent"] = tree

        if (flatten) draw(p.source, old, dict)
        val annotations = ArrayList<Any?>()
        (p.source.resolve(old["Annots"]) as? List<*>)?.forEach { annotation ->
            val d = p.source.dict(annotation) ?: return@forEach
            if (flatten && appearance(p.source, d) != null) return@forEach
            // "P" points back at the old page; give it the new one.
            val kept = LinkedHashMap<String, Any?>()
            d.forEach { (k, v) -> if (k != "P") kept[k] = moved(p.source, v) }
            kept["P"] = ref
            if (annotation is Ref) {
                val map = copied.getOrPut(p.source) { HashMap() }
                val to = map[annotation.num]
                if (to != null) annotations += to else {
                    val new = reserve()
                    map[annotation.num] = new
                    put(new, kept)
                    annotations += new
                }
            } else annotations += add(kept)
        }
        val place = Placement(p.source, old)
        p.marks.forEach { annotations += mark(it, place, ref) }
        if (annotations.isNotEmpty()) dict["Annots"] = annotations
        put(ref, dict)
        drain()
    }

    /** Turns displayed page positions into the page's own coordinates. */
    private class Placement(source: PdfFile, page: Dict) {
        private val a: Double
        private val b: Double
        private val c: Double
        private val d: Double
        private val e: Double
        private val f: Double

        init {
            fun box(key: String) = source.numbers(page[key])?.takeIf { it.size == 4 }?.let {
                doubleArrayOf(minOf(it[0], it[2]), minOf(it[1], it[3]), maxOf(it[0], it[2]), maxOf(it[1], it[3]))
            }
            val media = box("MediaBox") ?: doubleArrayOf(0.0, 0.0, 612.0, 792.0)
            val crop = box("CropBox")?.let {
                doubleArrayOf(
                    maxOf(it[0], media[0]), maxOf(it[1], media[1]), minOf(it[2], media[2]), minOf(it[3], media[3]),
                )
            } ?: media
            val (x0, y0, x1, y1) = crop.toList()
            val turn = Math.floorMod((source.resolve(page["Rotate"]) as? Number)?.toInt() ?: 0, 360)
            val m = when (turn) {
                90 -> doubleArrayOf(0.0, 1.0, 1.0, 0.0, x0, y0)
                180 -> doubleArrayOf(-1.0, 0.0, 0.0, 1.0, x1, y0)
                270 -> doubleArrayOf(0.0, -1.0, -1.0, 0.0, x1, y1)
                else -> doubleArrayOf(1.0, 0.0, 0.0, -1.0, x0, y1)
            }
            a = m[0]; b = m[1]; c = m[2]; d = m[3]; e = m[4]; f = m[5]
        }

        fun x(u: Float, v: Float) = a * u + c * v + e
        fun y(u: Float, v: Float) = b * u + d * v + f

        /** The upright rectangle in page coordinates around a displayed one. */
        fun rect(left: Float, top: Float, right: Float, bottom: Float): List<Double> {
            val x1 = x(left, top)
            val x2 = x(right, bottom)
            val y1 = y(left, top)
            val y2 = y(right, bottom)
            return listOf(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
        }

        /** The matrix drawing a box of height [height], top left at (left, top), upright on screen. */
        fun upright(left: Float, top: Float, height: Float) = listOf(
            a, b, -c, -d, x(left, top + height), y(left, top + height),
        )
    }

    private fun rgb(color: Int) = listOf(16, 8, 0).map { ((color shr it) and 0xFF) / 255.0 }

    private fun alpha(color: Int) = (color ushr 24) / 255.0

    private fun fill(color: Int) = rgb(color).joinToString(" ") { num(it) } + " rg\n"

    private fun form(box: List<Double>, content: String, alpha: Double, multiply: Boolean): Ref {
        val state = LinkedHashMap<String, Any?>()
        state["ca"] = alpha
        if (multiply) state["BM"] = Name("Multiply")
        return add(
            compressed(
                mapOf(
                    "Type" to Name("XObject"), "Subtype" to Name("Form"), "BBox" to box,
                    "Resources" to mapOf("ExtGState" to mapOf("A" to state)),
                ),
                "/A gs\n$content",
            ),
        )
    }

    private fun mark(mark: Annot, place: Placement, page: Ref): Ref {
        // Flag 4: printed with the page.
        val base = linkedMapOf<String, Any?>("Type" to Name("Annot"), "F" to 4, "P" to page)
        when (mark) {
            is Annot.Ink -> {
                val content = StringBuilder(fill(mark.color))
                var left = Float.MAX_VALUE
                var top = Float.MAX_VALUE
                var right = -Float.MAX_VALUE
                var bottom = -Float.MAX_VALUE
                for (ring in mark.outline) {
                    for (i in ring.indices step 2) {
                        val u = ring[i]
                        val v = ring[i + 1]
                        left = minOf(left, u); right = maxOf(right, u)
                        top = minOf(top, v); bottom = maxOf(bottom, v)
                        content.append(num(place.x(u, v))).append(' ').append(num(place.y(u, v)))
                            .append(if (i == 0) " m\n" else " l\n")
                    }
                    content.append("h\n")
                }
                content.append("f\n")
                if (left > right) {
                    left = 0f; top = 0f; right = 0f; bottom = 0f
                }
                val box = place.rect(left - 1, top - 1, right + 1, bottom + 1)
                val line = ArrayList<Double>()
                for (i in mark.path.indices step 2) {
                    line += place.x(mark.path[i], mark.path[i + 1])
                    line += place.y(mark.path[i], mark.path[i + 1])
                }
                base["Subtype"] = Name("Ink")
                base["Rect"] = box
                base["InkList"] = listOf(line)
                base["BS"] = mapOf("W" to mark.width)
                base["C"] = rgb(mark.color)
                base["CA"] = alpha(mark.color)
                base["AP"] = mapOf("N" to form(box, content.toString(), alpha(mark.color), mark.highlighter))
            }
            is Annot.Text -> {
                val quads = ArrayList<Double>()
                val content = StringBuilder(fill(mark.color))
                var box: List<Double>? = null
                for (i in mark.rects.indices step 4) {
                    val l = mark.rects[i]
                    val t = mark.rects[i + 1]
                    val r = mark.rects[i + 2]
                    val b = mark.rects[i + 3]
                    // Upper left, upper right, lower left, lower right, as readers expect.
                    for ((u, v) in listOf(l to t, r to t, l to b, r to b)) {
                        quads += place.x(u, v)
                        quads += place.y(u, v)
                    }
                    val rule = maxOf(0.8f, (b - t) * 0.07f)
                    val (from, to) = when (mark.kind) {
                        Annot.TextKind.UNDERLINE -> b - rule to b
                        Annot.TextKind.STRIKE_OUT -> (t + b - rule) / 2 to (t + b + rule) / 2
                        Annot.TextKind.HIGHLIGHT -> t to b
                    }
                    val drawn = place.rect(l, from, r, to)
                    content.append("${num(drawn[0])} ${num(drawn[1])} ${num(drawn[2] - drawn[0])} ${num(drawn[3] - drawn[1])} re f\n")
                    val whole = place.rect(l, t, r, b)
                    box = box?.let {
                        listOf(minOf(it[0], whole[0]), minOf(it[1], whole[1]), maxOf(it[2], whole[2]), maxOf(it[3], whole[3]))
                    } ?: whole
                }
                val area = box ?: listOf(0.0, 0.0, 0.0, 0.0)
                base["Subtype"] = Name(mark.kind.subtype)
                base["Rect"] = area
                base["QuadPoints"] = quads
                base["C"] = rgb(mark.color)
                base["CA"] = alpha(mark.color)
                base["AP"] = mapOf(
                    "N" to form(area, content.toString(), alpha(mark.color), mark.kind == Annot.TextKind.HIGHLIGHT),
                )
            }
            is Annot.Box -> {
                val area = place.rect(mark.left, mark.top, mark.right, mark.bottom)
                base["Subtype"] = Name("FreeText")
                base["Rect"] = area
                base["Contents"] = Str.of(mark.contents)
                base["DA"] = Str("/Helv 12 Tf 0 g".toByteArray())
                base["BS"] = mapOf("W" to 0)
                base["AP"] = mapOf("N" to look(mark, place, area))
            }
        }
        return add(base)
    }

    /** Wraps a page of [Annot.Box.look] as the appearance of an annotation. */
    private fun look(mark: Annot.Box, place: Placement, area: List<Double>): Ref {
        val source = mark.look
        val page = source.page(mark.page)
        val contents = source.resolve(page["Contents"])
        val streams = if (contents is List<*>) contents.map { source.resolve(it) } else listOf(contents)
        val media = source.numbers(page["MediaBox"]) ?: listOf(0.0, 0.0, 1.0, 1.0)
        val inner = add(
            run {
                val dict = linkedMapOf<String, Any?>(
                    "Type" to Name("XObject"), "Subtype" to Name("Form"), "BBox" to media,
                    "Resources" to moved(source, page["Resources"] ?: emptyMap<String, Any?>()),
                )
                val one = streams.singleOrNull() as? Stream
                if (one != null) {
                    one.dict["Filter"]?.let { dict["Filter"] = moved(source, it) }
                    one.dict["DecodeParms"]?.let { dict["DecodeParms"] = moved(source, it) }
                    Stream(dict, one.data)
                } else {
                    val joined = ByteArrayOutputStream()
                    streams.filterIsInstance<Stream>().forEach {
                        joined.write(if (it.dict["Filter"] == null) it.data else inflate(it.data))
                        joined.write('\n'.code)
                    }
                    compressed(dict, String(joined.toByteArray(), Charsets.ISO_8859_1))
                }
            },
        )
        drain()
        val m = place.upright(mark.left, mark.top, mark.bottom - mark.top)
        return add(
            compressed(
                mapOf(
                    "Type" to Name("XObject"), "Subtype" to Name("Form"), "BBox" to area,
                    "Resources" to mapOf("XObject" to mapOf("T" to inner)),
                ),
                "q ${m.joinToString(" ") { num(it) }} cm /T Do Q\n",
            ),
        )
    }

    // The outline: the PDFs' own contents, then the bookmarks.

    private class Node(val title: String, val page: Ref?) {
        val children = ArrayList<Node>()
    }

    private fun outline(pages: List<OutPage>, refs: List<Ref>): Ref? {
        val top = ArrayList<Node>()
        for (source in pages.map { it.source }.distinct()) {
            val moved = HashMap<Int, Ref>()
            pages.forEachIndexed { i, p -> if (p.source === source) moved.putIfAbsent(p.index, refs[i]) }
            val stack = ArrayList<Pair<Int, Node>>()
            for (entry in source.contents()) {
                val node = Node(entry.title, moved[entry.page])
                while (stack.isNotEmpty() && stack.last().first >= entry.level) stack.removeAt(stack.lastIndex)
                (stack.lastOrNull()?.second?.children ?: top).add(node)
                stack.add(entry.level to node)
            }
        }
        // Drop entries that lead nowhere any more.
        fun prune(list: ArrayList<Node>) {
            list.forEach { prune(it.children) }
            list.removeAll { it.page == null && it.children.isEmpty() }
        }
        prune(top)
        val marks = pages.withIndex().mapNotNull { (i, p) ->
            p.bookmark?.let { Node(it.ifEmpty { "Page ${i + 1}" }, refs[i]) }
        }
        if (top.isEmpty()) top.addAll(marks)
        else if (marks.isNotEmpty()) top.add(Node(bookmarks, marks.first().page).also { it.children.addAll(marks) })
        if (top.isEmpty()) return null
        val root = reserve()
        val (first, last, count) = level(top, root)
        put(root, mapOf("Type" to Name("Outlines"), "First" to first, "Last" to last, "Count" to count))
        return root
    }

    private fun level(nodes: List<Node>, parent: Ref): Triple<Ref, Ref, Int> {
        val refs = nodes.map { reserve() }
        nodes.forEachIndexed { i, node ->
            val dict = linkedMapOf<String, Any?>("Title" to Str.of(node.title), "Parent" to parent)
            node.page?.let { dict["Dest"] = listOf(it, Name("XYZ"), null, null, null) }
            if (i > 0) dict["Prev"] = refs[i - 1]
            if (i < nodes.lastIndex) dict["Next"] = refs[i + 1]
            if (node.children.isNotEmpty()) {
                val (first, last, count) = level(node.children, refs[i])
                dict["First"] = first
                dict["Last"] = last
                dict["Count"] = -count // closed
            }
            put(refs[i], dict)
        }
        return Triple(refs.first(), refs.last(), nodes.size)
    }

    private fun finish(catalog: Ref) {
        val start = written
        emit("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) {
            // A number reserved but never filled reads as null.
            if (offset == 0) emit("0000000000 65535 f \n")
            else emit(String.format(Locale.ROOT, "%010d 00000 n \n", offset))
        }
        emit("trailer\n<< /Size ${offsets.size + 1} /Root ${catalog.num} 0 R >>\nstartxref\n$start\n%%EOF\n")
        out.flush()
    }

    private fun serialise(value: Any?, to: ByteArrayOutputStream) {
        fun put(s: String) = to.write(s.toByteArray(Charsets.ISO_8859_1))
        when (value) {
            null -> put("null")
            is Boolean -> put(value.toString())
            is Int, is Long -> put(value.toString())
            is Number -> put(num(value.toDouble()))
            is Name -> {
                put("/")
                for (c in value.value) {
                    if (c.code in 33..126 && isRegular(c.code) && c != '#') to.write(c.code)
                    else put(String.format(Locale.ROOT, "#%02X", c.code and 0xFF))
                }
            }
            is Ref -> put("${value.num} 0 R")
            is Str -> {
                put("<")
                value.bytes.forEach { put(String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF)) }
                put(">")
            }
            is List<*> -> {
                put("[")
                value.forEachIndexed { i, v ->
                    if (i > 0) put(" ")
                    serialise(v, to)
                }
                put("]")
            }
            is Map<*, *> -> {
                put("<<")
                for ((k, v) in value) {
                    serialise(Name(k as String), to)
                    put(" ")
                    serialise(v, to)
                }
                put(">>")
            }
            else -> error("cannot write $value")
        }
    }

    /** PDF numbers have no exponents. */
    private fun num(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return "0"
        val r = Math.round(v * 10000) / 10000.0
        return if (r == Math.rint(r)) r.toLong().toString()
        else String.format(Locale.ROOT, "%.4f", r).trimEnd('0')
    }
}
