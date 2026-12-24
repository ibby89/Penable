/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import android.content.res.ColorStateList
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import app.penable.core.Page
import app.penable.core.pdf.Contents
import app.penable.core.pdf.PdfFile

/** The narrowest a page is shown. */
private const val PAGE_DP = 156

/**
 * Every page of a notebook. Tap to open. Long press selects, then taps add and
 * remove pages; dragging a selected page onto another moves the selection there.
 */
class PagesActivity : Activity() {
    private var notebook = 0L
    private val selected = LinkedHashSet<Long>()
    private lateinit var bar: LinearLayout
    /** Actions that only make sense for a single page. */
    private val single = mutableListOf<View>()
    private lateinit var paperAction: View
    private var current = 0L
    private lateinit var grid: GridView
    private lateinit var actions: View
    private val back = Back(this) { clear() }

    private val pages: List<Page> get() = Store.library.get(notebook)?.pages?.toList().orEmpty()
    private enum class Tab { PAGES, CONTENTS, BOOKMARKS }
    /** Entries of the imported PDFs' own tables of contents, with the page each leads to. */
    private var contents = listOf<Pair<Contents, Long>>()
    private lateinit var contentsList: ListView
    private var tab = Tab.PAGES
    private lateinit var tabs: LinearLayout
    private lateinit var empty: TextView
    /** The pages the grid shows: all of them, or those bookmarked. */
    private var shown = listOf<Page>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        notebook = intent.getLongExtra(EXTRA_NOTEBOOK, 0)
        current = intent.getLongExtra(EXTRA_PAGE, 0)
        if (Store.library.get(notebook) == null) return finish()

        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(12), 0)
        }
        grid = GridView(this).apply {
            columnWidth = dp(PAGE_DP)
            numColumns = GridView.AUTO_FIT
            horizontalSpacing = dp(16)
            verticalSpacing = dp(16)
            setPadding(dp(24), dp(12), dp(24), dp(96))
            clipToPadding = false
            selector = rounded(0, 0)
            adapter = PageAdapter()
        }
        actions = HorizontalScrollView(this).apply {
            background = rounded(SURFACE, 28, LINE)
            elevation = dp(6).toFloat()
            isHorizontalScrollBarEnabled = false
            addView(
                LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), 0, dp(8), 0)
                    single += action(R.string.insert_before) { insert(0) }
                    single += action(R.string.insert_after) { insert(1) }
                    action(R.string.duplicate) { duplicate() }
                    paperAction = action(R.string.change_paper) { paper() }
                    action(R.string.delete, DANGER) { delete() }
                },
            )
            visibility = View.GONE
        }
        tabs = LinearLayout(this).apply { setPadding(dp(24), dp(4), dp(24), dp(4)) }
        empty = text(getString(R.string.no_bookmarks), 15f, MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(48), dp(32), 0)
            visibility = View.GONE
        }
        contentsList = ListView(this).apply {
            adapter = ContentsAdapter()
            visibility = View.GONE
        }
        showTabs()
        readContents()
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(CHROME)
                addView(bar, LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(dp(12), dp(8), dp(12), dp(4)) })
                addView(tabs, -1, dp(52))
                addView(
                    FrameLayout(context).apply {
                        addView(grid)
                        addView(contentsList)
                        addView(empty)
                        // Over the pages, so that they stay where they are when it comes.
                        addView(actions, FrameLayout.LayoutParams(-2, dp(56), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                            .apply { setMargins(dp(16), 0, dp(16), dp(20)) })
                    },
                    LinearLayout.LayoutParams(-1, 0, 1f),
                )
                fitSystemBars(this@PagesActivity)
            },
        )
        refresh()
        grid.setSelection(pages.indexOfFirst { it.id == current }.coerceAtLeast(0))
    }

    private fun LinearLayout.action(label: Int, color: Int = INK, run: () -> Unit): View {
        val view = text(getString(label), 15f, color).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { run() }
        }
        addView(view, -2, dp(48))
        return view
    }

    private fun toggle(page: Long) {
        if (!selected.remove(page)) selected += page
        refresh()
    }

    private fun clear() {
        selected.clear()
        refresh()
    }

    private fun showBar() {
        val picking = selected.isNotEmpty()
        bar.removeAllViews()
        bar.background = if (picking) rounded(TINT, 16) else null
        bar.addView(
            if (picking) button(R.drawable.ic_close, R.string.cancel) { clear() }
            else button(R.drawable.ic_back, R.string.back) { finish() },
            dp(48), dp(48),
        )
        val title = if (picking) getString(R.string.selected_count, selected.size)
        else Store.library.get(notebook)?.name.orEmpty()
        bar.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, dp(8), 0)
                addView(text(title, if (picking) 18f else 22f, bold = true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                if (!picking) addView(text(resources.getQuantityString(R.plurals.pages, pages.size, pages.size), 13f, MUTED))
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        if (picking && !selected.containsAll(shown.map { it.id })) {
            bar.addView(
                button(R.drawable.ic_select_all, R.string.select_all) {
                    selected += shown.map { it.id }
                    refresh()
                },
                dp(48), dp(48),
            )
        }
    }

    private fun refresh() {
        selected.retainAll(pages.mapTo(HashSet()) { it.id })
        shown = if (tab == Tab.BOOKMARKS) pages.filter { it.bookmark != null } else pages
        showBar()
        actions.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        single.forEach { it.visibility = if (selected.size == 1) View.VISIBLE else View.GONE }
        paperAction.visibility =
            if (pages.any { it.id in selected && it.pdf == null }) View.VISIBLE else View.GONE
        back.set(selected.isNotEmpty())
        (grid.adapter as BaseAdapter).notifyDataSetChanged()
        (contentsList.adapter as BaseAdapter).notifyDataSetChanged()
        grid.visibility = if (tab != Tab.CONTENTS) View.VISIBLE else View.GONE
        empty.visibility = if (tab == Tab.BOOKMARKS && shown.isEmpty()) View.VISIBLE else View.GONE
        contentsList.visibility = if (tab == Tab.CONTENTS) View.VISIBLE else View.GONE
    }

    private fun showTabs() {
        tabs.removeAllViews()
        val shown = listOfNotNull(
            Tab.PAGES to R.string.all_pages,
            (Tab.CONTENTS to R.string.contents).takeIf { contents.isNotEmpty() },
            Tab.BOOKMARKS to R.string.bookmarks,
        )
        for ((value, label) in shown) {
            tabs.addView(
                text(getString(label), 15f).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(16), 0, dp(16), 0)
                    chipLook(this, tab == value)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        tab = value
                        showTabs()
                        clear()
                    }
                },
                LinearLayout.LayoutParams(-2, -1).apply { marginEnd = dp(8) },
            )
        }
    }

    /** Reading a large PDF takes a moment, so the tab appears when it is done. */
    private fun readContents() {
        val all = pages
        val documents = all.mapNotNull { it.pdf?.doc }.distinct()
        if (documents.isEmpty()) return
        kotlin.concurrent.thread {
            val found = documents.flatMap { doc ->
                val entries = runCatching { PdfFile.open(Store.library.pdfFile(doc)).contents() }
                    .getOrElse { emptyList() }
                entries.mapNotNull { entry ->
                    all.firstOrNull { it.pdf?.doc == doc && it.pdf.index == entry.page }?.let { entry to it.id }
                }
            }
            runOnUiThread {
                if (isDestroyed || found.isEmpty()) return@runOnUiThread
                contents = found
                showTabs()
                refresh()
            }
        }
    }

    private inner class ContentsAdapter : BaseAdapter() {
        override fun getCount() = contents.size
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val (entry, page) = contents[position]
            val number = pages.indexOfFirst { it.id == page } + 1
            return LinearLayout(parent.context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPaddingRelative(dp(32 + 20 * minOf(entry.level, 5)), dp(8), dp(32), dp(8))
                addView(
                    text(entry.title, 16f, bold = entry.level == 0).apply {
                        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                if (number > 0) addView(text(number.toString(), 14f, MUTED))
                setOnClickListener { open(page) }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("OVERRIDE_DEPRECATION")
    @android.annotation.SuppressLint("GestureBackNavigation") // Back handles Android 13 and later
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back.handle()) super.onBackPressed()
    }

    private fun open(page: Long) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_PAGE, page))
        finish()
    }

    private fun insert(offset: Int) {
        val i = pages.indexOfFirst { it.id == selected.singleOrNull() }
        if (i < 0) return
        val like = pages[i]
        Store.change({ addPage(notebook, i + offset, like.paper, like.blankSize) }) { clear() }
    }

    private fun append() {
        val like = pages.lastOrNull() ?: return
        Store.change({ addPage(notebook, Int.MAX_VALUE, like.paper, like.blankSize) }) { refresh() }
    }

    private fun duplicate() {
        val ids = selected.toSet()
        Store.change({ duplicatePages(notebook, ids) }) { clear() }
    }

    private fun paper() {
        val ids = selected.toSet()
        val first = pages.firstOrNull { it.id in ids && it.pdf == null } ?: return
        choosePaper(this, first.paper) { paper ->
            Store.change({ setPaper(notebook, ids, paper) }) { clear() }
        }
    }

    private fun delete() {
        val ids = selected.toSet()
        val all = pages
        val i = all.indexOfFirst { it.id in ids }
        if (i < 0) return
        val book = Store.library.get(notebook)?.name.orEmpty()
        val name = if (ids.size == 1) getString(R.string.page_from, i + 1, book)
        else resources.getQuantityString(R.plurals.pages_from, ids.size, ids.size, book)
        AlertDialog.Builder(this)
            .setMessage(resources.getQuantityString(R.plurals.delete_pages_confirm, ids.size, ids.size))
            .setPositiveButton(R.string.delete) { _, _ ->
                Store.change({ deletePages(notebook, ids, name) }) { clear() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private inner class PageAdapter : BaseAdapter() {
        // A page can be added after the last, but not among the bookmarks.
        override fun getCount() = shown.size + if (tab == Tab.PAGES) 1 else 0
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val width = grid.columnWidth.coerceAtLeast(dp(PAGE_DP))
            // The shape of A4. Other pages are fitted in.
            val height = width * 842 / 595
            val cell = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
            }
            if (position >= shown.size) {
                cell.addView(
                    text(getString(R.string.add_page), 15f, CREATE, true).apply {
                        gravity = Gravity.CENTER
                        background = rounded(0, 10, LINE)
                    },
                    width, height,
                )
                cell.setOnClickListener { append() }
                return cell
            }
            val page = shown[position]
            val number = pages.indexOfFirst { it.id == page.id } + 1
            val here = page.id == current
            val on = page.id in selected
            cell.addView(
                FrameLayout(parent.context).apply {
                    val fits = kotlin.math.abs(page.width / page.height * height / width - 1) < 0.08f
                    background = rounded(if (fits) android.graphics.Color.WHITE else TINT, 10)
                    clipToOutline = true
                    addView(PageImage(context, page, whole = true), -1, -1)
                    val marked = on || here && selected.isEmpty()
                    foreground = rounded(0, 10).apply { setStroke(dp(if (marked) 3 else 1), if (marked) ACCENT else LINE) }
                    if (page.bookmark != null) addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_bookmark_filled)
                            imageTintList = ColorStateList.valueOf(ON_PAGE_MARK)
                        },
                        FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { marginEnd = dp(8) },
                    )
                    if (selected.isNotEmpty()) addView(tick(on), tickPlace())
                },
                width, height,
            )
            val named = tab == Tab.BOOKMARKS && !page.bookmark.isNullOrEmpty()
            cell.addView(LinearLayout(parent.context).apply {
                gravity = Gravity.CENTER
                addView(
                    text(if (named) "$number · ${page.bookmark}" else number.toString(), 14f, if (here) ON_ACCENT else MUTED, here).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(dp(10), dp(2), dp(10), dp(2))
                        if (here) background = rounded(ACCENT, 12)
                    },
                )
                if (tab == Tab.BOOKMARKS && selected.isEmpty()) addView(
                    button(R.drawable.ic_rename, R.string.rename) {
                        editBookmark(this@PagesActivity, page.bookmark) { new ->
                            Store.change({ bookmark(notebook, page.id, new) }) { refresh() }
                        }
                    },
                    dp(44), dp(44),
                )
            }, LinearLayout.LayoutParams(width, -2).apply { topMargin = dp(6) })
            cell.contentDescription = getString(R.string.page_number, number)
            cell.isSelected = on
            cell.setOnClickListener { if (selected.isEmpty()) open(page.id) else toggle(page.id) }
            cell.setOnLongClickListener {
                it.startDragAndDrop(ClipData.newPlainText("", ""), View.DragShadowBuilder(it), page.id, 0)
                selected += page.id
                refresh()
                true
            }
            cell.setOnDragListener { v, event ->
                val dragged = event.localState as? Long ?: return@setOnDragListener false
                when (event.action) {
                    DragEvent.ACTION_DRAG_ENTERED -> v.alpha = 0.5f
                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> v.alpha = 1f
                    DragEvent.ACTION_DROP -> {
                        val ids = selected + dragged
                        if (page.id !in ids) Store.change({ movePages(notebook, ids, page.id) }) { clear() }
                    }
                }
                true
            }
            return cell
        }
    }
}
