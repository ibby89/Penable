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
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import app.reanotes.core.Page

/**
 * Every page of a notebook. Tap to open; long press selects, and dragging the
 * selected page onto another moves it there.
 */
class PagesActivity : Activity() {
    private var notebook = 0L
    private var selected = 0L
    private var current = 0L
    private lateinit var grid: GridView
    private lateinit var actions: View
    private val back = Back(this) { select(0) }

    private val pages: List<Page> get() = Store.library.get(notebook)?.pages?.toList().orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        notebook = intent.getLongExtra(EXTRA_NOTEBOOK, 0)
        current = intent.getLongExtra(EXTRA_PAGE, 0)
        val book = Store.library.get(notebook) ?: return finish()

        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(12), 0)
            addView(button(R.drawable.ic_back, R.string.back) { finish() }, dp(48), dp(48))
            addView(text(book.name, 20f, bold = true).apply { maxLines = 1 })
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
                    action(R.string.insert_before) { insert(0) }
                    action(R.string.insert_after) { insert(1) }
                    action(R.string.duplicate) { duplicate() }
                    action(R.string.change_paper) { paper() }
                    action(R.string.delete_page, DANGER) { delete() }
                },
            )
            visibility = View.GONE
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(bar, -1, dp(56))
                addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(actions, -1, dp(64))
                fitSystemBars(this@PagesActivity)
            },
        )
        grid.setSelection(pages.indexOfFirst { it.id == current }.coerceAtLeast(0))
    }

    private fun LinearLayout.action(label: Int, color: Int = INK, run: () -> Unit) {
        addView(
            text(getString(label), 15f, color).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { run() }
            },
            -2, dp(48),
        )
    }

    private fun select(page: Long) {
        selected = page
        actions.visibility = if (page == 0L) View.GONE else View.VISIBLE
        back.set(page != 0L)
        refresh()
    }

    private fun refresh() = (grid.adapter as BaseAdapter).notifyDataSetChanged()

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
        val i = pages.indexOfFirst { it.id == selected }
        if (i < 0) return
        val like = pages[i]
        Store.change({ addPage(notebook, i + offset, like.paper, like.size) }) { select(0) }
    }

    private fun append() {
        val like = pages.lastOrNull() ?: return
        Store.change({ addPage(notebook, Int.MAX_VALUE, like.paper, like.size) }) { refresh() }
    }

    private fun duplicate() {
        val page = selected
        Store.change({ duplicatePage(notebook, page) }) { select(0) }
    }

    private fun paper() {
        val page = pages.firstOrNull { it.id == selected } ?: return
        choosePaper(this, page.paper) { paper ->
            Store.change({ setPaper(notebook, page.id, paper) }) { select(0) }
        }
    }

    private fun delete() {
        val i = pages.indexOfFirst { it.id == selected }
        if (i < 0) return
        val page = selected
        val name = getString(R.string.page_from, i + 1, Store.library.get(notebook)?.name.orEmpty())
        AlertDialog.Builder(this)
            .setMessage(R.string.delete_page_confirm)
            .setPositiveButton(R.string.delete_page) { _, _ ->
                Store.change({ deletePage(notebook, page, name) }) { select(0) }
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
                    text(getString(R.string.add_page), 15f, ACCENT).apply {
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
                ).apply { if (page.id == selected) setStroke(dp(3), ACCENT) }
            }
            Thumbs.into(image, page, width)
            cell.addView(image, width, height)
            cell.addView(text((position + 1).toString(), 13f))
            cell.contentDescription = getString(R.string.page_number, position + 1)
            cell.isSelected = page.id == selected
            cell.setOnClickListener { if (selected == 0L) open(page.id) else select(page.id) }
            cell.setOnLongClickListener {
                it.startDragAndDrop(ClipData.newPlainText("", ""), View.DragShadowBuilder(it), page.id, 0)
                select(page.id)
                true
            }
            cell.setOnDragListener { v, event ->
                val dragged = event.localState as? Long ?: return@setOnDragListener false
                when (event.action) {
                    DragEvent.ACTION_DRAG_ENTERED -> v.alpha = 0.5f
                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> v.alpha = 1f
                    DragEvent.ACTION_DROP -> {
                        val now = pages
                        val from = now.indexOfFirst { it.id == dragged }
                        val to = now.indexOfFirst { it.id == page.id }
                        if (from != to) Store.change({ movePage(notebook, from, to) }) { select(0) }
                    }
                }
                true
            }
            return cell
        }
    }
}
