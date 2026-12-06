/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.widget.Toast
import android.net.Uri
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import app.reanotes.core.Entry
import app.reanotes.core.KEEP_DELETED_MS
import app.reanotes.core.Page
import app.reanotes.core.ROOT
import app.reanotes.core.Sort
import java.text.Collator

/** Where the list shows Recently deleted instead of a folder. */
private const val BIN = -1L
/** Where it shows the bookmarked pages of every notebook. */
private const val BOOKMARKED = -2L
/** Wide enough for the side panel: a small tablet held upright is. */
private const val SIDEBAR_FROM_DP = 700
private const val RAIL_DP = 64

/** One line of the list. */
private const val PICK_PDF = 2
private const val SAVE_SHARE = 20
private const val PICK_NOTES = 21
private const val PICK_NOTABILITY = 22

private sealed class Row {
    class Heading(val label: Int) : Row()
    object Columns : Row()
    class Folders(val entries: List<Entry>) : Row()
    class Books(val entries: List<Entry>) : Row()
    class Line(val entry: Entry) : Row()
    class Empty(val label: Int) : Row()
    class Mark(val entry: Entry, val page: Page, val number: Int) : Row()
}

/**
 * Folders and notebooks, as a grid or a list. One tap opens; a long press
 * selects (and can be dragged onto a folder or a name in the path to move it).
 */
class LibraryActivity : Activity() {
    private val library get() = Store.library
    private val prefs by lazy { getSharedPreferences("library", MODE_PRIVATE) }
    private val back = Back(this) { goBack() }

    private var folder = ROOT
    private var grid = true
    private var sort = Sort.NAME
    private var reverse = false
    private val selected = LinkedHashSet<Long>()
    /** Where each folder had been scrolled to: first row and its offset. */
    private val scrolled = HashMap<Long, Pair<Int, Int>>()

