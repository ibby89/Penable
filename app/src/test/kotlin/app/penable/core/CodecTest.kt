/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Half a grid step for each channel. */
private val TOLERANCE = floatArrayOf(1f / 256, 1f / 256, 0.5f, 1f / 32768, 1f / 2048, 1f / 2048)

/** Looping, slightly noisy samples at about 350 Hz, like handwriting. */
private fun handwriting(random: Random, n: Int) = FloatArray(n * STRIDE).also {
    val x = random.nextFloat() * 500
    val y = random.nextFloat() * 800
    for (i in 0 until n) {
        val o = i * STRIDE
        fun noise(a: Float) = (random.nextFloat() - 0.5f) * a
        it[o] = x + i * 0.12f + 5 * sin(i / 11f) + noise(0.02f)
        it[o + 1] = y + 7 * cos(i / 9f) + noise(0.02f)
        it[o + 2] = (i * 2.857f).toInt().toFloat()
        it[o + 3] = (Math.round((0.5f + 0.3f * sin(i / 25f) + noise(0.01f)) * 16384) / 16384f)
        it[o + 4] = 0.6f + 0.05f * sin(i / 40f)
        it[o + 5] = 2.1f + 0.1f * cos(i / 50f)
    }
}

private fun assertClose(expected: FloatArray, actual: FloatArray) {
    assertEquals(expected.size, actual.size)
    for (i in expected.indices) {
        val allowed = TOLERANCE[i % STRIDE] + abs(expected[i]) * 1e-6f
        assertTrue("sample $i: ${expected[i]} became ${actual[i]}", abs(expected[i] - actual[i]) <= allowed)
    }
}

class CodecTest {
    @Test fun smoothingIsRememberedWithoutDisturbingTheSamples() {
        val file = java.io.File.createTempFile("page", ".journal").apply { delete(); deleteOnExit() }
        val random = Random(7)
        val strokes = (1L..400L).map {
            StrokeData(it, Tool.PEN, -1, 2f, handwriting(random, 1 + random.nextInt(40)), smoothing = (it % (MAX_SMOOTHING + 1)).toInt())
        }
        Journal(file).apply { load(); append(Edit(strokes, emptyList())); close() }
        val read = Journal(file).load()
        for (s in strokes) {
            val back = read.getValue(s.id)
            assertEquals(s.smoothing, back.smoothing)
            assertClose(s.samples, back.samples)
        }
    }

    @get:Rule val folder = TemporaryFolder()

    private fun trip(samples: FloatArray) = decodeSamples(encodeSamples(samples), 0, samples.size / STRIDE)

    @Test fun staysWithinHalfAGridStep() {
        val random = Random(1)
        for (n in listOf(0, 1, 2, 3, 10, 60, 700, 5000)) {
            val s = handwriting(random, n)
            assertClose(s, trip(s))
        }
    }

    @Test fun savingAgainChangesNothing() {
        val once = trip(handwriting(Random(2), 500))
        assertArrayEquals(once, trip(once), 0f)
        assertArrayEquals(encodeSamples(once), encodeSamples(trip(once)))
    }

    @Test fun wildValuesAndMissingMarkersSurvive() {
        val random = Random(3)
        repeat(300) {
            val s = FloatArray(random.nextInt(1, 40) * STRIDE) { i ->
                when (random.nextInt(4)) {
                    0 -> -1f // ink's "no value"
                    1 -> 0f
                    else -> (random.nextFloat() - 0.5f) * if (i % STRIDE < 3) 20000f else 6f
                }
            }
            assertClose(s, trip(s))
        }
    }

    @Test fun damagedBytesFailCleanlyOrDecodeToSomething() {
        val random = Random(4)
        repeat(500) {
            val junk = random.nextBytes(random.nextInt(0, 80))
            runCatching { decodeSamples(junk, 0, 20) }
        }
    }

    @Test fun muchSmallerThanDeflate() {
        val random = Random(5)
        var raw = 0
        var deflated = 0
        var coded = 0
        repeat(200) {
            val s = handwriting(random, random.nextInt(10, 200))
            val bytes = ByteBuffer.allocate(s.size * 4).apply { s.forEach { putFloat(it) } }.array()
            val deflater = Deflater(9).apply { setInput(bytes); finish() }
            val buffer = ByteArray(bytes.size + 100)
            raw += bytes.size
            deflated += deflater.deflate(buffer)
            coded += encodeSamples(s).size
        }
        println("raw=$raw deflate=$deflated coded=$coded")
        assertTrue(coded * 4 < deflated)
        assertTrue(coded * 5 < raw)
    }

    @Test fun firstFormatIsConvertedAndKept() {
        val file = File(folder.root, "page.rnj")
        val samples = handwriting(Random(6), 50)
        val payload = ByteArrayOutputStream().also {
            DataOutputStream(it).apply {
                writeByte(3); writeLong(7); writeLong(2); writeByte(0); writeInt(-1); writeFloat(2f)
                writeInt(samples.size); samples.forEach { v -> writeFloat(v) }
            }
        }.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val old = ByteBuffer.allocate(12 + payload.size)
            .putInt(0x524E4A31).putInt(payload.size).putInt(crc).put(payload).array()
        file.writeBytes(old)

        repeat(2) {
            val stroke = Journal(file).load().getValue(7)
            assertEquals(2, stroke.order)
            assertClose(samples, stroke.samples)
        }
        assertArrayEquals(old, File(file.path + ".v1").readBytes())
        assertTrue(file.length() < old.size / 4)
    }
}
