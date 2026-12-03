/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.ByteArrayOutputStream
import java.io.IOException

/*
 * Compact form of a stroke's samples. Each value is put on a fixed grid, predicted
 * from the ones before it, and the prediction error is written with an adaptive
 * binary range coder (the one LZMA uses). Strokes are coded independently, so any
 * one can be read, removed or replaced alone.
 *
 * The grids are part of the file format and must never change for existing files.
 */

/** Steps per unit for x, y (points), time (ms), pressure (0..1), tilt and orientation (radians). */
private val SCALE = floatArrayOf(128f, 128f, 1f, 16384f, 1024f, 1024f)

/** Position and time keep their velocity; the rest tend to keep their value. */
private val SECOND_ORDER = booleanArrayOf(true, true, true, false, false, false)

private const val LIMIT = 1 shl 28
const val MAX_SAMPLES = 1 shl 20

private fun quantise(value: Float, channel: Int): Int {
    val v = value * SCALE[channel]
    return if (v.isNaN()) 0 else Math.round(v).coerceIn(-LIMIT, LIMIT)
}

fun encodeSamples(samples: FloatArray): ByteArray {
    val encoder = RangeEncoder()
    val models = Models()
    val last = IntArray(STRIDE)
    val step = IntArray(STRIDE)
    for (i in samples.indices) {
        val c = i % STRIDE
        val q = quantise(samples[i], c)
        val delta = q - last[c]
        val error = if (SECOND_ORDER[c]) delta - step[c] else delta
        last[c] = q
        // The first delta is the starting position, not a velocity.
        step[c] = if (i < STRIDE) 0 else delta
        models.write(encoder, c, (error shl 1) xor (error shr 31))
    }
    return encoder.finish()
}

fun decodeSamples(bytes: ByteArray, offset: Int, count: Int): FloatArray {
    if (count < 0 || count > MAX_SAMPLES) throw IOException("bad sample count $count")
    val decoder = RangeDecoder(bytes, offset)
    val models = Models()
    val last = IntArray(STRIDE)
    val step = IntArray(STRIDE)
    val out = FloatArray(count * STRIDE)
    for (i in out.indices) {
        val c = i % STRIDE
        val u = models.read(decoder, c)
        val error = (u ushr 1) xor -(u and 1)
        val delta = if (SECOND_ORDER[c]) error + step[c] else error
        last[c] += delta
        step[c] = if (i < STRIDE) 0 else delta
        out[i] = last[c] / SCALE[c]
    }
    return out
}

/**
 * A number is written as its length in bits, modelled on the previous length in
 * the same channel, then the bits below the leading one.
 */
private class Models {
    private val length = Array(STRIDE * CONTEXTS) { probabilities(64) }
    private val high = Array(STRIDE * 33) { probabilities(4) }
    private val previous = IntArray(STRIDE)

    fun write(e: RangeEncoder, channel: Int, value: Int) {
        val n = 32 - Integer.numberOfLeadingZeros(value)
        val tree = length[channel * CONTEXTS + previous[channel]]
        var node = 1
        for (bit in 5 downTo 0) {
            val b = (n ushr bit) and 1
            e.bit(tree, node, b)
            node = node * 2 + b
        }
        previous[channel] = minOf(n, CONTEXTS - 1)
        val mantissa = high[channel * 33 + n]
        var m = 1
        for (bit in n - 2 downTo 0) {
            val b = (value ushr bit) and 1
            if (bit >= n - 3) {
                e.bit(mantissa, m, b)
                m = 2 + b
            } else e.direct(b)
        }
    }

    fun read(d: RangeDecoder, channel: Int): Int {
        val tree = length[channel * CONTEXTS + previous[channel]]
        var node = 1
        repeat(6) { node = node * 2 + d.bit(tree, node) }
        val n = node - 64
        if (n > 32) throw IOException("corrupt samples")
        previous[channel] = minOf(n, CONTEXTS - 1)
        if (n == 0) return 0
        val mantissa = high[channel * 33 + n]
        var m = 1
        var value = 1
        for (bit in n - 2 downTo 0) {
            val b = if (bit >= n - 3) d.bit(mantissa, m).also { m = 2 + it } else d.direct()
            value = value * 2 + b
        }
        return value
    }

    private fun probabilities(n: Int) = ShortArray(n) { HALF.toShort() }

    private companion object {
        const val CONTEXTS = 12
    }
}

private const val ONE = 1 shl 11
private const val HALF = ONE / 2
private const val ADAPT = 4
private const val TOP = 1 shl 24

private class RangeEncoder {
    private val out = ByteArrayOutputStream()
    private var low = 0L
    private var range = -1 // unsigned
    private var cache = 0
    private var pending = 1L

    fun bit(p: ShortArray, i: Int, b: Int) {
        val prob = p[i].toInt()
        val bound = (range ushr 11) * prob
        if (b == 0) {
            range = bound
            p[i] = (prob + ((ONE - prob) shr ADAPT)).toShort()
        } else {
            low += bound.toLong() and 0xFFFFFFFFL
            range -= bound
            p[i] = (prob - (prob shr ADAPT)).toShort()
        }
        normalise()
    }

    fun direct(b: Int) {
        range = range ushr 1
        if (b != 0) low += range.toLong() and 0xFFFFFFFFL
        normalise()
    }

    private fun normalise() {
        while (Integer.compareUnsigned(range, TOP) < 0) {
            range = range shl 8
            shift()
        }
    }

    private fun shift() {
        val carry = (low ushr 32).toInt()
        if (low < 0xFF000000L || carry != 0) {
            var byte = cache
            while (pending > 0) {
                out.write((byte + carry) and 0xFF)
                byte = 0xFF
                pending--
            }
            cache = ((low ushr 24).toInt()) and 0xFF
        }
        pending++
        low = (low and 0x00FFFFFFL) shl 8
    }

    fun finish(): ByteArray {
        repeat(5) { shift() }
        // The decoder reads zeros past the end, so trailing zeros need not be stored.
        val bytes = out.toByteArray()
        var end = bytes.size
        while (end > 0 && bytes[end - 1] == 0.toByte()) end--
        // The very first byte is always zero.
        return if (end <= 1) ByteArray(0) else bytes.copyOfRange(1, end)
    }
}

private class RangeDecoder(private val bytes: ByteArray, private var at: Int) {
    private var range = -1
    private var code = 0

    init {
        repeat(4) { code = (code shl 8) or next() }
    }

    private fun next() = if (at < bytes.size) bytes[at++].toInt() and 0xFF else 0

    fun bit(p: ShortArray, i: Int): Int {
        val prob = p[i].toInt()
        val bound = (range ushr 11) * prob
        val b: Int
        if (Integer.compareUnsigned(code, bound) < 0) {
            range = bound
            p[i] = (prob + ((ONE - prob) shr ADAPT)).toShort()
            b = 0
        } else {
            code -= bound
            range -= bound
            p[i] = (prob - (prob shr ADAPT)).toShort()
            b = 1
        }
        normalise()
        return b
    }

    fun direct(): Int {
        range = range ushr 1
        val b = if (Integer.compareUnsigned(code, range) < 0) 0 else {
            code -= range
            1
        }
        normalise()
        return b
    }

    private fun normalise() {
        while (Integer.compareUnsigned(range, TOP) < 0) {
            range = range shl 8
            code = (code shl 8) or next()
        }
    }
}