    private lateinit var header: LinearLayout
    private lateinit var crumbs: LinearLayout
    private lateinit var list: ListView
    private lateinit var add: TextView
    private var sidebar: LinearLayout? = null
    /** The side panel closed to a strip of icons, the app's own still at the top. */
    private var closed = false
    private var rows = listOf<Row>()
    private var columns = 3

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) = view(rows[position])
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        grid = prefs.getBoolean("grid", true)
        sort = Sort.entries.getOrElse(prefs.getInt("sort", 0)) { Sort.NAME }
        reverse = prefs.getBoolean("reverse", false)
        closed = prefs.getBoolean("panelClosed", false)
        folder = prefs.getLong("folder", ROOT)
        if (folder > 0 && library.get(folder)?.deleted != 0L) folder = ROOT
        build()
        // Reopening the app returns to the notebook that was left open.
        val open = prefs.getLong("open", 0)
        if (savedInstanceState == null && !receive(intent) &&
            library.get(open)?.deleted == 0L
        ) openNotebook(open, null)
    }

    private val sharing by lazy { ShareSheet(this, SAVE_SHARE) }

    override fun onKeyShortcut(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode != android.view.KeyEvent.KEYCODE_F) return super.onKeyShortcut(keyCode, event)
        startActivity(Intent(this, SearchActivity::class.java))
        return true
    }

    override fun onStop() {
        super.onStop()
        Backups.automatic(this)
    }

    override fun onStart() {
        super.onStart()
        // Names, covers and dates may have changed while a notebook was open.
        Store.change({}) { show() }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // An import still running, if this screen was rebuilt under it.
        NotabilityImport.attach(this, { openNotebook(it, null) }) { show() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        build()
        show()
    }

    private fun build() {
        val wide = resources.configuration.screenWidthDp >= SIDEBAR_FROM_DP
        val sideDp = when {
            closed -> RAIL_DP
            resources.configuration.screenWidthDp >= 840 -> 264
            else -> 216
        }
        val contentDp = resources.configuration.screenWidthDp - if (wide) sideDp else 0
        columns = (contentDp / 180).coerceIn(2, 6)

        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        crumbs = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        list = ListView(this).apply {
            divider = null
            selector = rounded(0, 0)
            itemsCanFocus = true
            clipToPadding = false
            setPadding(dp(16), dp(4), dp(16), dp(96))
        }
        list.adapter = adapter
        add = text(getString(R.string.new_item), 16f, ON_CREATE, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
            background = rounded(CREATE, 30)
            elevation = dp(6).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                NewItemDialog(this@LibraryActivity, folder, ::pickPdf, ::pickNote, ::pickNotes) { id, isFolder ->
                    if (isFolder) enter(id) else {
                        show()
                        openNotebook(id, null)
                    }
                }.show()
            }
        }

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchBar(), LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(dp(24), dp(16), dp(24), dp(4)) })
            addView(header, -1, dp(64))
            addView(android.widget.HorizontalScrollView(context).apply { addView(crumbs) }, -1, -2)
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val content = FrameLayout(this).apply {
            host = this
            addView(main)
            addView(add, FrameLayout.LayoutParams(-2, dp(56), Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(24), dp(24), dp(24), dp(24))
            })
        }
        sidebar = if (wide) LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val edge = dp(if (closed) 8 else 12)
            setPadding(edge, dp(16), edge, dp(12))
        } else null
        setContentView(
            LinearLayout(this).apply {
                setBackgroundColor(CHROME)
                sidebar?.let {
                    addView(it, dp(sideDp), -1)
                    addView(View(context).apply { setBackgroundColor(LINE) }, 1, -1)
                }
                addView(content, LinearLayout.LayoutParams(0, -1, 1f))
                fitSystemBars(this@LibraryActivity)
            },
        )
    }

    private var host: FrameLayout? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        PenSetup.offer(this, event, host)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        PenSetup.offer(this, event, host)
        return super.dispatchGenericMotionEvent(event)
    }

    private fun togglePanel() {
        closed = !closed
        prefs.edit().putBoolean("panelClosed", closed).apply()
        build()
        show()
    }

    /** The closed panel: the app's icon opens it again; the main places stay one tap away. */
    private fun showRail(side: LinearLayout) {
        fun icon(icon: Int, label: Int, here: Boolean, run: () -> Unit) = button(icon, label) { run() }.also {
            it.isSelected = here
            if (here) it.background = rounded(TINT, 12)
            side.addView(it, -1, dp(48))
        }
        side.addView(ImageButton(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = null
            contentDescription = getString(R.string.show_panel)
            tooltipText = contentDescription
            setOnClickListener { togglePanel() }
        }, -1, dp(48))
        side.addView(View(this), -1, dp(12))
        acceptDrop(icon(R.drawable.ic_home, R.string.my_notes, folder == ROOT) { enter(ROOT) }, ROOT)
        icon(R.drawable.ic_bookmark, R.string.bookmarks, folder == BOOKMARKED) { enter(BOOKMARKED) }
        // Folders open the panel, where they are listed by name.
        icon(R.drawable.ic_folder, R.string.folders, folder > 0) { togglePanel() }
        side.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        icon(R.drawable.ic_trash, R.string.recently_deleted, folder == BIN) { enter(BIN) }
        icon(R.drawable.ic_settings, R.string.settings, false) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    /** Looks like a field, and is the way into search. */
    private fun searchBar() = text(getString(R.string.search_all), 15f, MUTED).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(18), 0, dp(18), 0)
        background = rounded(SURFACE, 26, LINE)
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
        compoundDrawableTintList = ColorStateList.valueOf(MUTED)
        compoundDrawablePadding = dp(12)
        isClickable = true
        isFocusable = true
        setOnClickListener { startActivity(Intent(this@LibraryActivity, SearchActivity::class.java)) }
    }

    // Importing

    private fun pickPdf() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("application/pdf")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION")
        startActivityForResult(pick, PICK_PDF)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SAVE_SHARE) sharing.save(data?.data.takeIf { resultCode == RESULT_OK })
        if (requestCode == PICK_NOTES && resultCode == RESULT_OK) data?.data?.let(::receiveNotes)
        if (requestCode == PICK_NOTABILITY && resultCode == RESULT_OK && data != null) {
            val many = data.clipData
            val uris = if (many != null) List(many.itemCount) { many.getItemAt(it).uri } else listOfNotNull(data.data)
            Toast.makeText(this, R.string.importing, Toast.LENGTH_SHORT).show()
            NotabilityImport.run(this, uris, folder.coerceAtLeast(ROOT), { openNotebook(it, null) }) { show() }
        }
        if (requestCode != PICK_PDF || resultCode != RESULT_OK || data == null) return
        val many = data.clipData
        import(if (many != null) List(many.itemCount) { many.getItemAt(it).uri } else listOfNotNull(data.data))
    }

    private fun pickNote() {
        // No registered type: the file's contents decide whether it is a note.
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION")
        startActivityForResult(pick, PICK_NOTABILITY)
    }

    private fun pickNotes() {
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_NOTES,
        )
    }

    private fun receiveNotes(uri: Uri) = openNotesFile(this, uri, folder.coerceAtLeast(ROOT), backup = false) { show() }

    /** One file is opened at once; several are listed in the folder. */
    private fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        Toast.makeText(this, R.string.importing, Toast.LENGTH_SHORT).show()
        PdfImport(this, folder.coerceAtLeast(ROOT)) { last ->
            show()
            if (uris.size == 1 && last != null) openNotebook(last, null)
        }.run(uris)
    }

    /** A PDF sent or opened from another app. */
    private fun receive(intent: Intent): Boolean {
        @Suppress("DEPRECATION")
        val uris = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        // Only content another app has granted, never a path into our own files.
        }.filter { it.scheme == "content" }
        // Not again if the system recreates the screen.
        intent.action = null
        // The file's own first bytes say what it is, whatever the sender called it.
        if (uris.size != 1) import(uris) else Backups.inspect(this, uris[0]) { locked ->
            if (locked == null) import(uris) else receiveNotes(uris[0])
        }
        return uris.isNotEmpty()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A folder chosen in search.
        intent.getLongExtra(EXTRA_NOTEBOOK, 0).takeIf { it > 0 }?.let(::enter)
        receive(intent)
    }

    // Moving about

    private fun enter(to: Long) {
        if (list.childCount > 0) scrolled[folder] = list.firstVisiblePosition to list.getChildAt(0).top - list.paddingTop
        folder = to
        selected.clear()
        if (to >= 0) prefs.edit().putLong("folder", to).apply()
        show()
        val (row, top) = scrolled[to] ?: (0 to 0)
        list.setSelectionFromTop(row, top)
    }

    private fun goBack() {
        when {
            selected.isNotEmpty() -> {
                selected.clear()
                show()
            }
            folder < 0 -> enter(ROOT)
            folder != ROOT -> enter(library.get(folder)?.parent ?: ROOT)
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("OVERRIDE_DEPRECATION")
    @android.annotation.SuppressLint("GestureBackNavigation") // Back handles Android 13 and later
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back.handle()) super.onBackPressed()
    }

    private fun openNotebook(id: Long, from: View?, page: Long = 0) {
        val intent = Intent(this, EditorActivity::class.java).putExtra(EXTRA_NOTEBOOK, id)
        if (page != 0L) intent.putExtra(EXTRA_PAGE, page)
        // The notebook grows out of its cover.
        val options = from?.let { ActivityOptions.makeScaleUpAnimation(it, 0, 0, it.width, it.height).toBundle() }
        startActivity(intent, options)
    }

    private fun tap(entry: Entry, view: View) {
        when {
            folder == BIN -> askDeleted(entry)
            selected.isNotEmpty() -> toggle(entry.id)
            entry.isFolder -> enter(entry.id)
            else -> openNotebook(entry.id, view)
        }
    }

    private fun toggle(id: Long) {
        if (!selected.remove(id)) selected += id
        show()
    }

    // What is shown

    private fun show() {
        if (folder > 0 && library.get(folder)?.deleted != 0L) folder = ROOT
        selected.retainAll { library.get(it)?.deleted == 0L }
        val entries = when (folder) {
            BIN -> library.deleted()
            BOOKMARKED -> emptyList()
            else -> library.children(folder, sort, reverse)
        }
        rows = if (folder == BOOKMARKED) bookmarked() else buildList {
            when {
                entries.isEmpty() -> add(Row.Empty(if (folder == BIN) R.string.empty_bin else R.string.empty_folder))
                folder == BIN -> entries.forEach { add(Row.Line(it)) }
                !grid -> {
                    add(Row.Columns)
                    entries.forEach { add(Row.Line(it)) }
                }
                else -> {
                    val (folders, books) = entries.partition { it.isFolder }
                    if (folders.isNotEmpty()) {
                        add(Row.Heading(R.string.folders))
                        folders.chunked((columns - 1).coerceAtLeast(2)).forEach { add(Row.Folders(it)) }
                    }
                    if (books.isNotEmpty()) {
                        add(Row.Heading(R.string.notebooks))
                        books.chunked(columns).forEach { add(Row.Books(it)) }
                    }
                }
            }
        }
        adapter.notifyDataSetChanged()
        add.visibility = if (folder < 0 || selected.isNotEmpty()) View.GONE else View.VISIBLE
        showHeader()
        showCrumbs()
        showSidebar()
        back.set(selected.isNotEmpty() || folder != ROOT)
    }

    private fun title() = when (folder) {
        ROOT -> getString(R.string.my_notes)
        BIN -> getString(R.string.recently_deleted)
        BOOKMARKED -> getString(R.string.bookmarks)
        else -> library.get(folder)?.name.orEmpty()
    }

    private fun bookmarked(): List<Row> {
        val books = library.all().filter { !it.isFolder }.sortedWith(compareBy(Collator.getInstance()) { it.name })
        val marks = books.flatMap { book ->
            book.pages.mapIndexedNotNull { i, page -> page.bookmark?.let { Row.Mark(book, page, i + 1) } }
        }
        return marks.ifEmpty { listOf(Row.Empty(R.string.no_bookmarks)) }
    }

    private fun showHeader() {
        header.removeAllViews()
        fun icon(icon: Int, label: Int, run: (View) -> Unit) =
            button(icon, label, run).also { header.addView(it, dp(48), dp(48)) }

        fun titled(value: String, size: Float) = header.addView(
            text(value, size, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(12), 0, dp(8), 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )

        header.setBackgroundColor(if (selected.isEmpty()) 0 else TINT)
        if (selected.isNotEmpty()) {
            icon(R.drawable.ic_close, R.string.cancel) { goBack() }
            titled(getString(R.string.selected_count, selected.size), 18f)
            val here = library.children(folder, sort, reverse).map { it.id }
            if (!selected.containsAll(here)) {
                icon(R.drawable.ic_select_all, R.string.select_all) {
                    selected += here
                    show()
                }
            }
            val one = selected.singleOrNull()?.let { library.get(it) }
            if (one != null) {
                icon(R.drawable.ic_rename, R.string.rename) { rename(one) }
                if (!one.isFolder) icon(R.drawable.ic_palette, R.string.change_cover) { recolour(one) }
                if (!one.isFolder) icon(R.drawable.ic_share, R.string.share) { sharing.show(one.id, one.pages[0].id) }
            }
            icon(R.drawable.ic_move, R.string.move) { chooseFolder() }
            icon(R.drawable.ic_copy, R.string.duplicate) { duplicate() }
            icon(R.drawable.ic_trash, R.string.delete) { delete() }
            return
        }
        if (folder != ROOT) icon(R.drawable.ic_back, R.string.back) { goBack() }
        titled(title(), 28f)
        if (folder < 0) return
        icon(R.drawable.ic_sort, R.string.sort) { anchor ->
            PopupMenu(this, anchor).apply {
                listOf(R.string.sort_name, R.string.sort_modified, R.string.sort_size).forEachIndexed { i, label ->
                    menu.add(label).setOnMenuItemClickListener { sortBy(Sort.entries[i]); true }
                }
                show()
            }
        }
        for ((isGrid, drawable, label) in listOf(
            Triple(true, R.drawable.ic_grid, R.string.grid_view),
            Triple(false, R.drawable.ic_list, R.string.list_view),
        )) {
            val view: ImageButton = icon(drawable, label) {
                grid = isGrid
                prefs.edit().putBoolean("grid", grid).apply()
                show()
            }
            view.isSelected = grid == isGrid
            if (grid == isGrid) {
                view.background = rounded(ACCENT, 12)
                view.imageTintList = ColorStateList.valueOf(ON_ACCENT)
            }
        }
        if (sidebar != null) return
        icon(R.drawable.ic_bookmark, R.string.bookmarks) { enter(BOOKMARKED) }
        icon(R.drawable.ic_trash, R.string.recently_deleted) { enter(BIN) }
        icon(R.drawable.ic_settings, R.string.settings) { startActivity(Intent(this, SettingsActivity::class.java)) }
    }

    /** The same actions as the selection bar, for one note, without selecting it. */
    private fun noteMenu(entry: Entry, anchor: View) {
        PopupMenu(this, anchor).apply {
            fun item(label: Int, run: () -> Unit) = menu.add(label).setOnMenuItemClickListener { run(); true }
            item(R.string.rename) { rename(entry) }
            if (!entry.isFolder) item(R.string.change_cover) { recolour(entry) }
            if (!entry.isFolder) item(R.string.share) { sharing.show(entry.id, entry.pages[0].id) }
            item(R.string.move) { chooseFolder(listOf(entry.id)) }
            item(R.string.duplicate) { duplicate(listOf(entry.id)) }
            item(R.string.delete) { delete(listOf(entry.id)) }
            show()
        }
    }

    /** Choosing the current order again reverses it. */
    private fun sortBy(by: Sort) {
        reverse = by == sort && !reverse
        sort = by
        prefs.edit().putInt("sort", sort.ordinal).putBoolean("reverse", reverse).apply()
        show()
    }

    private fun showCrumbs() {
        crumbs.removeAllViews()
        if (folder <= 0) return
        val path = listOf(ROOT to getString(R.string.my_notes)) + library.path(folder).map { it.id to it.name }
        path.forEachIndexed { i, (id, name) ->
            if (i > 0) crumbs.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron)
                    imageTintList = ColorStateList.valueOf(MUTED)
                },
                dp(16), dp(16),
            )
            val here = i == path.lastIndex
            val crumb = text(name, 14f, if (here) INK else MUTED, here).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
                if (!here) setOnClickListener { enter(id) }
            }
            if (!here) acceptDrop(crumb, id)
            crumbs.addView(crumb, -2, dp(44))
        }
    }

    private fun showSidebar() {
        val side = sidebar ?: return
        val scroll = (side.getChildAt(1) as? ScrollView)?.scrollY ?: 0
        side.removeAllViews()
        if (closed) return showRail(side)
        val counts = library.all().groupingBy { it.parent }.eachCount()
        fun item(into: LinearLayout, label: String, icon: Int, here: Boolean, depth: Int = 0, count: Int? = null, run: () -> Unit): View {
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(12 + 16 * depth), 0, dp(12), 0)
                if (here) background = rounded(TINT, 12)
                isClickable = true
                isFocusable = true
                isSelected = here
                setOnClickListener { run() }
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(if (here) INK else MUTED)
                }, dp(20), dp(20))
                addView(text(label, 15f, bold = here).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPaddingRelative(dp(12), 0, dp(8), 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (count != null) addView(text(count.toString(), 13f, MUTED))
            }
            into.addView(row, -1, dp(48))
            return row
        }
        // The name stays in Latin letters, mark first, in every language.
        val name = LinearLayout(this).apply {
            val rtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL or if (rtl) Gravity.RIGHT else Gravity.LEFT
            setPadding(dp(8), 0, dp(4), 0)
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }, dp(34), dp(34))
            addView(text("Penable", 22f, bold = true).apply { setPadding(dp(10), 0, 0, 0) })
            contentDescription = getString(R.string.hide_panel)
            tooltipText = contentDescription
            isClickable = true
            isFocusable = true
            setOnClickListener { togglePanel() }
        }
        side.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
            addView(name, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(button(R.drawable.ic_back, R.string.hide_panel) { togglePanel() }, dp(40), dp(48))
        }, -1, -2)
        val places = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        acceptDrop(item(places, getString(R.string.my_notes), R.drawable.ic_home, folder == ROOT) { enter(ROOT) }, ROOT)
        item(places, getString(R.string.bookmarks), R.drawable.ic_bookmark, folder == BOOKMARKED) { enter(BOOKMARKED) }
        val folders = library.folders().groupBy { it.parent }
        if (folders.isNotEmpty()) {
            places.addView(text(getString(R.string.folders), 13f, MUTED, true).apply { setPadding(dp(12), dp(16), dp(12), dp(4)) })
        }
        fun branch(parent: Long, depth: Int) {
            folders[parent].orEmpty().sortedWith(compareBy(Collator.getInstance()) { it.name }).forEach {
                val row = item(places, it.name, R.drawable.ic_folder, folder == it.id, depth, counts[it.id] ?: 0) { enter(it.id) }
                acceptDrop(row, it.id)
                if (depth < 6) branch(it.id, depth + 1)
            }
        }
        branch(ROOT, 0)
        side.addView(ScrollView(this).apply {
            addView(places)
            post { scrollTo(0, scroll) }
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        item(side, getString(R.string.recently_deleted), R.drawable.ic_trash, folder == BIN) { enter(BIN) }
        item(side, getString(R.string.settings), R.drawable.ic_settings, false) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun details(entry: Entry): Pair<String, String> {
        val size = if (entry.isFolder) {
            val n = library.count(entry.id)
            resources.getQuantityString(R.plurals.items, n, n)
        } else resources.getQuantityString(R.plurals.pages, entry.pages.size, entry.pages.size)
        val now = System.currentTimeMillis()
        val modified = if (now - entry.modified < DateUtils.MINUTE_IN_MILLIS) getString(R.string.just_now)
        else DateUtils.getRelativeTimeSpanString(entry.modified, now, DateUtils.MINUTE_IN_MILLIS).toString()
        return modified to size
    }

    private fun view(row: Row): View = when (row) {
        is Row.Heading -> text(getString(row.label), 13f, MUTED, true).apply { setPadding(dp(8), dp(14), dp(8), dp(8)) }
        is Row.Empty -> text(getString(row.label), 15f, MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(96), dp(24), dp(24))
        }
        Row.Columns -> columnHeadings()
        is Row.Folders -> cells(row.entries, (columns - 1).coerceAtLeast(2), ::folderCard)
        is Row.Books -> cells(row.entries, columns, ::bookCard)
        is Row.Line -> line(row.entry)
        is Row.Mark -> markLine(row)
    }

    /** A bookmarked page: tap to open the notebook there. */
    private fun markLine(mark: Row.Mark) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(76)
        setPadding(dp(8), 0, dp(8), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { openNotebook(mark.entry.id, it, mark.page.id) }
        val picture = TopCropImage(context).apply { background = rounded(android.graphics.Color.WHITE, 6, LINE) }
        Thumbs.into(picture, mark.page, dp(48))
        addView(picture, dp(48), dp(62))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(16), 0, dp(8), 0)
            val number = getString(R.string.page_number, mark.number)
            addView(text(mark.page.bookmark?.ifEmpty { null } ?: number, 16f, bold = true))
            addView(text("${mark.entry.name} · $number", 13f, MUTED))
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun cells(entries: List<Entry>, count: Int, card: (Entry) -> View) = LinearLayout(this).apply {
        for (i in 0 until count) {
            val view = entries.getOrNull(i)?.let(card) ?: View(context)
            addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
        }
    }

    /** What every folder and notebook does when touched or dragged onto. */
    private fun behave(view: View, entry: Entry) {
        view.isClickable = true
        view.isFocusable = true
        view.isSelected = entry.id in selected
        view.setOnClickListener { tap(entry, view) }
        if (folder == BIN) return
        view.setOnLongClickListener {
            selected += entry.id
            it.startDragAndDrop(ClipData.newPlainText("", ""), View.DragShadowBuilder(it), selected.toList(), 0)
            show()
            true
        }
        if (entry.isFolder) acceptDrop(view, entry.id)
    }

    private fun acceptDrop(view: View, target: Long) {
        view.setOnDragListener { v, event ->
            val dragged = (event.localState as? List<*>)?.filterIsInstance<Long>() ?: return@setOnDragListener false
            val allowed = dragged.any { library.canMove(it, target) }
            when (event.action) {
                DragEvent.ACTION_DRAG_ENTERED -> if (allowed) v.alpha = 0.5f
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> v.alpha = 1f
                DragEvent.ACTION_DROP -> {
                    v.alpha = 1f
                    if (allowed) moveTo(dragged, target)
                }
            }
            true
        }
    }

    private fun folderCard(entry: Entry) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(72)
        setPadding(dp(16), 0, dp(12), 0)
        background = if (entry.id in selected) rounded(TINT, 14, ACCENT) else rounded(SURFACE, 14, LINE)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = ColorStateList.valueOf(MUTED)
        }, dp(24), dp(24))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(14), 0, 0, 0)
            addView(text(entry.name, 16f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            addView(text(details(entry).second, 13f, MUTED))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        behave(this, entry)
    }

    private fun cover(entry: Entry, width: Int) = FrameLayout(this).apply {
        background = rounded(SURFACE, 14, LINE)
        clipToOutline = true
        setPadding(dp(1), dp(1), dp(1), dp(1))
        val page = TopCropImage(context)
        entry.pages.firstOrNull()?.let { Thumbs.into(page, it, width) }
        addView(page)
        addView(
            View(context).apply { setBackgroundColor(COVERS[entry.cover.coerceIn(COVERS.indices)].first) },
            FrameLayout.LayoutParams(if (width > dp(60)) dp(14) else dp(6), -1, Gravity.START),
        )
    }

    private fun bookCard(entry: Entry) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        if (entry.id in selected) background = rounded(TINT, 14, ACCENT)
        val picture = cover(entry, dp(180))
        addView(picture, -1, dp(224))
        val (modified, size) = details(entry)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(entry.name, 15f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                addView(text("$size · $modified", 13f, MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (selected.isEmpty()) addView(button(R.drawable.ic_more, R.string.more) { noteMenu(entry, it) }, dp(40), dp(48))
        })
        behave(this, entry)
    }

    private fun columnHeadings() = LinearLayout(this).apply {
        setPadding(dp(64), 0, dp(8), 0)
        fun column(label: Int, by: Sort, width: Int, weight: Float) {
            val mark = if (sort != by) "" else if (reverse) " ↑" else " ↓"
            addView(
                text(getString(label) + mark, 13f, MUTED, true).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener { sortBy(by) }
                },
                LinearLayout.LayoutParams(width, dp(44), weight),
            )
        }
        column(R.string.sort_name, Sort.NAME, 0, 1f)
        column(R.string.sort_modified, Sort.MODIFIED, dp(140), 0f)
        column(R.string.sort_size, Sort.SIZE, dp(96), 0f)
    }

    private fun line(entry: Entry) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(68)
        setPadding(dp(8), 0, dp(8), 0)
        if (entry.id in selected) background = rounded(TINT, 12)
        val picture = if (entry.isFolder) ImageView(context).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = ColorStateList.valueOf(ACCENT)
        } else cover(entry, dp(32))
        addView(FrameLayout(context).apply {
            addView(picture, FrameLayout.LayoutParams(dp(if (entry.isFolder) 24 else 32), dp(if (entry.isFolder) 24 else 44), Gravity.CENTER))
        }, dp(40), dp(56))
        addView(
            text(entry.name, 16f).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPaddingRelative(dp(16), 0, dp(8), 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val (modified, size) = details(entry)
        val left = ((entry.deleted + KEEP_DELETED_MS - System.currentTimeMillis()) / DateUtils.DAY_IN_MILLIS)
            .toInt().coerceAtLeast(0) + 1
        val second = if (folder == BIN) resources.getQuantityString(R.plurals.days_left, left, left) else modified
        addView(text(second, 13f, MUTED), dp(140), -2)
        addView(text(size, 13f, MUTED), dp(96), -2)
        behave(this, entry)
    }

    // Changes

    private fun rename(entry: Entry) {
        val name = EditText(this).apply {
            setText(entry.name)
            setSingleLine()
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(name) })
            .setPositiveButton(R.string.rename) { _, _ ->
                val value = name.text.toString().trim()
                if (value.isNotEmpty()) done { rename(entry.id, value) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        name.requestFocus()
    }

    private fun recolour(entry: Entry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.change_cover)
            .setSingleChoiceItems(COVERS.map { getString(it.second) }.toTypedArray(), entry.cover) { dialog, which ->
                dialog.dismiss()
                done { recolour(entry.id, which) }
            }
            .show()
    }

    private fun chooseFolder(moving: List<Long> = selected.toList()) {
        val targets = (listOf(ROOT to getString(R.string.my_notes)) +
            library.folders().map { f -> f.id to library.path(f.id).joinToString(" / ") { it.name } }
                .sortedBy { it.second.lowercase() })
            .filter { (id, _) -> moving.any { library.canMove(it, id) } }
        AlertDialog.Builder(this)
            .setTitle(R.string.move)
            .setItems(targets.map { it.second }.toTypedArray()) { _, which -> moveTo(moving, targets[which].first) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun moveTo(ids: List<Long>, target: Long) = done { ids.forEach { move(it, target) } }

    private fun duplicate(ids: Collection<Long> = selected) {
        val copies = ids.mapNotNull { library.get(it) }.map { it.id to getString(R.string.copy_name, it.name) }
        done { copies.forEach { (id, name) -> duplicate(id, name) } }
    }

    private fun delete(ids: List<Long> = selected.toList()) {
        done { ids.forEach { delete(it) } }
    }

    /** Makes a change, ends any selection and redraws. */
    private fun done(work: app.reanotes.core.Library.() -> Unit) {
        selected.clear()
        Store.change(work) { show() }
    }

    private fun askDeleted(entry: Entry) {
        AlertDialog.Builder(this)
            .setTitle(entry.name)
            .setPositiveButton(R.string.restore) { _, _ -> done { restore(entry.id) } }
            .setNeutralButton(R.string.delete_forever) { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage(R.string.delete_forever_confirm)
                    .setPositiveButton(R.string.delete_forever) { _, _ -> done { destroy(entry.id, clipboardPictures()) } }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
