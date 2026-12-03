/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core.pdf

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.Inflater

// The object types of a PDF file. Numbers, booleans and null are Kotlin's own.

data class Name(val value: String)
data class Ref(val num: Int, val gen: Int = 0)

/** A string's bytes, as in the file: not necessarily text. */
class Str(val bytes: ByteArray) {
    /** For strings that are text, such as titles. */
    fun text(): String = if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    } else if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
        String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
    } else String(bytes, Charsets.ISO_8859_1)

    companion object {
        fun of(text: String) = Str(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE))
    }
}

typealias Dict = Map<String, Any?>

/** A stream with its data still encoded as in the file. */
class Stream(val dict: Dict, val data: ByteArray)

/** A copy of [length] bytes from [from], leaving the buffer's own position alone. */
internal fun ByteBuffer.bytes(from: Int, length: Int) = ByteArray(length).also {
    val view = duplicate()
    view.position(from)
    view.get(it)
}

/** Reads PDF syntax from [bytes], starting at [at]. */
class Parser(private val bytes: ByteBuffer, var at: Int = 0) {
    constructor(bytes: ByteArray, at: Int = 0) : this(ByteBuffer.wrap(bytes), at)

    private val size = bytes.limit()

    private fun peek(offset: Int = 0) = if (at + offset < size) bytes.get(at + offset).toInt() and 0xFF else -1

    /** True at the end of the data, space and comments aside. */
    fun finished(): Boolean {
        skipSpace()
        return at >= size
    }

    /** The first character of what comes next, or -1. */
    fun next(): Int {
        skipSpace()
        return peek()
    }

    fun skipSpace() {
        while (true) {
            val c = peek()
            if (c == '%'.code) {
                while (peek() != -1 && peek() != '\n'.code && peek() != '\r'.code) at++
            } else if (isSpace(c)) at++ else return
        }
    }

    /** The next run of ordinary characters: a number or a keyword. */
    fun word(): String {
        skipSpace()
        val start = at
        while (isRegular(peek())) at++
        return String(bytes.bytes(start, at - start), Charsets.ISO_8859_1)
    }

    fun value(depth: Int = 0): Any? {
        if (depth > MAX_DEPTH) throw IOException("PDF nested too deeply")
        skipSpace()
        return when (peek()) {
            -1 -> throw IOException("PDF ends early")
            '/'.code -> name()
            '('.code -> literal()
            '['.code -> {
                at++
                val list = ArrayList<Any?>()
                while (true) {
                    skipSpace()
                    if (peek() == ']'.code) break
                    list += value(depth + 1)
                }
                at++
                list
            }
            '<'.code -> if (peek(1) == '<'.code) dict(depth) else hex()
            else -> {
                val word = word()
                when {
                    word == "true" -> true
                    word == "false" -> false
                    word == "null" -> null
                    word.isEmpty() -> throw IOException("unexpected character in PDF at $at")
                    else -> number(word)
                }
            }
        }
    }

    private fun number(word: String): Any {
        val whole = word.toLongOrNull()
            ?: return word.toDoubleOrNull() ?: throw IOException("unexpected '$word' in PDF")
        // "12 0 R" is a reference.
        if (whole in 0..Int.MAX_VALUE) {
            val back = at
            val gen = word().toIntOrNull()
            if (gen != null && word() == "R") return Ref(whole.toInt(), gen)
            at = back
        }
        return whole
    }

    private fun name(): Name {
        at++
        val out = ByteArrayOutputStream()
        while (isRegular(peek())) {
            var c = bytes.get(at++).toInt()
            if (c == '#'.code && at + 1 < size) {
                val code = String(bytes.bytes(at, 2), Charsets.ISO_8859_1).toIntOrNull(16)
                if (code != null) {
                    c = code
                    at += 2
                }
            }
            out.write(c)
        }
        // Bytes are kept one to one, so a name is written back unchanged.
        return Name(String(out.toByteArray(), Charsets.ISO_8859_1))
    }

