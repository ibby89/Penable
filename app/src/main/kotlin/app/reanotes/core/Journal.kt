/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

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
import java.util.zip.CRC32

/**
 * Append-only page file: a magic number, then records of
 * `length, crc32, payload`. A crash can only damage the last record, which
 * [load] cuts off. Not thread safe: use from one thread.
 */
class Journal(private val file: File) {
    private var out: FileOutputStream? = null

    /** Strokes ordered by id, which is also their drawing order. */
    fun load(): TreeMap<Long, StrokeData> {
        close()
        val strokes = TreeMap<Long, StrokeData>()
        if (!file.exists() || file.length() < 4) {
            rewrite(strokes.values)
            return strokes
        }
        val bytes = ByteBuffer.wrap(file.readBytes())
        if (bytes.int != MAGIC) {
            // Never overwrite something we do not understand.
            move(file, File(file.path + ".unreadable-" + System.currentTimeMillis()))
            rewrite(strokes.values)
            return strokes
        }
        var good = bytes.position()
        var dead = 0
        while (bytes.remaining() >= 8) {
            val length = bytes.int
            val crc = bytes.int
            if (length <= 0 || length > bytes.remaining()) break
            val payload = ByteArray(length).also { bytes.get(it) }
            if (crc32(payload) != crc) break
            val input = DataInputStream(payload.inputStream())
            when (input.readByte().toInt()) {
                ADD -> readStroke(input, ordered = false).also { strokes[it.id] = it }
                ADD_ORDERED -> readStroke(input, ordered = true).also { strokes[it.id] = it }
                REMOVE -> repeat(input.readInt()) {
                    if (strokes.remove(input.readLong()) != null) dead++
                }
                else -> break
            }
            good = bytes.position()
        }
        if (good < bytes.limit()) RandomAccessFile(file, "rw").use { it.setLength(good.toLong()) }
        if (dead > COMPACT_AFTER && dead > strokes.size) rewrite(strokes.values)
        return strokes
    }

    fun append(edit: Edit) {
        val buffer = ByteArrayOutputStream()
        // Additions first: a write cut short then leaves a duplicate, never a hole.
        edit.added.forEach { buffer.write(strokeRecord(it)) }
        if (edit.removed.isNotEmpty()) {
            buffer.write(record { d ->
                d.writeByte(REMOVE)
                d.writeInt(edit.removed.size)
                edit.removed.forEach { d.writeLong(it.id) }
            })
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
            stream.fd.sync()
        }
        move(temp, file)
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun strokeRecord(s: StrokeData) = record { d ->
        d.writeByte(if (s.order == s.id) ADD else ADD_ORDERED)
        d.writeLong(s.id)
        if (s.order != s.id) d.writeLong(s.order)
        d.writeByte(s.tool.ordinal)
        d.writeInt(s.color)
        d.writeFloat(s.size)
        d.writeInt(s.samples.size)
        s.samples.forEach { d.writeFloat(it) }
    }

    private fun readStroke(d: DataInputStream, ordered: Boolean): StrokeData {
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
        const val MAGIC = 0x524E4A31 // "RNJ1"
        const val ADD = 1
        const val REMOVE = 2
        const val ADD_ORDERED = 3
        const val COMPACT_AFTER = 200
    }
}
