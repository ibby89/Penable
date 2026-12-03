/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.os.Bundle
import app.reanotes.core.Edit
import app.reanotes.core.Journal
import app.reanotes.core.Library
import app.reanotes.core.PageSize
import app.reanotes.core.Paper
import app.reanotes.core.ROOT
import app.reanotes.core.STRIDE
import app.reanotes.core.StrokeData
import app.reanotes.core.Tool
import kotlin.math.cos
import kotlin.math.sin

/** Replaces the bench app's notes with one notebook of `--ei strokes N` synthetic strokes, left open. */
class SeedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(packageName.endsWith(".bench"))
        filesDir.listFiles()?.forEach { it.deleteRecursively() }
        val library = Library(filesDir)
        val book = library.createNotebook(ROOT, "Bench", 0, Paper.RULED, PageSize.A4)
        val page = book.pages[0].id
        val strokes = (0 until intent.getIntExtra("strokes", 0)).map { n ->
            val x = 20 + (n % 50) * 11f
            val y = 60 + (n / 50) % 32 * 24f
            val samples = FloatArray(60 * STRIDE)
            for (i in 0 until 60) {
                val o = i * STRIDE
                samples[o] = x + i * 0.15f + 4 * sin(i / 5f)
                samples[o + 1] = y + 7 * cos(i / 4f)
                samples[o + 2] = i * 3f
                samples[o + 3] = 0.5f
                samples[o + 4] = 0.5f
                samples[o + 5] = 1f
            }
            StrokeData(n + 1L, Tool.PEN, 0xFF17202A.toInt(), 1.2f, samples)
        }
        Journal(library.pageFile(page)).apply {
            load()
            append(Edit(strokes, emptyList()))
            close()
        }
        getSharedPreferences("library", MODE_PRIVATE).edit().putLong("open", book.id).commit()
        finish()
    }
}
