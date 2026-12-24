/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.TreeMap
import java.util.stream.Collectors
import java.util.zip.CRC32

/**
 * Append-only page file: a magic number, then records of
 * `length, crc32, payload`. A crash can only damage the last record, which
 * [load] cuts off. Strokes are stored compactly (see Codec.kt); files in the
 * first, uncompressed format are converted when opened, keeping the original.
 * Not thread safe: use from one thread.
 */
class Journal(private val file: File) {
    private var out: FileOutputStream? = null

    /** The page's text boxes by id, as read by the last [load]. */
    val texts = TreeMap<Long, TextBox>()

    /** Strokes ordered by id, which is also their drawing order. */
    fun load(): TreeMap<Long, StrokeData> {
        close()
        texts.clear()
        val strokes = TreeMap<Long, StrokeData>()
        // Nothing yet, and only looking must not make it: [append] starts the file.
        if (!file.exists() || file.length() < 4) return strokes
        val bytes = ByteBuffer.wrap(file.readBytes())
        val magic = bytes.int
        if (magic != MAGIC && magic != MAGIC_V1) {
            // Never overwrite something we do not understand.
            move(file, File(file.path + ".unreadable-" + System.currentTimeMillis()))
            rewrite(strokes.values)
            return strokes
        }
        var good = bytes.position()
        var dead = 0
        // Unpacking is the slow part, so it waits until we know which strokes survive.
        val packed = HashMap<Long, ByteArray>()
        while (bytes.remaining() >= 8) {
            val length = bytes.int
            val crc = bytes.int
            if (length <= 0 || length > bytes.remaining()) break
            val payload = ByteArray(length).also { bytes.get(it) }
            if (crc32(payload) != crc) break
            val input = DataInputStream(payload.inputStream())
            when (input.readByte().toInt()) {
                ADD_V1 -> readV1(input, ordered = false).also { strokes[it.id] = it }
                ADD_ORDERED_V1 -> readV1(input, ordered = true).also { strokes[it.id] = it }
                REMOVE_V1 -> repeat(input.readInt()) {
                    val id = input.readLong()
                    if (strokes.remove(id) != null || packed.remove(id) != null) dead++
                }
                ADD -> input.readVar().let { id ->
                    strokes.remove(id)
                    packed[id] = payload
                }
                REMOVE -> repeat(input.readVar().toInt()) {
                    val id = input.readVar()
                    if (strokes.remove(id) != null || packed.remove(id) != null || texts.remove(id) != null) dead++
                }
                TEXT -> {
                    val id = input.readVar()
                    val order = input.readVar()
                    if (texts.put(id, decodeText(id, order, input.readBytes())) != null) dead++
                }
                else -> break
            }
            good = bytes.position()
        }
        packed.values.parallelStream().map(::readStroke).collect(Collectors.toList())
            .forEach { strokes[it.id] = it }
        if (magic == MAGIC_V1) {
            val backup = File(file.path + ".v1")
            if (!backup.exists()) Files.copy(file.toPath(), backup.toPath())
            rewrite(strokes.values)
            return strokes
        }
        if (good < bytes.limit()) RandomAccessFile(file, "rw").use { it.setLength(good.toLong()) }
        if (dead > COMPACT_AFTER && dead > strokes.size + texts.size) rewrite(strokes.values)
        return strokes
    }

    /** False for a file in a format this version does not have. */
    fun isKnown() = file.length() < 4 ||
        DataInputStream(file.inputStream()).use { it.readInt() }.let { it == MAGIC || it == MAGIC_V1 }

    /**
     * Only the typed boxes, without unpacking any ink and without changing the
     * file: quick enough to search every page of every notebook.
     */
    fun peekTexts(): List<TextBox> {
        if (!file.exists() || file.length() < 4) return emptyList()
        val bytes = ByteBuffer.wrap(file.readBytes())
        if (bytes.int != MAGIC) return emptyList()
        val found = TreeMap<Long, TextBox>()
        while (bytes.remaining() >= 8) {
            val length = bytes.int
            val crc = bytes.int
            if (length <= 0 || length > bytes.remaining()) break
            val kind = bytes.get(bytes.position()).toInt()
            if (kind != TEXT && kind != REMOVE) {
                bytes.position(bytes.position() + length)
                continue
            }
            val payload = ByteArray(length).also { bytes.get(it) }
            if (crc32(payload) != crc) break
            val input = DataInputStream(payload.inputStream())
            input.readByte()
            if (kind == TEXT) {
                val id = input.readVar()
                val order = input.readVar()
                found[id] = decodeText(id, order, input.readBytes())
            } else repeat(input.readVar().toInt()) { found.remove(input.readVar()) }
        }
        return found.values.sortedWith(textOrder)
    }

