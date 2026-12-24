/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.widget.Toast
import android.net.Uri
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.SharedPreferences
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
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import app.penable.core.Entry
import app.penable.core.KEEP_DELETED_MS
import app.penable.core.Page
import app.penable.core.ROOT
import app.penable.core.Sort
import java.text.Collator

/** Where the list shows Recently deleted instead of a folder. */
private const val BIN = -1L
/** Where it shows the bookmarked pages of every notebook. */
private const val BOOKMARKED = -2L

/** Where it shows the pinned notebooks of every folder. */
private const val PINNED = -3L
/** Wide enough for the side panel: a small tablet held upright is. */
private const val SIDEBAR_FROM_DP = 700
private const val RAIL_DP = 64
private const val RECENT_DP = 236

private const val PICK_PDF = 2
private const val SAVE_SHARE = 20
private const val PICK_NOTES = 21
private const val PICK_NOTABILITY = 22

/** How many notebooks can be gone on with from the top of the library. */
const val RECENT = 10

/** The notebooks last opened, newest first. */
fun SharedPreferences.opened(): List<Long> = getString("opened", "")!!.split(',').mapNotNull { it.toLongOrNull() }

/**
 * Folders and notebooks, as a grid or a list, and in the same look the pinned
 * ones, the bookmarks and Recently deleted. One tap opens; a long press selects
 * (and can be dragged onto a folder or a name in the path to move it).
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
    /** Under the title: the path to a folder, or on a narrow screen the places the side panel has. */
    private lateinit var crumbs: LinearLayout
    private lateinit var list: ListView
    private lateinit var add: TextView
    private var sidebar: LinearLayout? = null
    /** The side panel closed to a strip of icons, the app's own still at the top. */
    private var closed = false
    /** What each line of the list shows, made when it scrolls into view. */
    private var rows = listOf<() -> View>()
    /** The folders and notebooks on screen, in order. */
    private var shown = listOf<Entry>()
    private var columns = 3
    /** The width of the part beside the side panel. */
    private var contentDp = 0

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) = rows[position]()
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
    private val actions by lazy { NoteMenu(this, sharing) { selected.clear(); show() } }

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
        contentDp = resources.configuration.screenWidthDp - if (wide) sideDp else 0
        columns = (contentDp / 180).coerceIn(2, 6)

        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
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
            addView(header, LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(dp(16), dp(14), dp(16), dp(6)) })
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(crumbs) }, -1, -2)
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
        icon(R.drawable.ic_pin_outline, R.string.pinned, folder == PINNED) { enter(PINNED) }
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
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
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
            selected.isNotEmpty() -> toggle(entry.id)
            folder == BIN -> askDeleted(entry)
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
        selected.retainAll { id -> library.get(id)?.let { (it.deleted != 0L) == (folder == BIN) } == true }
        shown = when (folder) {
            BIN -> library.deleted()
            BOOKMARKED -> emptyList()
            PINNED -> library.arranged(library.all().filter { it.pinned && !it.isFolder }, sort, reverse)
            else -> library.children(folder, sort, reverse)
        }
        rows = buildList {
            if (folder == BOOKMARKED) return@buildList bookmarks()
            if (folder == ROOT) recent()
            if (shown.isEmpty()) {
                add { empty(when (folder) { BIN -> R.string.empty_bin; PINNED -> R.string.no_pinned; else -> R.string.empty_folder }) }
                return@buildList
            }
            add(::listHead)
            if (!grid) return@buildList shown.forEach { add { line(it) } }
            val (folders, books) = shown.partition { it.isFolder }
            cells(folders, columns) { folderCard(it) }
            cells(books, columns) { bookCard(it) }
        }
        adapter.notifyDataSetChanged()
        add.visibility = if (folder < 0 || selected.isNotEmpty()) View.GONE else View.VISIBLE
        showHeader()
        showCrumbs()
        showSidebar()
        back.set(selected.isNotEmpty() || folder != ROOT)
    }

    /** What was being worked on, whichever folder it is in. Pointless while everything fits on the screen anyway. */
    private fun MutableList<() -> View>.recent() {
        val books = library.recent(prefs.opened(), RECENT)
        if (books.size <= columns) return
        add { heading(getString(R.string.go_on)) }
        add {
            HorizontalScrollView(this@LibraryActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(LinearLayout(context).apply {
                    books.forEach { addView(recentCard(it), LinearLayout.LayoutParams(dp(RECENT_DP), dp(84)).apply { setMargins(dp(8), 0, dp(4), dp(8)) }) }
                })
            }
        }
    }

    /** Every notebook's bookmarked pages, those of one notebook together. */
    private fun MutableList<() -> View>.bookmarks() {
        val marks = library.arranged(library.all().filter { !it.isFolder }, sort, reverse).flatMap { book ->
            book.pages.withIndex().filter { it.value.bookmark != null }.map { Triple(book, it.value, it.index + 1) }
        }
        when {
            marks.isEmpty() -> add { empty(R.string.no_bookmarks) }
            grid -> cells(marks, columns) { (book, page, number) -> markCard(book, page, number) }
            else -> marks.forEach { (book, page, number) -> add { markLine(book, page, number) } }
        }
    }

    private fun <T> MutableList<() -> View>.cells(all: List<T>, count: Int, card: (T) -> View) = all.chunked(count).forEach { some ->
        add {
            LinearLayout(this@LibraryActivity).apply {
                for (i in 0 until count) {
                    val view = some.getOrNull(i)?.let(card) ?: View(context)
                    addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(8), dp(4), dp(8), dp(12)) })
                }
            }
        }
    }

    private fun title() = when (folder) {
        ROOT -> getString(R.string.my_notes)
        BIN -> getString(R.string.recently_deleted)
        BOOKMARKED -> getString(R.string.bookmarks)
        PINNED -> getString(R.string.pinned)
        else -> library.get(folder)?.name.orEmpty()
    }

    private fun showHeader() {
        header.removeAllViews()
        fun icon(icon: Int, label: Int, run: (View) -> Unit) =
            button(icon, label, run).also { header.addView(it, dp(48), dp(48)) }

        fun titled(value: String, size: Float) = header.addView(
            text(value, size, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, dp(12), 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )

        header.background = if (selected.isEmpty()) null else rounded(TINT, 16)
        if (selected.isNotEmpty()) {
            icon(R.drawable.ic_close, R.string.cancel) { goBack() }
            titled(getString(R.string.selected_count, selected.size), 18f)
            val here = shown.map { it.id }
            if (!selected.containsAll(here)) {
                icon(R.drawable.ic_select_all, R.string.select_all) {
                    selected += here
                    show()
                }
            }
            if (folder == BIN) {
                icon(R.drawable.ic_undo, R.string.restore) { selected.toList().let { ids -> done { ids.forEach { restore(it) } } } }
                icon(R.drawable.ic_trash, R.string.delete_forever) { destroy(selected.toList(), R.string.delete_forever_confirm) }
                    .imageTintList = ColorStateList.valueOf(DANGER)
                return
            }
            val one = selected.singleOrNull()?.let { library.get(it) }
            if (one != null) {
                icon(R.drawable.ic_rename, R.string.rename) { actions.rename(one) }
                if (!one.isFolder) icon(R.drawable.ic_palette, R.string.change_cover) { actions.recolour(one) }
                if (!one.isFolder) icon(R.drawable.ic_share, R.string.share) { sharing.show(one.id, one.pages[0].id) }
            }
            icon(R.drawable.ic_move, R.string.move) { actions.chooseFolder(selected.toList()) }
            icon(R.drawable.ic_copy, R.string.duplicate) { actions.duplicate(selected) }
            icon(R.drawable.ic_trash, R.string.delete) { actions.delete(selected.toList()) }
            return
        }
        if (folder != ROOT) icon(R.drawable.ic_back, R.string.back) { goBack() }
        titled(title(), 28f)
        // A field where there is room for one beside the title.
        if (contentDp >= 760 || folder == ROOT && contentDp >= 560) header.addView(searchBar(), dp(if (contentDp >= 760) 320 else 224), dp(48))
        else icon(R.drawable.ic_search, R.string.search_all) { startActivity(Intent(this, SearchActivity::class.java)) }
        icon(if (grid) R.drawable.ic_list else R.drawable.ic_grid, if (grid) R.string.list_view else R.string.grid_view) {
            grid = !grid
            prefs.edit().putBoolean("grid", grid).apply()
            show()
        }
        if (sidebar == null) icon(R.drawable.ic_settings, R.string.settings) { startActivity(Intent(this, SettingsActivity::class.java)) }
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
        if (folder <= 0) return if (sidebar == null) showPlaces() else Unit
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

    /** What the side panel leads to, where there is no room for it. */
    private fun showPlaces() = listOf(
        ROOT to R.string.my_notes, BOOKMARKED to R.string.bookmarks, PINNED to R.string.pinned, BIN to R.string.recently_deleted,
    ).forEach { (place, label) ->
        crumbs.addView(text(getString(label), 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            chipLook(this, place == folder)
            isClickable = true
            isFocusable = true
            setOnClickListener { enter(place) }
        }, LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(8) })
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
        item(places, getString(R.string.pinned), R.drawable.ic_pin_outline, folder == PINNED) { enter(PINNED) }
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

    private fun pages(entry: Entry) = entry.pages.size.let { resources.getQuantityString(R.plurals.pages, it, it) }

    private fun place(entry: Entry) = library.get(entry.parent)?.name ?: getString(R.string.my_notes)

    /** The small print under a name. Where things from every folder are together, it says which one. */
    private fun details(entry: Entry): String {
        val size = if (entry.isFolder) library.count(entry.id).let { resources.getQuantityString(R.plurals.items, it, it) } else pages(entry)
        if (folder == BIN) {
            val left = ((entry.deleted + KEEP_DELETED_MS - System.currentTimeMillis()) / DateUtils.DAY_IN_MILLIS)
                .toInt().coerceAtLeast(0) + 1
            return resources.getQuantityString(R.plurals.days_left, left, left) + " · " + size
        }
        if (entry.isFolder) return size
        val now = System.currentTimeMillis()
        val modified = if (now - entry.modified < DateUtils.MINUTE_IN_MILLIS) getString(R.string.just_now)
        else DateUtils.getRelativeTimeSpanString(
            entry.modified, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
        ).toString()
        return (if (folder == PINNED) place(entry) else size) + " · " + modified
    }

    private fun heading(label: String) = text(label, 14f, MUTED, true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(8), dp(12), dp(8), dp(10))
    }

    private fun empty(label: Int) = text(getString(label), 15f, MUTED).apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(96), dp(24), dp(24))
    }

    /** How many there are, and the order they are in; in Recently deleted, how long they stay. */
    private fun listHead(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val count = resources.getQuantityString(R.plurals.items, shown.size, shown.size)
        addView(heading(if (folder == BIN) getString(R.string.bin_hint) else count), LinearLayout.LayoutParams(0, -2, 1f))
        fun action(label: String, color: Int, run: (View) -> Unit) = addView(text(label, 14f, color, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener(run)
            if (folder != BIN) contentDescription = "${getString(R.string.sort)}: $label"
        }, -2, dp(48))
        if (folder == BIN) {
            if (selected.isEmpty()) action(getString(R.string.empty_all), DANGER) { destroy(shown.map { it.id }, R.string.empty_all_confirm) }
            return@apply
        }
        val names = listOf(R.string.sort_name, R.string.sort_modified, R.string.sort_size).map { getString(it) }
        action(names[sort.ordinal] + if (reverse) " ↑" else " ↓", INK) { anchor ->
            PopupMenu(context, anchor).apply {
                names.forEachIndexed { i, name ->
                    menu.add(name).setOnMenuItemClickListener { sortBy(Sort.entries[i]); true }
                }
                show()
            }
        }
    }

    /** A name and the small print under it. */
    private fun words(name: String, small: String, lines: Int = 1, size: Float = 16f) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(name, size, bold = true).apply { maxLines = lines; ellipsize = TextUtils.TruncateAt.END })
        addView(text(small, 13f, MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
    }

    private fun FrameLayout.pin(sizeDp: Int) = addView(
        ImageView(context).apply { setImageResource(R.drawable.ic_pin); contentDescription = getString(R.string.pinned) },
        FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.END or Gravity.TOP).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) },
    )

    private fun more(entry: Entry) = button(R.drawable.ic_more, R.string.more) { actions.show(entry, it) }

    /** The page last looked at, to go straight back to. */
    private fun recentCard(entry: Entry) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), 0, dp(12), 0)
        background = if (entry.id in selected) rounded(TINT, 14, ACCENT) else rounded(SURFACE, 14, LINE)
        val at = entry.pages.indexOfFirst { it.id == entry.lastPage }.coerceAtLeast(0)
        addView(picture(entry.pages.getOrNull(at), entry.cover, 5), dp(52), dp(68))
        addView(words(entry.name, "${getString(R.string.page_number, at + 1)} · ${place(entry)}", 2, 15f).apply {
            setPaddingRelative(dp(12), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        behave(this, entry)
    }

    private fun folderCard(entry: Entry) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(60)
        setPadding(dp(14), 0, dp(12), 0)
        background = if (entry.id in selected) rounded(TINT, 14, ACCENT) else rounded(SURFACE, 14, LINE)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_folder)
            imageTintList = ColorStateList.valueOf(MUTED)
        }, dp(24), dp(24))
        addView(words(entry.name, details(entry), size = 15f).apply { setPaddingRelative(dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        behave(this, entry)
    }

    private fun bookCard(entry: Entry) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (entry.id in selected) background = rounded(TINT, 12)
        addView(picture(entry.pages.firstOrNull(), entry.cover).apply {
            if (entry.pinned) pin(28)
            if (selected.isNotEmpty()) addView(tick(entry.id in selected), tickPlace())
        }, -1, dp(contentDp / columns * 5 / 4))
        addView(LinearLayout(context).apply {
            setPadding(dp(4), dp(8), 0, dp(4))
            addView(words(entry.name, details(entry), 2, 15f), LinearLayout.LayoutParams(0, -2, 1f))
            if (selected.isEmpty() && folder != BIN) addView(more(entry), dp(32), dp(44))
        })
        behave(this, entry)
    }

    private fun line(entry: Entry) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(6), dp(4), dp(6))
        if (entry.id in selected) background = rounded(TINT, 12)
        addView(if (entry.isFolder) FrameLayout(context).apply {
            background = rounded(SURFACE, 10, LINE)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_folder)
                imageTintList = ColorStateList.valueOf(MUTED)
            }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            if (selected.isNotEmpty()) addView(tick(entry.id in selected, 22), tickPlace(22))
        } else picture(entry.pages.firstOrNull(), entry.cover, 5).apply {
            if (entry.pinned) pin(18)
            if (selected.isNotEmpty()) addView(tick(entry.id in selected, 22), tickPlace(22))
        }, dp(48), dp(if (entry.isFolder) 48 else 62))
        addView(words(entry.name, details(entry), 2).apply { setPaddingRelative(dp(16), 0, dp(8), 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        if (selected.isEmpty() && folder != BIN) addView(more(entry), dp(48), dp(48))
        behave(this, entry)
    }

    /** A bookmark by its own name, or by its notebook's if it has none. */
    private fun named(book: Entry, page: Page, number: Int): Pair<String, String> {
        val at = getString(R.string.page_number, number)
        val name = page.bookmark.orEmpty()
        return if (name.isEmpty()) book.name to at else name to "$at · ${book.name}"
    }

    /** A bookmarked page: tap to open the notebook there. */
    private fun markCard(book: Entry, page: Page, number: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(picture(page, book.cover), -1, dp(contentDp / columns * 5 / 4))
        val (name, small) = named(book, page, number)
        addView(words(name, small, 2, 15f).apply { setPadding(dp(4), dp(8), dp(4), dp(4)) })
        setOnClickListener { openNotebook(book.id, it, page.id) }
    }

    private fun markLine(book: Entry, page: Page, number: Int) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(6), dp(8), dp(6))
        addView(picture(page, book.cover, 5), dp(48), dp(62))
        val (name, small) = named(book, page, number)
        addView(words(name, small).apply { setPaddingRelative(dp(16), 0, dp(8), 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        setOnClickListener { openNotebook(book.id, it, page.id) }
    }

    /** What every folder and notebook does when touched or dragged onto. */
    private fun behave(view: View, entry: Entry) {
        view.isClickable = true
        view.isFocusable = true
        view.isSelected = entry.id in selected
        view.setOnClickListener { tap(entry, view) }
        view.setOnLongClickListener {
            selected += entry.id
            if (folder != BIN) it.startDragAndDrop(ClipData.newPlainText("", ""), View.DragShadowBuilder(it), selected.toList(), 0)
            show()
            true
        }
        if (entry.isFolder && folder != BIN) acceptDrop(view, entry.id)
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
                    if (allowed) actions.moveTo(dragged, target)
                }
            }
            true
        }
    }

    // Changes

    /** Makes a change, ends any selection and redraws. */
    private fun done(work: app.penable.core.Library.() -> Unit) {
        selected.clear()
        Store.change(work) { show() }
    }

    private fun destroy(ids: List<Long>, question: Int) {
        AlertDialog.Builder(this)
            .setMessage(question)
            .setPositiveButton(R.string.delete_forever) { _, _ -> done { ids.forEach { destroy(it, clipboardPictures()) } } }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askDeleted(entry: Entry) {
        AlertDialog.Builder(this)
            .setTitle(entry.name)
            .setPositiveButton(R.string.restore) { _, _ -> done { restore(entry.id) } }
            .setNeutralButton(R.string.delete_forever) { _, _ -> destroy(listOf(entry.id), R.string.delete_forever_confirm) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
