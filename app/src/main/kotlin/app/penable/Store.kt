/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import app.penable.core.Edit
import app.penable.core.Journal
import app.penable.core.Library
import app.penable.core.StrokeData
import app.penable.core.TextBox
import app.penable.core.textOrder
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.stream.Collectors

class PageContent(val strokes: List<StrokeData>, val texts: List<TextBox>)

class PageItems(val strokes: List<Item>, val texts: List<TextItem>)

/**
 * All notes on disk. One thread does every write and every read of ink, in the
 * order asked, so nothing can overlap.
 */
object Store {
    private val disk = Executors.newSingleThreadExecutor()
    private val shaping = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val journals = HashMap<Long, Journal>()
    private lateinit var app: Context

    lateinit var library: Library
        private set

    fun open(context: Context) {
        // Every screen passes through here first. A change of theme rebuilds them.
        val night = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (::library.isInitialized) return
        app = context.applicationContext
        Fonts.open(app)
        library = Library(app.filesDir, app.cacheDir)
        val first = File(app.filesDir, "page.rnj")
        if (library.isNew && first.exists()) {
            val book = library.adopt(first, app.getString(R.string.title))
            val page = library.pageFile(book.pages[0].id)
            disk.execute {
                val before = page.length()
                val strokes = journal(book.pages[0].id).load()
                Log.i("Penable", "converted ${strokes.size} strokes: $before to ${page.length()} bytes")
            }
        }
        disk.execute {
            // Tidying up must never stop the app from starting.
            runCatching { library.purgeExpired() }.onFailure { Log.e("Penable", "not tidied", it) }
        }
    }

    /** Runs [work] on the one thread that writes, between saves. */
    fun <T> onDisk(work: () -> T): T = disk.submit<T> { work() }.get()

    private fun journal(page: Long) = journals.getOrPut(page) { Journal(library.pageFile(page)) }

    /** Runs a change to the library in the background, then [then] on the UI thread. */
    fun change(work: Library.() -> Unit, then: () -> Unit = {}) {
        disk.execute {
            runCatching { library.work() }.onFailure(::failed)
            ui.post(then)
        }
    }

    fun save(edit: Edit) {
        disk.execute {
            if (edit.removedText.any { it.picture != null }) library.wantSweep()
            runCatching { journal(edit.page).append(edit) }.onFailure {
                failed(it)
                // A half-written record would hide everything after it: reload to cut it off.
                runCatching { journal(edit.page).load() }
            }
        }
    }

    /** Reads a page and shapes its ink, then calls [done] on the UI thread, with null if it failed. */
    fun load(page: Long, done: (PageItems?) -> Unit) {
        read(page, shaping) { content ->
            // Shaping is the slow part and each stroke is independent: use every core.
            val items = content?.let { c ->
                runCatching {
                    PageItems(
                        c.strokes.parallelStream().map { it.toItem() }.collect(Collectors.toList()),
                        c.texts.map { TextItem(it) },
                    )
                }.onFailure { Log.e("Penable", "page not shaped", it) }.getOrNull()
            }
            ui.post { done(items) }
        }
    }

    /** Reads a page's contents, in drawing order, then calls [done] on [then]'s thread. */
    fun read(page: Long, then: Executor, done: (PageContent?) -> Unit) {
        disk.execute {
            val content = content(page)
            then.execute { done(content) }
        }
    }

    /** The same, waiting for it. Never on the UI thread. */
    fun readNow(page: Long): PageContent? = onDisk { content(page) }

    private fun content(page: Long): PageContent? {
        val result = runCatching {
            val journal = journal(page)
            val strokes = journal.load().values.toList()
            PageContent(strokes, journal.texts.values.sortedWith(textOrder))
        }.onFailure {
            Log.e("Penable", "load failed", it)
        }
        journals.remove(page)?.close()
        return result.getOrNull()
    }

    private fun failed(error: Throwable) {
        Log.e("Penable", "save failed", error)
        ui.post { Toast.makeText(app, R.string.save_failed, Toast.LENGTH_LONG).show() }
    }
}