    fun append(edit: Edit) {
        val buffer = ByteArrayOutputStream()
        // Additions first: a write cut short then leaves a duplicate, never a hole.
        edit.added.forEach { buffer.write(strokeRecord(it)) }
        edit.addedText.forEach { buffer.write(textRecord(it)) }
        val removed = edit.removed.map { it.id } + edit.removedText.map { it.id }
        if (removed.isNotEmpty()) {
            buffer.write(record { d ->
                d.writeByte(REMOVE)
                d.writeVar(removed.size.toLong())
                removed.forEach { d.writeVar(it) }
            })
        }
        if (out == null && file.length() < 4) {
            texts.clear()
            rewrite(emptyList())
        }
        val stream = out ?: FileOutputStream(file, true).also { out = it }
        stream.write(buffer.toByteArray())
        stream.fd.sync()
    }

    fun close() {
        out?.close()
        out = null
    }

    private fun rewrite(strokes: Collection<StrokeData>) {
        close()
        val temp = File(file.path + ".tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(ByteBuffer.allocate(4).putInt(MAGIC).array())
            strokes.forEach { stream.write(strokeRecord(it)) }
            texts.values.forEach { stream.write(textRecord(it)) }
            stream.fd.sync()
        }
        move(temp, file)
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun strokeRecord(s: StrokeData) = record { d ->
        d.writeByte(ADD)
        d.writeVar(s.id)
        d.writeVar(s.order)
        d.writeByte(s.tool.ordinal)
        d.writeInt(s.color)
        d.writeFloat(s.size)
        d.writeVar(s.count.toLong())
        d.write(encodeSamples(s.samples))
        if (s.smoothing > 0) {
            d.write(SMOOTH_MARK)
            d.writeByte(s.smoothing)
        }
    }

    private fun textRecord(box: TextBox) = record { d ->
        d.writeByte(TEXT)
        d.writeVar(box.id)
        d.writeVar(box.order)
        d.write(encodeText(box))
    }

    private fun readStroke(payload: ByteArray): StrokeData {
        val bytes = payload.inputStream()
        val d = DataInputStream(bytes)
        d.readByte()
        val id = d.readVar()
        val order = d.readVar()
        val tool = Tool.entries[d.readByte().toInt()]
        val color = d.readInt()
        val size = d.readFloat()
        val count = d.readVar().toInt()
        val samples = decodeSamples(payload, payload.size - bytes.available(), count)
        val mark = payload.size - SMOOTH_MARK.size - 1
        val smoothed = mark > 0 && payload.last() in 1..MAX_SMOOTHING &&
            SMOOTH_MARK.indices.all { payload[mark + it] == SMOOTH_MARK[it] }
        return StrokeData(id, tool, color, size, samples, order, if (smoothed) payload.last().toInt() else 0)
    }

    private fun readV1(d: DataInputStream, ordered: Boolean): StrokeData {
        val id = d.readLong()
        val order = if (ordered) d.readLong() else id
        val tool = Tool.entries[d.readByte().toInt()]
        val color = d.readInt()
        val size = d.readFloat()
        val n = d.readInt()
        if (n < 0 || n > d.available() / 4) throw IOException("bad stroke length $n")
        return StrokeData(id, tool, color, size, FloatArray(n) { d.readFloat() }, order)
    }

    private fun record(write: (DataOutputStream) -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()
        return ByteBuffer.allocate(8 + payload.size)
            .putInt(payload.size).putInt(crc32(payload)).put(payload).array()
    }

    private fun crc32(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    private companion object {
        const val MAGIC = 0x524E4A32 // "RNJ2"
        const val MAGIC_V1 = 0x524E4A31 // "RNJ1"
        const val ADD_V1 = 1
        const val REMOVE_V1 = 2
        const val ADD_ORDERED_V1 = 3
        const val ADD = 4
        const val REMOVE = 5
        const val TEXT = 6
        const val COMPACT_AFTER = 200

        /**
         * Marks a smoothed stroke: these zeros after its samples, then one byte of how much.
         * Older versions never read this far:
         * the sample decoder takes zeros past its end anyway. A new kind of record would
         * not do, as they cut a file off at the first one they do not know.
         */
        val SMOOTH_MARK = ByteArray(16)
    }
}