    private fun dict(depth: Int): Dict {
        at += 2
        val map = LinkedHashMap<String, Any?>()
        while (true) {
            skipSpace()
            if (peek() == '>'.code) break
            val key = value(depth + 1) as? Name ?: throw IOException("bad dictionary key")
            map[key.value] = value(depth + 1)
        }
        at += 2
        return map
    }

    private fun hex(): Str {
        at++
        val digits = StringBuilder()
        while (peek() != '>'.code) {
            val c = peek()
            if (c == -1) throw IOException("unterminated string")
            if (!isSpace(c)) digits.append(c.toChar())
            at++
        }
        at++
        if (digits.length % 2 == 1) digits.append('0')
        return Str(ByteArray(digits.length / 2) {
            digits.substring(it * 2, it * 2 + 2).toIntOrNull(16)?.toByte() ?: throw IOException("bad hex string")
        })
    }

    private fun literal(): Str {
        at++
        val out = ByteArrayOutputStream()
        var open = 1
        while (true) {
            var c = peek()
            if (c == -1) throw IOException("unterminated string")
            at++
            if (c == '('.code) open++
            if (c == ')'.code && --open == 0) break
            if (c == '\\'.code) {
                val e = peek()
                at++
                c = when (e) {
                    'n'.code -> 10
                    'r'.code -> 13
                    't'.code -> 9
                    'b'.code -> 8
                    'f'.code -> 12
                    '\r'.code -> {
                        if (peek() == '\n'.code) at++
                        continue
                    }
                    '\n'.code -> continue
                    in '0'.code..'7'.code -> {
                        var v = e - '0'.code
                        var n = 1
                        while (n < 3 && peek() in '0'.code..'7'.code) {
                            v = v * 8 + (peek() - '0'.code)
                            at++
                            n++
                        }
                        v
                    }
                    else -> e
                }
            }
            out.write(c)
        }
        return Str(out.toByteArray())
    }

    private companion object {
        const val MAX_DEPTH = 60
    }
}

internal fun isSpace(c: Int) = c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32

internal fun isRegular(c: Int) = c != -1 && !isSpace(c) && c.toChar() !in "()<>[]{}/%"

private const val MAX_INFLATED = 64 shl 20

fun inflate(data: ByteArray): ByteArray {
    val inflater = Inflater()
    inflater.setInput(data)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    try {
        while (!inflater.finished()) {
            val n = inflater.inflate(buffer)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            out.write(buffer, 0, n)
            if (out.size() > MAX_INFLATED) throw IOException("stream too large")
        }
    } catch (e: java.util.zip.DataFormatException) {
        if (out.size() == 0) throw IOException("bad compressed stream", e)
    } finally {
        inflater.end()
    }
    return out.toByteArray()
}

internal fun asciiHex(data: ByteArray): ByteArray {
    val digits = String(data, Charsets.ISO_8859_1).substringBefore('>').filterNot { isSpace(it.code) }
    val even = if (digits.length % 2 == 0) digits else digits + "0"
    return ByteArray(even.length / 2) { (even.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: 0).toByte() }
}

internal fun ascii85(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    var value = 0L
    var count = 0
    for (b in data) {
        val c = b.toInt() and 0xFF
        if (c == '~'.code) break
        if (c == 'z'.code && count == 0) {
            out.write(ByteArray(4))
            continue
        }
        if (c < '!'.code || c > 'u'.code) continue
        value = value * 85 + (c - '!'.code)
        if (++count == 5) {
            for (shift in 24 downTo 0 step 8) out.write((value shr shift).toInt())
            value = 0
            count = 0
        }
    }
    if (count > 1) {
        repeat(5 - count) { value = value * 85 + 84 }
        for (i in 0 until count - 1) out.write((value shr (24 - i * 8)).toInt())
    }
    return out.toByteArray()
}
