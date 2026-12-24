/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import app.penable.core.Entry
import app.penable.core.Journal
import app.penable.core.Page
import app.penable.core.PdfRef
import app.penable.core.findAll
import app.penable.core.snippet
import java.util.concurrent.Executors

const val EXTRA_QUERY = "query"
private const val LIMIT = 300
private const val SAVE_SHARE = 21

private enum class Scope(val label: Int) {
    ALL(R.string.everything), NAMES(R.string.names), TYPED(R.string.typed_text), PDF(R.string.pdf_text)
}

/**
 * Search of every notebook: names, typed boxes (and picture descriptions) and the
 * text of PDF pages. Handwriting is not read.
 */
class SearchActivity : Activity() {
    /** A name that matches, a page that does, or ([line] null) the notebook the pages below it are in. */
    private class Hit(val entry: Entry, val page: Page?, val where: String, val line: CharSequence?)

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var request = 0
    private var scope = Scope.ALL
    private var rows = listOf<Hit>()
    private lateinit var field: EditText
    private lateinit var status: TextView
    private lateinit var chips: LinearLayout
    private val later = Runnable { run() }
    private val sharing by lazy { ShareSheet(this, SAVE_SHARE) }
    private val actions by lazy { NoteMenu(this, sharing) { run() } }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) = view(rows[position])
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        field = EditText(this).apply {
            setSingleLine()
            setHint(R.string.search_all)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(12), dp(6))
            addView(button(R.drawable.ic_back, R.string.back) { finish() }, dp(48), dp(48))
            field.background = rounded(SURFACE, 26, LINE)
            field.setPaddingRelative(dp(18), 0, dp(18), 0)
            addView(field, LinearLayout.LayoutParams(0, dp(52), 1f))
            addView(button(R.drawable.ic_close, R.string.clear) { field.text.clear() }, dp(48), dp(48))
        }
        chips = LinearLayout(this).apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        status = text("", 14f, MUTED).apply {
            setPadding(dp(20), dp(8), dp(20), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val list = ListView(this)
        list.divider = android.graphics.drawable.ColorDrawable(0)
        list.dividerHeight = dp(8)
        list.setPadding(dp(20), 0, dp(20), dp(20))
        list.clipToPadding = false
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> open(rows[position]) }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(CHROME)
                addView(bar, -1, -2)
                addView(android.widget.HorizontalScrollView(context).apply { addView(chips) }, -1, -2)
                addView(status, -1, -2)
                addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
                fitSystemBars(this@SearchActivity)
            },
        )
        showChips()
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                ui.removeCallbacks(later)
                ui.postDelayed(later, 250)
            }
        })
        field.requestFocus()
        field.postDelayed({ getSystemService(InputMethodManager::class.java).showSoftInput(field, 0) }, 200)
        status.setText(R.string.not_searched)
    }

    override fun onDestroy() {
        super.onDestroy()
        request++
        worker.shutdown()
    }

    private fun showChips() {
        chips.removeAllViews()
        for (choice in Scope.entries) {
            val chosen = choice == scope
            chips.addView(
                text(getString(choice.label), 15f).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(44)
                    setPadding(dp(16), 0, dp(16), 0)
                    chipLook(this, chosen)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        scope = choice
                        showChips()
                        run()
                    }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) },
            )
        }
    }

    private fun run() {
        ui.removeCallbacks(later)
        if (worker.isShutdown) return
        val query = field.text.toString().trim()
        val mine = ++request
        val wanted = scope
        rows = emptyList()
        adapter.notifyDataSetChanged()
        status.visibility = View.VISIBLE
        if (query.isEmpty()) return status.setText(R.string.not_searched)
        status.setText(R.string.searching)
        worker.execute { look(query, wanted, mine) }
    }

    private fun marked(line: String, range: IntRange) = SpannableString(line).apply {
        setSpan(BackgroundColorSpan(0xFFCDE8A6.toInt()), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(android.text.style.ForegroundColorSpan(ON_PAGE), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun look(query: String, wanted: Scope, mine: Int) {
        val library = Store.library
        val entries = library.all()
        val found = mutableListOf<Hit>()
        var shown = 0L
        fun publish(finished: Boolean) {
            val copy = found.toList()
            ui.post {
                if (mine != request) return@post
                rows = copy
                adapter.notifyDataSetChanged()
                if (!finished) return@post
                status.visibility = if (copy.isEmpty()) View.VISIBLE else View.GONE
                status.setText(R.string.no_results)
            }
        }
        fun place(e: Entry) = library.path(e.parent).joinToString(" / ") { it.name }.ifEmpty { getString(R.string.my_notes) }

        if (wanted == Scope.ALL || wanted == Scope.NAMES) {
            entries.forEach { e ->
                findAll(e.name, query).firstOrNull()?.let { found += Hit(e, null, place(e), marked(e.name, it)) }
            }
            publish(false)
        }
        if (wanted == Scope.NAMES) return publish(true)
        for (entry in entries.filter { !it.isFolder }.sortedByDescending { it.modified }) {
            var headed = false
            for ((i, page) in entry.pages.toList().withIndex()) {
                if (mine != request || found.size >= LIMIT) return publish(true)
                val number = getString(R.string.page_number, i + 1)
                fun consider(text: String, kind: Int, extracted: Boolean) {
                    val first = findAll(text, query, extracted).firstOrNull() ?: return
                    // Only the paragraph it is in, so that its direction reads right.
                    val from = text.lastIndexOf('\n', first.first) + 1
                    val to = text.indexOf('\n', first.last).let { if (it < 0) text.length else it }
                    val (line, range) = snippet(text.substring(from, to), first.first - from..first.last - from)
                    if (!headed) found += Hit(entry, null, place(entry), null)
                    headed = true
                    found += Hit(entry, page, "$number · ${getString(kind)}", marked(line, range))
                }
                runCatching {
                    if (wanted != Scope.PDF) {
                        val boxes = Store.onDisk { Journal(library.pageFile(page.id)).peekTexts() }
                        consider(boxes.joinToString("\n") { it.text }, R.string.typed_text, false)
                    }
                    val ref = page.pdf
                    if (ref != null && wanted != Scope.TYPED) consider(pdfText(ref), R.string.pdf_text, true)
                }.onFailure { Log.w("Penable", "page not searched: $it") }
                if (System.currentTimeMillis() - shown > 300) {
                    shown = System.currentTimeMillis()
                    publish(false)
                }
            }
        }
        publish(true)
    }

    /** Reading a PDF page is slow the first time, so its words are kept. A stored PDF never changes. */
    private fun pdfText(ref: PdfRef): String {
        val kept = Store.library.wordsFile(ref)!!
        if (kept.isFile) return kept.readText()
        val text = Pdf.words(ref)
        val temp = java.io.File(kept.path + ".tmp")
        temp.writeText(text)
        temp.renameTo(kept)
        return text
    }

    private fun view(hit: Hit): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        // The three dots are focusable, which would otherwise stop the row's own tap from opening the note.
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val page = hit.page
        if (page != null) {
            setPadding(dp(12), dp(12), dp(16), dp(12))
            background = rounded(SURFACE, 14, LINE)
            addView(picture(page), LinearLayout.LayoutParams(dp(64), dp(84)).apply { marginEnd = dp(16) })
        } else setPadding(dp(4), dp(if (hit.line == null) 12 else 4), 0, dp(4))
        if (page == null && hit.line != null) addView(if (hit.entry.isFolder) ImageView(context).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = android.content.res.ColorStateList.valueOf(MUTED)
            setPadding(dp(12), 0, dp(12), 0)
        } else picture(hit.entry.pages.firstOrNull(), hit.entry.cover, 5), LinearLayout.LayoutParams(dp(48), dp(62)).apply { marginEnd = dp(16) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (page == null) addView(text(hit.line ?: hit.entry.name, 16f, INK, true))
            addView(text(if (page == null && hit.entry.isFolder) "${getString(R.string.folder)} · ${hit.where}" else hit.where, 13f, MUTED))
            if (page != null) addView(text(hit.line!!, 15f).apply {
                textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                maxLines = 3
            }, -1, -2)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (page != null) return@apply
        if (hit.entry.pinned) addView(
            ImageView(context).apply { setImageResource(R.drawable.ic_pin); contentDescription = getString(R.string.pinned) },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(4) },
        )
        addView(button(R.drawable.ic_more, R.string.more) { actions.show(hit.entry, it) }, dp(48), dp(48))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SAVE_SHARE) sharing.save(data?.data.takeIf { resultCode == RESULT_OK })
    }

    private fun open(hit: Hit) {
        if (hit.entry.isFolder) {
            getSharedPreferences("library", MODE_PRIVATE).edit().putLong("folder", hit.entry.id).apply()
            startActivity(Intent(this, LibraryActivity::class.java).putExtra(EXTRA_NOTEBOOK, hit.entry.id)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            return
        }
        val intent = Intent(this, EditorActivity::class.java).putExtra(EXTRA_NOTEBOOK, hit.entry.id)
        hit.page?.let { intent.putExtra(EXTRA_PAGE, it.id).putExtra(EXTRA_QUERY, field.text.toString().trim()) }
        startActivity(intent)
    }
}
