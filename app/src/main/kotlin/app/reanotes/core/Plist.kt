/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.IOException
import java.nio.ByteBuffer

/** A reference to another object in a keyed archive. */
data class Uid(val index: Int)

private const val MAX_DEPTH = 64

/**
 * Apple's binary property list, enough of it to read other apps' files. Values
 * come back as Boolean, Long, Double, String, ByteArray, Uid, List or Map. The file
 * is not trusted: every offset is checked, and loops and deep nesting are refused.
 */
fun readPlist(bytes: ByteArray): Any? = try {
    Plist(bytes).root()
} catch (e: RuntimeException) {
    throw IOException("bad property list", e)
}

private class Plist(private val bytes: ByteArray) {
    private val data = ByteBuffer.wrap(bytes)
    private val offsetSize: Int
    private val refSize: Int
    private val offsets: LongArray
    private val top: Int
    private val done: Array<Any?>
    private val read: BooleanArray

    init {
        if (bytes.size < 40 || String(bytes, 0, 6, Charsets.US_ASCII) != "bplist") throw IOException("not a binary plist")
        val trailer = bytes.size - 32
        offsetSize = bytes[trailer + 6].toInt()
        refSize = bytes[trailer + 7].toInt()
        val count = data.getLong(trailer + 8)
        top = data.getLong(trailer + 16).toInt()
        val table = data.getLong(trailer + 24)
        if (offsetSize !in 1..8 || refSize !in 1..8 || count !in 1..bytes.size.toLong()) throw IOException("bad trailer")
        offsets = LongArray(count.toInt()) { number(table.toInt() + it * offsetSize, offsetSize) }
        done = arrayOfNulls(offsets.size)
        read = BooleanArray(offsets.size)
    }

    fun root() = item(top, 0)

    private fun number(at: Int, size: Int): Long {
        var v = 0L
        for (i in 0 until size) v = (v shl 8) or (bytes[at + i].toLong() and 0xFF)
        return v
    }

    private fun item(index: Int, depth: Int): Any? {
        if (read[index]) return done[index]
        // A container that holds itself runs out of depth.
        if (depth > MAX_DEPTH) throw IOException("nested too deeply")
        var at = offsets[index].toInt()
        val marker = bytes[at++].toInt() and 0xFF
        val kind = marker shr 4
        var n = marker and 0x0F
        if (n == 15 && kind in listOf(4, 5, 6, 10, 12, 13)) {
            val size = 1 shl (bytes[at++].toInt() and 0x0F)
            n = number(at, size).toInt()
            at += size
        }
        if (n < 0 || (kind in listOf(4, 5, 6, 10, 12, 13) && n > bytes.size)) throw IOException("bad count")
        fun ref(i: Int) = item(number(at + i * refSize, refSize).toInt(), depth + 1)
        val value: Any? = when (kind) {
            0 -> if (marker == 8) false else if (marker == 9) true else null
            1 -> number(at + (1 shl n) - minOf(1 shl n, 8), minOf(1 shl n, 8))
            2 -> if (n == 2) data.getFloat(at).toDouble() else data.getDouble(at)
            3 -> data.getDouble(at)
            4 -> bytes.copyOfRange(at, at + n)
            5 -> String(bytes, at, n, Charsets.US_ASCII)
            6 -> String(bytes, at, n * 2, Charsets.UTF_16BE)
            8 -> Uid(number(at, n + 1).toInt())
            10, 12 -> List(n) { ref(it) }
            13 -> LinkedHashMap<String, Any?>().also { map ->
                for (i in 0 until n) map[ref(i).toString()] = ref(n + i)
            }
            else -> throw IOException("unknown type $kind")
        }
        done[index] = value
        read[index] = true
        return value
    }
}

/**
 * An NSKeyedArchiver file as plain maps and lists: references followed, and
 * Apple's collection and string wrappers taken off, in their old and new forms.
 */
class Archive(bytes: ByteArray) {
    private val objects: List<*>
    val root: Map<*, *>
    private val seen = HashMap<Int, Any?>()

    init {
        val file = readPlist(bytes) as? Map<*, *> ?: throw IOException("not an archive")
        objects = file["\$objects"] as? List<*> ?: throw IOException("not an archive")
        val top = file["\$top"] as? Map<*, *>
        root = plain(top?.get("root") ?: top?.get("\$0"), 0) as? Map<*, *> ?: throw IOException("empty archive")
    }

    private fun plain(value: Any?, depth: Int): Any? {
        if (depth > MAX_DEPTH) throw IOException("nested too deeply")
        return when (value) {
            is Uid -> if (value.index == 0) null else seen.getOrPut(value.index) {
                plain(objects.getOrNull(value.index), depth + 1)
            }
            is List<*> -> value.map { plain(it, depth + 1) }
            is Map<*, *> -> unwrap(value, depth + 1)
            else -> value
        }
    }

    private fun unwrap(map: Map<*, *>, depth: Int): Any? {
        (map["NS.keys"] as? List<*>)?.let { keys ->
            val values = map["NS.objects"] as List<*>
            return keys.indices.associate { plain(keys[it], depth).toString() to plain(values[it], depth) }
        }
        map["NS.objects"]?.let { return plain(it, depth) }
        map["NS.string"]?.let { return plain(it, depth) }
        map["NS.data"]?.let { return plain(it, depth) }
        (map["NS.bytes"] as? ByteArray)?.let { return String(it, Charsets.UTF_8) }
        if ("NS.key.0" in map) {
            return generateSequence(0) { it + 1 }.takeWhile { "NS.key.$it" in map }
                .associate { plain(map["NS.key.$it"], depth).toString() to plain(map["NS.object.$it"], depth) }
        }
        if ("NS.object.0" in map) {
            return generateSequence(0) { it + 1 }.takeWhile { "NS.object.$it" in map }
                .map { plain(map["NS.object.$it"], depth) }.toList()
        }
        return map.entries.filter { it.key != "\$class" }.associate { it.key.toString() to plain(it.value, depth) }
    }
}
