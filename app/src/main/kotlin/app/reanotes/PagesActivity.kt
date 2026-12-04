/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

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
import app.reanotes.core.Page
import app.reanotes.core.pdf.Contents
import app.reanotes.core.pdf.PdfFile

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
    private lateinit var list: ListView
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        notebook = intent.getLongExtra(EXTRA_NOTEBOOK, 0)
        current = intent.getLongExtra(EXTRA_PAGE, 0)
        if (Store.library.get(notebook) == null) return finish()

        bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(12), 0)
        }
        grid = GridView(this).apply {
            columnWidth = dp(150)
            numColumns = GridView.AUTO_FIT
            horizontalSpacing = dp(16)
            verticalSpacing = dp(16)
            setPadding(dp(24), dp(12), dp(24), dp(24))
            clipToPadding = false
            selector = rounded(0, 0)
            adapter = PageAdapter()
        }
        actions = HorizontalScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(CHROME)
            addView(
                LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    single += action(R.string.insert_before) { insert(0) }
                    single += action(R.string.insert_after) { insert(1) }
                    action(R.string.duplicate) { duplicate() }
                    paperAction = action(R.string.change_paper) { paper() }
                    action(R.string.delete, DANGER) { delete() }
                },
            )
            visibility = View.GONE
        }
        tabs = LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), dp(4)) }
        list = ListView(this).apply {
            adapter = BookmarkAdapter()
            visibility = View.GONE
        }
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
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(bar, -1, dp(56))
                addView(tabs, -1, dp(52))
                addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(contentsList, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(actions, -1, dp(64))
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
        bar.setBackgroundColor(if (picking) TINT else 0)
        bar.addView(
            if (picking) button(R.drawable.ic_close, R.string.cancel) { clear() }
            else button(R.drawable.ic_back, R.string.back) { finish() },
            dp(48), dp(48),
        )
        val title = if (picking) getString(R.string.selected_count, selected.size)
        else Store.library.get(notebook)?.name.orEmpty()
        bar.addView(
            text(title, if (picking) 18f else 20f, bold = true).apply { maxLines = 1 },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        if (picking && selected.size < pages.size) {
            bar.addView(
                button(R.drawable.ic_select_all, R.string.select_all) {
                    selected += pages.map { it.id }
                    refresh()
                },
                dp(48), dp(48),
            )
        }
    }

    private fun refresh() {
        selected.retainAll(pages.mapTo(HashSet()) { it.id })
        showBar()
        actions.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        single.forEach { it.visibility = if (selected.size == 1) View.VISIBLE else View.GONE }
        paperAction.visibility =
            if (pages.any { it.id in selected && it.pdf == null }) View.VISIBLE else View.GONE
        back.set(selected.isNotEmpty())
        (grid.adapter as BaseAdapter).notifyDataSetChanged()
        (list.adapter as BaseAdapter).notifyDataSetChanged()
        val none = tab == Tab.BOOKMARKS && marked().isEmpty()
        grid.visibility = if (tab == Tab.PAGES) View.VISIBLE else View.GONE
        list.visibility = if (tab == Tab.BOOKMARKS && !none) View.VISIBLE else View.GONE
        empty.visibility = if (none) View.VISIBLE else View.GONE
        (contentsList.adapter as BaseAdapter).notifyDataSetChanged()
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
                text(getString(label), 15f, if (tab == value) ACCENT else INK).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(16), 0, dp(16), 0)
                    if (tab == value) background = rounded(TINT, 12)
                    isSelected = tab == value
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        tab = value
                        showTabs()
                        clear()
                    }
                },
                -2, -1,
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
                setPaddingRelative(dp(24 + 20 * minOf(entry.level, 5)), dp(8), dp(24), dp(8))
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

    /** Bookmarked pages with their places in the notebook. */
    private fun marked() = pages.withIndex().filter { it.value.bookmark != null }

    private inner class BookmarkAdapter : BaseAdapter() {
        override fun getCount() = marked().size
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val (index, page) = marked()[position]
            val number = getString(R.string.page_number, index + 1)
            val name = page.bookmark.orEmpty()
            return LinearLayout(parent.context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(8), dp(12), dp(8))
                val image = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = rounded(0xFFFFFFFF.toInt(), 4, LINE)
                }
                Thumbs.into(image, page, dp(48))
                addView(image, dp(48), dp(64))
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(16), 0, dp(8), 0)
                        addView(text(name.ifEmpty { number }, 16f).apply { maxLines = 2 })
                        if (name.isNotEmpty()) addView(text(number, 13f, MUTED))
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                // Not focusable, so that the row itself can still be tapped.
                addView(
                    button(R.drawable.ic_more, R.string.rename) {
                        editBookmark(this@PagesActivity, page.bookmark) { new ->
                            Store.change({ bookmark(notebook, page.id, new) }) { refresh() }
                        }
                    }.apply { isFocusable = false },
                    dp(48), dp(48),
                )
                setOnClickListener { open(page.id) }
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
        override fun getCount() = pages.size + 1
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val all = pages
            val width = grid.columnWidth.coerceAtLeast(dp(150))
            val height = dp(226)
            val cell = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
            }
            if (position >= all.size) {
                cell.addView(
                    text(getString(R.string.add_page), 15f, CREATE).apply {
                        gravity = Gravity.CENTER
                        background = rounded(0, 6, LINE)
                    },
                    width, height,
                )
                cell.setOnClickListener { append() }
                return cell
            }
            val page = all[position]
            val image = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = rounded(
                    0xFFFFFFFF.toInt(), 6, if (page.id == current) ACCENT else LINE,
                ).apply { if (page.id in selected) setStroke(dp(3), ACCENT) }
            }
            Thumbs.into(image, page, width)
            cell.addView(
                FrameLayout(parent.context).apply {
                    addView(image, -1, -1)
                    if (page.bookmark != null) {
                        addView(
                            ImageView(context).apply {
                                setImageResource(R.drawable.ic_bookmark_filled)
                                imageTintList = ColorStateList.valueOf(ACCENT)
                            },
                            FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END)
                                .apply { marginEnd = dp(8) },
                        )
                    }
                },
                width, height,
            )
            cell.addView(text((position + 1).toString(), 13f))
            cell.contentDescription = getString(R.string.page_number, position + 1)
            cell.isSelected = page.id in selected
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
