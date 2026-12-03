/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.reanotes.core.Page
import app.reanotes.core.findAll
import java.util.concurrent.Executors

/**
 * The search bar over a notebook: finds in the PDF's own text (Android 15 on)
 * and in typed boxes. Handwriting is not read.
 */
class Search(
    private val activity: Activity,
    private val pages: () -> List<Page>,
    private val canvas: CanvasView,
    close: () -> Unit,
) {
    private class Hit(val page: Long, val rect: RectF)

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var request = 0
    private var hits = listOf<Hit>()
    private var at = 0
    /** The PDF pages searched are all pictures, so there was nothing to read. */
    private var scanned = false
    private val later = Runnable { run() }

    private val field = EditText(activity).apply {
        setSingleLine()
        setHint(R.string.search_notebook)
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                ui.removeCallbacks(later)
                ui.postDelayed(later, 250)
            }
        })
        setOnEditorActionListener { _, _, _ ->
            step(1)
            true
        }
    }
    private val count: TextView = activity.text("", 14f, MUTED).apply {
        setPadding(activity.dp(8), 0, activity.dp(8), 0)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    val view = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(activity.dp(4), 0, activity.dp(4), 0)
        setBackgroundColor(CHROME)
        isClickable = true
        addView(activity.button(R.drawable.ic_close, R.string.close_search) { close() }, activity.dp(48), activity.dp(48))
        addView(field, LinearLayout.LayoutParams(0, activity.dp(48), 1f))
        addView(count)
        addView(activity.button(R.drawable.ic_up, R.string.previous_result) { step(-1) }, activity.dp(48), activity.dp(48))
        addView(activity.button(R.drawable.ic_down, R.string.next_result) { step(1) }, activity.dp(48), activity.dp(48))
    }

    private val keyboard = activity.getSystemService(InputMethodManager::class.java)

    fun start(query: String? = null) {
        if (query != null) {
            field.setText(query)
            return
        }
        field.requestFocus()
        field.post { keyboard.showSoftInput(field, 0) }
    }

    fun stop() {
        request++
        ui.removeCallbacks(later)
        worker.shutdown()
        keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        canvas.showFinds(emptyMap(), null)
    }

    private fun run() {
        if (worker.isShutdown) return
        val query = field.text.toString().trim()
        val mine = ++request
        hits = emptyList()
        at = 0
        scanned = false
        show()
        count.text = ""
        if (query.isEmpty()) return
        val all = pages()
        // Start from the page being read and go round.
        val first = canvas.currentPage?.let { canvas.indexOf(it.id) } ?: 0
        worker.execute { look(all, query, first, mine) }
    }

    private fun look(all: List<Page>, query: String, first: Int, mine: Int) {
        val found = mutableListOf<Hit>()
        var start = -1
        var pdfPages = 0
        var textPages = 0
        for ((i, page) in all.withIndex()) {
            if (mine != request) return
            val here = mutableListOf<RectF>()
            page.pdf?.let { ref ->
                pdfPages++
                runCatching { Pdf.search(ref, query) }.onSuccess {
                    here += it.rects
                    if (it.hasText) textPages++
                }.onFailure { Log.e("ReaNotes", "search failed", it) }
            }
            val done = java.util.concurrent.CountDownLatch(1)
            Store.read(page.id, { it.run() }) { content ->
                content?.texts?.forEach { box ->
                    val ranges = findAll(box.text, query)
                    if (ranges.isNotEmpty()) here += TextItem(box).found(ranges)
                }
                done.countDown()
            }
            done.await()
            if (start < 0 && i >= first && here.isNotEmpty()) start = found.size
            here.sortBy { it.top }
            found += here.map { Hit(page.id, it) }
        }
        ui.post {
            if (mine != request) return@post
            hits = found
            at = maxOf(start, 0)
            scanned = found.isEmpty() && pdfPages > 0 && textPages == 0
            show()
        }
    }

    private fun step(by: Int) {
        if (hits.isEmpty()) return
        at = Math.floorMod(at + by, hits.size)
        show()
    }

    private fun show() {
        val current = hits.getOrNull(at)
        count.text = if (current == null) activity.getString(if (scanned) R.string.no_text else R.string.no_results)
        else activity.getString(R.string.page_of, at + 1, hits.size)
        canvas.showFinds(hits.groupBy({ it.page }, { it.rect }), current?.let { it.page to it.rect })
    }
}
