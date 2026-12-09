/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.content.IntentFilter
import android.content.Context
import android.content.BroadcastReceiver
import android.view.WindowInsetsController
import android.view.WindowInsets
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.app.Activity
import android.content.Intent
import android.content.ClipData
import android.content.ActivityNotFoundException
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.DragEvent
import android.widget.Toast
import java.io.File
import android.text.TextUtils
import android.widget.PopupMenu
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import app.penable.core.Pens
import app.penable.core.Signal
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import app.penable.core.Edit
import app.penable.core.History
import app.penable.core.ShapeKind
import app.penable.core.Tool
import app.penable.core.nearestPreset
import java.util.Locale

private const val PT_TO_MM = 25.4f / 72
private const val PICK_PAGE = 1
private const val SAVE_PDF = 2
private const val PICK_IMAGE = 3
private const val TAKE_PHOTO = 4

class EditorActivity : Activity() {
    private lateinit var toolState: ToolState
    private lateinit var canvas: CanvasView
    private val history = History()
    private var notebook = 0L
    private var edited = false
    private lateinit var title: TextView
    private lateinit var count: TextView
    private lateinit var bookmark: ImageButton

    private lateinit var undo: ImageButton
    private lateinit var redo: ImageButton
    private lateinit var tools: LinearLayout
    private lateinit var hud: TextView
    private val toolButtons = mutableMapOf<Tool, ImageButton>()
    private var popup: PopupWindow? = null
    private val hideHud = Runnable { hud.visibility = View.GONE }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        PenWatch.see(event)
        PenSetup.offer(this, event)
        return super.dispatchTouchEvent(event)
    }

    /**
     * The navigation bar is put away while a note is open, so that a hand brushing
     * the bottom edge brings it back before it can leave the app.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || Build.VERSION.SDK_INT < 30) return
        window.insetsController?.run {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.navigationBars())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (packageName.endsWith(".bench")) testBrush = getSharedPreferences("bench", MODE_PRIVATE).getInt("brush", 0)
        requestHighRefreshRate()
        Store.open(this)
        toolState = ToolState(getSharedPreferences("tools", MODE_PRIVATE))
        notebook = intent.getLongExtra(EXTRA_NOTEBOOK, 0)
        val book = Store.library.get(notebook)
        if (book == null) {
            // The first launch may still be adopting the old page, or the notebook has gone.
            finish()
            return
        }
        canvas = CanvasView(this, toolState) { edit ->
            history.record(edit)
            Store.save(edit)
            edited = true
            refreshHistoryButtons()
        }
        canvas.onDiscard = { edit ->
            edit.removed.forEach { history.forget(it.id) }
            Store.save(edit)
            refreshHistoryButtons()
        }
        canvas.text.onState = { showTextState(it) }
        canvas.text.onStyle = { showStyle() }
        canvas.onPage = { showTitle(it) }
        canvas.onPasteImage = { uri, at -> insert(uri, at) }
        canvas.setOnDragListener { _, event -> dropped(event) }
        canvas.onAddPage = { addPage() }
        setContentView(buildScreen())
        refreshHistoryButtons()
        rebuildTools()
        val asked = intent.getLongExtra(EXTRA_PAGE, 0)
        canvas.setPages(book.pages.toList(), if (book.pages.any { it.id == asked }) asked else book.lastPage)
        intent.getStringExtra(EXTRA_QUERY)?.let { query -> canvas.post { openSearch(query) } }
        getSharedPreferences("library", MODE_PRIVATE).edit().putLong("open", notebook).apply()
        NotabilityImport.firstOpening(this, notebook)
    }

    /** A picture dragged in from another app. */
    private fun dropped(event: DragEvent): Boolean {
        if (event.action == DragEvent.ACTION_DRAG_STARTED) return event.clipDescription?.hasMimeType("image/*") == true
        if (event.action != DragEvent.ACTION_DROP) return true
        val uri = event.clipData?.getItemAt(0)?.uri ?: return false
        requestDragAndDropPermissions(event) ?: return false
        insert(uri, PointF(event.x, event.y))
        return true
    }

    private fun insert(uri: Uri, at: PointF? = null) {
        Pictures.import(this, uri, canvas.pictureWidth()) { picture ->
            if (isDestroyed) return@import
            toolState.tool = Tool.LASSO
            rebuildTools()
            canvas.insertPicture(picture, at)
        }
    }

    private fun captureFile() = File(ShareProvider.folder(this).apply { mkdirs() }, ShareProvider.CAPTURE)

    private fun choosePicture(anchor: View) {
        canvas.text.finish()
        PopupMenu(this, anchor).apply {
            menu.add(R.string.from_photos).setOnMenuItemClickListener {
                val intent = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
                else Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                start(intent, PICK_IMAGE)
            }
            menu.add(R.string.from_camera).setOnMenuItemClickListener {
                // The camera app writes the photo here; no camera permission is needed.
                captureFile().delete()
                captureFile().createNewFile()
                val to = ShareProvider.uri(this@EditorActivity, captureFile())
                val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, to)
                intent.clipData = ClipData.newRawUri(null, to)
                intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                start(intent, TAKE_PHOTO)
            }
            menu.add(R.string.from_files).setOnMenuItemClickListener {
                start(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK_IMAGE)
            }
            show()
        }
    }

    private fun start(intent: Intent, request: Int): Boolean {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, request)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.picture_failed, Toast.LENGTH_LONG).show()
        }
        return true
    }

    private var format: FormatBar? = null
    private val back = Back(this) {
        if (canvas.text.editor != null) canvas.text.finish() else closeSearch()
    }
    private var search: Search? = null
    private lateinit var titleArea: FrameLayout

    private fun openSearch(query: String? = null) {
        canvas.text.finish()
        canvas.deselect()
        val opened = Search(this, { Store.library.get(notebook)?.pages?.toList().orEmpty() }, canvas, ::closeSearch)
        search = opened
        titleArea.addView(opened.view, -1, -1)
        back.set(true)
        opened.start(query)
    }

    private fun closeSearch() {
        search?.let {
            it.stop()
            titleArea.removeView(it.view)
        }
        search = null
        back.set(canvas.text.editor != null)
    }

    /** While typing, the tool row gives way to the formatting controls. */
    private fun showTextState(state: TextState?) {
        back.set(state != null || search != null)
        if (state == null) {
            if (format != null) {
                format = null
                rebuildTools()
            }
        } else {
            val bar = format ?: FormatBar(this, { canvas.text.editor }, ::showStyle).also {
                format = it
                tools.removeAllViews()
                tools.addView(it.view, -1, -1)
            }
            bar.show(state)
        }
        refreshHistoryButtons()
    }

    private fun showStyle() {
        val box = canvas.text.styleTarget() ?: return
        StyleSheet(this, box, canvas.text.editor == null, canvas.text::pickSize) { canvas.text.restyle(it) }.show()
    }

    @SuppressLint("GestureBackNavigation") // Back handles Android 13 and later.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back.handle()) super.onBackPressed()
    }

    private fun showTitle(index: Int) {
        val book = Store.library.get(notebook) ?: return
        title.text = book.name
        count.text = getString(R.string.page_of, index + 1, book.pages.size)
        showBookmark(book.pages.getOrNull(index)?.bookmark != null)
    }

    /** Takes up any change to the notebook's pages. */
    private fun refreshPages(show: Long? = null) {
        val book = Store.library.get(notebook) ?: return finish()
        history.keepPages(book.pages.mapTo(HashSet()) { it.id })
        canvas.setPages(book.pages.toList(), show)
        refreshHistoryButtons()
    }

    private fun addPage(after: Int = Int.MAX_VALUE - 1) {
        val pages = Store.library.get(notebook)?.pages ?: return
        val index = minOf(after + 1, pages.size)
        val like = pages[index - 1]
        var added = 0L
        Store.change({ added = addPage(notebook, index, like.paper, like.blankSize).id }) { refreshPages(added) }
    }

    private fun showBookmark(marked: Boolean) {
        bookmark.setImageResource(if (marked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark)
        bookmark.imageTintList = ColorStateList.valueOf(if (marked) CREATE else INK)
        bookmark.isSelected = marked
    }

    /** One tap bookmarks the page; tapping a bookmarked page names or removes it. */
    private fun toggleBookmark() {
        val id = canvas.currentPage?.id ?: return
        val now = Store.library.get(notebook)?.pages?.firstOrNull { it.id == id } ?: return
        fun set(name: String?) = Store.change({ bookmark(notebook, id, name) }) {
            canvas.currentPage?.let { showTitle(canvas.indexOf(it.id)) }
        }
        if (now.bookmark == null) {
            set("")
            hud.setText(R.string.bookmarked)
            hud.visibility = View.VISIBLE
            hud.removeCallbacks(hideHud)
            hud.postDelayed(hideHud, 1200)
        } else editBookmark(this, now.bookmark, ::set)
    }

    private fun openPages() {
        canvas.text.finish()
        canvas.deselect()
        val here = canvas.currentPage?.id ?: 0
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(this, PagesActivity::class.java)
                .putExtra(EXTRA_NOTEBOOK, notebook).putExtra(EXTRA_PAGE, here),
            PICK_PAGE,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SAVE_PDF) sharing.save(data?.data.takeIf { resultCode == RESULT_OK })
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK) data?.data?.let(::whenReady)
        if (requestCode == TAKE_PHOTO && resultCode == RESULT_OK && captureFile().length() > 0) {
            whenReady(ShareProvider.uri(this, captureFile()))
        }
        if (requestCode != PICK_PAGE) return
        val chosen = data?.getLongExtra(EXTRA_PAGE, 0)?.takeIf { it != 0L }
        refreshPages(chosen ?: canvas.currentPage?.id)
    }

    /** The screen may have been rebuilt while another app was in front. */
    private fun whenReady(uri: Uri) {
        canvas.post {
            val page = canvas.currentPage
            if (page == null) canvas.post { insert(uri) } else canvas.whenLoaded(page.id) { insert(uri) }
        }
    }

    private fun showMenu(anchor: View) {
        val page = canvas.currentPage ?: return
        val index = canvas.indexOf(page.id)
        PopupMenu(this, anchor).apply {
            menu.add(R.string.add_page_after).setOnMenuItemClickListener { addPage(index); true }
            if (page.pdf == null) menu.add(R.string.change_paper).setOnMenuItemClickListener {
                choosePaper(this@EditorActivity, page.paper) { paper ->
                    Store.change({ setPaper(notebook, setOf(page.id), paper) }) { refreshPages(page.id) }
                }
                true
            }
            menu.add(R.string.rename).setOnMenuItemClickListener { rename(); true }
            if (Trace.enabled) menu.add("Test pen ${testBrush + 1} of $TEST_BRUSHES: next").setOnMenuItemClickListener {
                testBrush = (testBrush + 1) % TEST_BRUSHES
                getSharedPreferences("bench", MODE_PRIVATE).edit().putInt("brush", testBrush).apply()
                Trace.log(android.os.SystemClock.uptimeMillis(), "brush ${testBrush + 1}")
                android.widget.Toast.makeText(this@EditorActivity, "Test pen ${testBrush + 1}", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
            menu.add(R.string.clear_page).setOnMenuItemClickListener {
                canvas.text.finish()
                canvas.deselect()
                canvas.clearPage()
                true
            }
            menu.add(R.string.delete_note).setOnMenuItemClickListener {
                canvas.text.finish()
                canvas.deselect()
                AlertDialog.Builder(this@EditorActivity)
                    .setTitle(R.string.delete_note)
                    .setMessage(R.string.delete_note_message)
                    .setPositiveButton(R.string.delete) { _, _ -> Store.change({ delete(notebook) }) { finish() } }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            }
            menu.add(R.string.share_pdf).setOnMenuItemClickListener {
                canvas.text.finish()
                canvas.deselect()
                sharing.show(notebook, page.id)
                true
            }
            menu.add(R.string.settings).setOnMenuItemClickListener {
                canvas.text.finish()
                startActivity(Intent(this@EditorActivity, SettingsActivity::class.java))
                true
            }
            show()
        }
    }

    /** A small sheet under the title, clear of the keyboard. Save or Enter renames. */
    private fun rename() {
        val book = Store.library.get(notebook) ?: return
        popup?.dismiss()
        val name = EditText(this).apply {
            setSingleLine()
            setText(book.name)
            textSize = 17f
            typeface = face(false)
            setTextColor(INK)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            background = rounded(SURFACE, 14, ACCENT).apply { setStroke(dp(2), ACCENT) }
            setPaddingRelative(dp(16), 0, dp(48), 0)
            imeOptions = EditorInfo.IME_ACTION_DONE
            selectAll()
        }
        lateinit var box: PopupWindow
        val save = text(getString(R.string.save), 15f, ON_ACCENT, true).apply {
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 22)
            isClickable = true
        }
        fun commit() {
            val value = name.text.toString().trim()
            if (value.isEmpty()) return
            box.dismiss()
            if (value != book.name) Store.change({ rename(notebook, value) }) {
                canvas.currentPage?.let { showTitle(canvas.indexOf(it.id)) }
            }
        }
        save.setOnClickListener { commit() }
        name.setOnEditorActionListener { _, _, _ -> commit(); true }
        name.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { save.alpha = if (e.toString().isBlank()) 0.35f else 1f }
            override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        val cancel = text(getString(R.string.cancel), 15f, INK, true).apply {
            gravity = Gravity.CENTER
            background = rounded(SURFACE, 22, LINE)
            isClickable = true
            setOnClickListener { box.dismiss() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = rounded(SURFACE, 22, LINE)
            addView(text(getString(R.string.rename), 17f, INK, true).apply { setPadding(0, 0, 0, dp(12)) })
            addView(
                FrameLayout(context).apply {
                    addView(name, -1, dp(52))
                    addView(
                        button(R.drawable.ic_close, R.string.clear) { name.setText("") },
                        FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(6) },
                    )
                },
            )
            addView(
                LinearLayout(context).apply {
                    gravity = Gravity.END
                    addView(cancel, dp(96), dp(44))
                    addView(save, LinearLayout.LayoutParams(dp(96), dp(44)).apply { marginStart = dp(10) })
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) },
            )
        }
        box = PopupWindow(panel, minOf(dp(430), resources.displayMetrics.widthPixels - dp(32)), -2, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(10).toFloat()
            inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            PenWatch.guard(this)
            showAsDropDown(titleArea, dp(16), -dp(6), Gravity.START)
        }
        popup = box
        name.requestFocus()
        name.post { getSystemService(InputMethodManager::class.java).showSoftInput(name, 0) }
    }

    private val sharing by lazy { ShareSheet(this, SAVE_PDF) }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(tapReceiver)
        // What is being typed is saved before the app can be closed.
        if (notebook != 0L && ::canvas.isInitialized) canvas.text.finish()
        val page = canvas.takeIf { notebook != 0L && Store.library.get(notebook) != null }?.currentPage ?: return
        val changed = edited
        edited = false
        Store.change({
            remember(notebook, page.id)
            if (changed) touch(notebook)
        })
    }

    override fun onDestroy() {
        popup?.dismiss()
        // Leaving for the library, rather than being closed by the system.
        if (isFinishing) getSharedPreferences("library", MODE_PRIVATE).edit().remove("open").apply()
        super.onDestroy()
    }

    /** Left alone, the OPPO Pad Mini runs an app like this at 60 Hz. */
    @Suppress("DEPRECATION")
    private fun requestHighRefreshRate() {
        val display = windowManager.defaultDisplay
        val current = display.mode
        display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.refreshRate < 121f }
            .maxByOrNull { it.refreshRate }
            ?.let { window.attributes = window.attributes.apply { preferredDisplayModeId = it.modeId } }
    }

    private fun buildScreen(): View {
        title = text("", 18f, bold = true).apply {
            maxLines = 1
            maxWidth = dp(200)
            ellipsize = TextUtils.TruncateAt.END
        }
        count = text("", 14f, MUTED).apply {
            setPadding(dp(12), 0, dp(8), 0)
            fontFeatureSettings = "tnum"
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(button(R.drawable.ic_back, R.string.back) { finish() }, dp(48), dp(48))
            addView(
                // Tapping the name renames the note.
                LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(dp(10), 0, 0, 0)
                    addView(title)
                    addView(count)
                    isClickable = true
                    isFocusable = true
                    contentDescription = getString(R.string.rename)
                    setOnClickListener { rename() }
                    foreground = android.graphics.drawable.RippleDrawable(
                        ColorStateList.valueOf(TINT), null, android.graphics.drawable.ColorDrawable(Color.WHITE),
                    )
                },
                LinearLayout.LayoutParams(-2, dp(44)),
            )
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        }
        undo = button(R.drawable.ic_undo, R.string.undo) { step(false) }
        redo = button(R.drawable.ic_redo, R.string.redo) { step(true) }
        bar.addView(undo, dp(48), dp(48))
        bar.addView(redo, dp(48), dp(48))
        bar.addView(button(R.drawable.ic_search, R.string.search) { openSearch() }, dp(48), dp(48))
        bookmark = button(R.drawable.ic_bookmark, R.string.bookmark) { toggleBookmark() }
        bar.addView(bookmark, dp(48), dp(48))
        bar.addView(button(R.drawable.ic_pages, R.string.all_pages) { openPages() }, dp(48), dp(48))
        bar.addView(button(R.drawable.ic_more, R.string.more) { showMenu(it) }, dp(48), dp(48))

        tools = LinearLayout(this).apply { gravity = Gravity.CENTER }

        hud = TextView(this).apply {
            setTextColor(ON_ACCENT)
            textSize = 14f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = rounded(INK, 28)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val stage = FrameLayout(this).apply {
            addView(canvas)
            addView(
                hud,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = dp(40) },
            )
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CHROME)
            titleArea = FrameLayout(context).apply {
                setBackgroundColor(SURFACE)
                addView(bar, -1, -1)
            }
            addView(titleArea, -1, dp(56))
            tools.setBackgroundColor(SURFACE)
            addView(tools, -1, dp(60))
            addView(View(context).apply { setBackgroundColor(LINE) }, -1, 1)
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
            fitSystemBars(this@EditorActivity)
        }
    }

    private fun step(redoing: Boolean) {
        // While typing, undo belongs to the text.
        canvas.text.editor?.let {
            it.onTextContextMenuItem(if (redoing) android.R.id.redo else android.R.id.undo)
            return
        }
        if (canvas.busy) return
        canvas.deselect()
        val page = history.nextPage(redoing) ?: return
        // Bring the page into view first; the change is made once its ink is there.
        canvas.reveal(page)
        if (!canvas.isLoaded(page)) return canvas.whenLoaded(page) { step(redoing) }
        val edit = (if (redoing) history.redo() else history.undo()) ?: return
        canvas.apply(edit)
        Store.save(edit)
        edited = true
        refreshHistoryButtons()
    }

    private fun refreshHistoryButtons() {
        val typing = canvas.text.editor != null
        for ((button, enabled) in listOf(undo to (typing || history.canUndo), redo to (typing || history.canRedo))) {
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.35f
        }
    }

    private fun select(view: ImageButton, selected: Boolean) {
        view.isSelected = selected
        view.background = if (selected) rounded(ACCENT, 12) else null
        view.imageTintList = ColorStateList.valueOf(if (selected) ON_ACCENT else INK)
    }

    private fun swatch(color: Int, name: Int, onPick: () -> Unit) =
        swatch(this, color, getString(name), toolState.color == color, onPick)

    private fun separator() = View(this).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(dp(1), dp(24)).apply { marginStart = dp(6); marginEnd = dp(6) }
    }

    private fun rebuildTools() {
        tools.removeAllViews()
        toolButtons.clear()
        for ((tool, icon, label) in listOf(
            Triple(Tool.PEN, R.drawable.ic_pen, R.string.pen),
            Triple(Tool.HIGHLIGHTER, R.drawable.ic_highlighter, R.string.highlighter),
            Triple(Tool.ERASER, R.drawable.ic_eraser, R.string.eraser),
            Triple(Tool.LASSO, R.drawable.ic_lasso, R.string.lasso),
            Triple(Tool.SHAPE, R.drawable.ic_shapes, R.string.shapes),
            Triple(Tool.TEXT, R.drawable.ic_text, R.string.text_box),
            Triple(Tool.HAND, R.drawable.ic_hand, R.string.hand),
        )) {
            val view = button(icon, label) { anchor ->
                // Tapping the tool you are already using opens its options.
                if (toolState.tool == tool && (tool == Tool.PEN || tool == Tool.HIGHLIGHTER)) {
                    showOptions(anchor)
                } else if (toolState.tool == tool && tool == Tool.LASSO) {
                    showLassoOptions(anchor)
                } else if (toolState.tool == tool && tool == Tool.SHAPE) {
                    showShapeOptions(anchor)
                } else {
                    canvas.text.finish()
                    canvas.deselect()
                    previousTool = toolState.tool
                    toolState.tool = tool
                    rebuildTools()
                }
            }
            select(view, toolState.tool == tool)
            toolButtons[tool] = view
            // The picture button sits between the text and hand tools.
            if (tool == Tool.HAND) {
                tools.addView(button(R.drawable.ic_image, R.string.insert_picture) { choosePicture(it) }, dp(44), dp(48))
            }
            tools.addView(view, dp(44), dp(48))
        }
        if (toolState.tool == Tool.HAND || toolState.tool == Tool.LASSO) return
        if (toolState.tool == Tool.TEXT) {
            tools.addView(separator())
            tools.addView(text(getString(R.string.text_hint), 13f, MUTED).apply { maxWidth = dp(260) })
            return
        }

        tools.addView(separator())
        val erasing = toolState.tool == Tool.ERASER
        if (erasing) {
            for ((rubber, icon, label) in listOf(
                Triple(false, R.drawable.ic_erase_stroke, R.string.erase_strokes),
                Triple(true, R.drawable.ic_erase_area, R.string.rubber),
            )) {
                val mode = button(icon, label) { toolState.rubber = rubber; rebuildTools() }
                select(mode, toolState.rubber == rubber)
                tools.addView(mode, dp(48), dp(48))
            }
        } else {
            for ((color, name) in toolState.colors.take(3)) {
                tools.addView(swatch(color, name) { toolState.color = color; rebuildTools() }, dp(44), dp(44))
            }
            // The rest of the colours are in the tool's own panel.
            if (resources.configuration.screenWidthDp >= 700 && toolState.tool != Tool.SHAPE) {
                tools.addView(button(R.drawable.ic_plus, R.string.ink_colour) { showOptions(it) }, dp(40), dp(44))
            }
        }
        tools.addView(separator())
        val chosen = nearestPreset(toolState.sizeStep, toolState.presets)
        val looks = if (erasing) listOf(
            Triple(8, 8, R.string.small_eraser), Triple(14, 14, R.string.medium_eraser), Triple(22, 22, R.string.large_eraser),
        ) else listOf(
            Triple(22, 2, R.string.fine), Triple(22, 4, R.string.medium), Triple(22, 8, R.string.thick),
        )
        toolState.presets.zip(looks).forEach { (step, look) ->
            val (width, height, name) = look
            val preset = FrameLayout(this).apply {
                contentDescription = getString(name)
                isClickable = true
                isFocusable = true
                isSelected = step == chosen
                if (isSelected) background = rounded(TINT, 12)
                addView(
                    View(context).apply { background = rounded(INK, height) },
                    FrameLayout.LayoutParams(dp(width), dp(height), Gravity.CENTER),
                )
                setOnClickListener { toolState.sizeStep = step; rebuildTools() }
            }
            tools.addView(preset, dp(44), dp(44))
        }
    }

    private fun chip(label: Int, chosen: Boolean, onTap: () -> Unit) = text(getString(label), 14f).apply {
        gravity = Gravity.CENTER
        minWidth = dp(72)
        minHeight = dp(44)
        setPadding(dp(12), 0, dp(12), 0)
        chipLook(this, chosen)
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
    }

    /** A panel of rows of choices under a tool; [rows] is asked again after every tap. */
    private fun showChoices(anchor: View, title: Int, rows: () -> List<List<Triple<Int, Boolean, () -> Unit>>>) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(SURFACE, 20, LINE)
        }
        fun fill() {
            panel.removeAllViews()
            panel.addView(text(getString(title), 16f, INK, true))
            for (row in rows()) {
                val line = LinearLayout(this)
                for ((label, chosen, tap) in row) {
                    line.addView(
                        chip(label, chosen) { tap(); fill() },
                        LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) },
                    )
                }
                panel.addView(line, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
            }
        }
        fill()
        popup = PopupWindow(panel, -2, -2, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
            PenWatch.guard(this)
            showAsDropDown(anchor)
        }
    }

    private fun showLassoOptions(anchor: View) = showChoices(anchor, R.string.lasso_picks) {
        listOf(
            listOf(
                Triple(R.string.ink, toolState.lassoInk) { toolState.lassoInk = !toolState.lassoInk },
                Triple(R.string.highlighter, toolState.lassoHighlighter) {
                    toolState.lassoHighlighter = !toolState.lassoHighlighter
                },
                Triple(R.string.text_boxes, toolState.lassoText) { toolState.lassoText = !toolState.lassoText },
                Triple(R.string.pictures, toolState.lassoPictures) { toolState.lassoPictures = !toolState.lassoPictures },
            ),
            listOf(
                Triple(R.string.free_loop, !toolState.lassoRectangle) { toolState.lassoRectangle = false },
                Triple(R.string.shape_rectangle, toolState.lassoRectangle) { toolState.lassoRectangle = true },
            ),
        )
    }

    private fun showShapeOptions(anchor: View) = showChoices(anchor, R.string.shapes) {
        fun kind(label: Int, kind: ShapeKind) = Triple(label, toolState.shape == kind) { toolState.shape = kind }
        listOf(
            listOf(
                kind(R.string.shape_line, ShapeKind.LINE),
                kind(R.string.shape_arrow, ShapeKind.ARROW),
                kind(R.string.shape_rectangle, ShapeKind.RECTANGLE),
            ),
            listOf(kind(R.string.shape_ellipse, ShapeKind.ELLIPSE), kind(R.string.shape_triangle, ShapeKind.TRIANGLE)),
            listOf(
                Triple(R.string.dashed, toolState.shapeDashed) { toolState.shapeDashed = !toolState.shapeDashed },
                Triple(R.string.filled, toolState.shapeFill) { toolState.shapeFill = !toolState.shapeFill },
            ),
        )
    }

    private fun millimetres() = String.format(Locale.getDefault(), "%.1f", toolState.size * PT_TO_MM)

    private fun showOptions(anchor: View) {
        val label = text(getString(R.string.thickness_value, millimetres()), 14f, MUTED)
        var preview: View? = null
        val slider = SeekBar(this).apply {
            max = toolState.sizes.lastIndex
            progress = toolState.sizeStep
            contentDescription = getString(R.string.thickness)
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    toolState.sizeStep = value
                    label.text = getString(R.string.thickness_value, millimetres())
                    preview?.invalidate()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) = rebuildTools()
            })
        }
        val colors = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (four in toolState.colors.chunked(4)) {
            val line = LinearLayout(this)
            for ((color, name) in four) {
                line.addView(
                    swatch(color, name) {
                        toolState.color = color
                        popup?.dismiss()
                        rebuildTools()
                    },
                    LinearLayout.LayoutParams(0, dp(48), 1f),
                )
            }
            repeat(4 - four.size) { line.addView(View(this), LinearLayout.LayoutParams(0, dp(48), 1f)) }
            colors.addView(line, -1, -2)
        }
        val preview2 = LinePreview(this, toolState)
        preview = preview2
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(16))
            background = rounded(SURFACE, 20, LINE)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    text(getString(if (toolState.tool == Tool.HIGHLIGHTER) R.string.highlighter else R.string.pen), 17f, bold = true),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(button(R.drawable.ic_close, R.string.done) { popup?.dismiss() }, dp(40), dp(48))
            })
            addView(colors)
            addView(label)
            addView(slider, -1, dp(48))
            addView(preview2, -1, dp(56))
        }
        popup = PopupWindow(panel, dp(312), -2, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
            PenWatch.guard(this)
            showAsDropDown(anchor)
        }
    }

    private val settings by lazy { Settings(this) }
    /** The tool to go back to, for a swipe set to change tools. */
    private var previousTool = Tool.ERASER

    /** What a swipe near the nib does is chosen in Settings. */
    private fun swipe(by: Int) {
        val tool = toolState.tool
        val drawing = tool != Tool.HAND && tool != Tool.TEXT && tool != Tool.LASSO
        val said = when (settings.swipe) {
            Swipe.OFF -> return
            Swipe.TOOL -> {
                canvas.text.finish()
                canvas.deselect()
                toolState.tool = previousTool
                previousTool = tool
                toolName(toolState.tool)
            }
            Swipe.COLOUR -> {
                if (!drawing || tool == Tool.ERASER) return
                val colors = toolState.colors
                val next = colors[Math.floorMod(colors.indexOfFirst { it.first == toolState.color } + by, colors.size)]
                toolState.color = next.first
                getString(next.second)
            }
            Swipe.SIZE -> {
                if (!drawing) return
                toolState.sizeStep += by
                if (toolState.tool == Tool.ERASER) {
                    getString(listOf(R.string.small_eraser, R.string.medium_eraser, R.string.large_eraser)[toolState.sizeStep])
                } else getString(R.string.thickness_value, millimetres())
            }
        }
        announce(said)
    }

    /** Shows what the pencil just changed. */
    private fun announce(said: String) {
        rebuildTools()
        hud.text = said
        hud.visibility = View.VISIBLE
        hud.removeCallbacks(hideHud)
        hud.postDelayed(hideHud, 1200)
    }

    private fun switchTool(to: Tool) {
        canvas.text.finish()
        canvas.deselect()
        previousTool = toolState.tool
        toolState.tool = to
        announce(toolName(to))
    }

    /** What a double tap of the pencil does is chosen in Settings. */
    private fun doubleTapped() {
        val tool = toolState.tool
        when (settings.doubleTap) {
            PencilTap.OFF -> return
            // To the eraser, and from it back to what was in use.
            PencilTap.ERASER -> switchTool(
                if (tool != Tool.ERASER) Tool.ERASER
                else previousTool.takeIf { it != Tool.ERASER } ?: Tool.PEN,
            )
            PencilTap.TOOL -> switchTool(previousTool)
            PencilTap.COLOUR -> {
                if (tool != Tool.PEN && tool != Tool.HIGHLIGHTER && tool != Tool.SHAPE) return
                val colors = toolState.colors
                val next = colors[Math.floorMod(colors.indexOfFirst { it.first == toolState.color } + 1, colors.size)]
                toolState.color = next.first
                announce(getString(next.second))
            }
        }
        popup?.dismiss()
    }

    private val tapReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == DOUBLE_TAP_ACTION && notebook != 0L) doubleTapped()
        }
    }

    /** Only the note in front listens. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag") // the flag does not exist before Android 13
    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(DOUBLE_TAP_ACTION)
        // Exported, as the announcement comes from another app: OPPO's pencil service.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(tapReceiver, filter, RECEIVER_EXPORTED)
        else registerReceiver(tapReceiver, filter)
    }

    private fun toolName(tool: Tool) = getString(
        when (tool) {
            Tool.HIGHLIGHTER -> R.string.highlighter
            Tool.ERASER -> R.string.eraser
            Tool.LASSO -> R.string.lasso
            Tool.SHAPE -> R.string.shapes
            Tool.HAND -> R.string.hand
            Tool.TEXT -> R.string.text_box
            else -> R.string.pen
        },
    )

    private val pens by lazy { PenBook(this) }

    /** The pencil's swipe, and a pen's barrel buttons, arrive as a scroll or a button press. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        PenWatch.see(event)
        PenSetup.offer(this, event)
        val signal = PenSetup.signalOf(event)
        if (signal != null) {
            val id = PenSetup.idOf(event.device)
            when {
                event.actionMasked != MotionEvent.ACTION_SCROLL -> penSignal(signal, id)
                id == Pens.OPPO -> swipe(if (signal == Signal.WHEEL_UP) 1 else -1)
                // A pen's wheel: up is one button, down the other. A real mouse still scrolls.
                isPen(event, id) -> penSignal(signal, id)
                else -> canvas.scrollPage(event.getAxisValue(MotionEvent.AXIS_VSCROLL))
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    // shortcut: a pen that calls itself neither pen nor stylus scrolls the page until its buttons are learned in the pen setup.
    private fun isPen(event: MotionEvent, id: String) =
        event.isFromSource(InputDevice.SOURCE_STYLUS) || event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS ||
            Pens.looksLikePen(event.device?.name) || pens.learned(id)

    private fun penSignal(signal: Signal, id: String) =
        penButton(Pens.buttonFor(signal, pens.signal(id, 0), pens.signal(id, 1)), id)

    private var lastButton = 0L
    private var buttonBase: Tool? = null
    private var buttonTool: Tool? = null

    /** A barrel button: 0 is the one nearer the nib, 1 the far one. Pressed again, it goes back. */
    private fun penButton(which: Int, id: String) {
        val now = android.os.SystemClock.uptimeMillis()
        // One press can arrive as several events.
        if (notebook == 0L || now - lastButton < 300) return
        lastButton = now
        val to = when (pens.action(id, which)) {
            PenButton.ERASER -> Tool.ERASER
            PenButton.LASSO -> Tool.LASSO
            PenButton.HIGHLIGHTER -> Tool.HIGHLIGHTER
            PenButton.PEN -> Tool.PEN
            PenButton.OFF -> return
        }
        val current = toolState.tool
        if (current == to) {
            switchTool(buttonBase?.takeIf { it != to } ?: previousTool.takeIf { it != to } ?: Tool.PEN)
            buttonBase = null
        } else {
            // What was in use before the buttons took over, unless a button put us here.
            if (current != buttonTool) buttonBase = current
            switchTool(to)
        }
        buttonTool = to
        popup?.dismiss()
    }

    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Palm rejection research (bench app only): the volume keys mark what went wrong.
        if (Trace.enabled && (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                Trace.log(event.eventTime, if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) "mark wrong" else "mark ignored")
            }
            return true
        }
        if (event.isCtrlPressed && canvas.text.editor == null && event.keyCode == KeyEvent.KEYCODE_Z) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                step(event.isShiftPressed)
            }
            return true
        }
        PenSetup.signalOf(event)?.let { penSignal(it, PenSetup.idOf(event.device)); return true }
        if (canvas.text.editor == null && search == null && shortcut(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /** Ctrl+F search; Delete and Escape for a selection; Page keys between pages. */
    private fun shortcut(event: KeyEvent): Boolean {
        val run: () -> Unit = when {
            event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_F -> ({ openSearch() })
            event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL || event.keyCode == KeyEvent.KEYCODE_DEL ->
                if (canvas.selected) canvas::deleteSelected else return false
            event.keyCode == KeyEvent.KEYCODE_ESCAPE -> if (canvas.selected) canvas::deselect else return false
            event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> ({ canvas.turnPage(1) })
            event.keyCode == KeyEvent.KEYCODE_PAGE_UP -> ({ canvas.turnPage(-1) })
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) run()
        return true
    }
}

/** A sample line in the current colour and thickness, as it looks at normal zoom. */
private class LinePreview(context: android.content.Context, private val tool: ToolState) : View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val path = android.graphics.Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        // Shown on paper, whatever the theme.
        if (dark) canvas.drawColor(android.graphics.Color.WHITE)
        paint.color = tool.color
        // A page point is about 1.23 dp with the page fitted to this tablet.
        paint.strokeWidth = tool.size * 1.23f * resources.displayMetrics.density
        path.rewind()
        path.moveTo(w * 0.06f, h * 0.65f)
        path.cubicTo(w * 0.3f, 0f, w * 0.45f, h * 0.2f, w * 0.55f, h * 0.55f)
        path.cubicTo(w * 0.68f, h, w * 0.8f, h * 0.8f, w * 0.94f, h * 0.3f)
        canvas.drawPath(path, paint)
    }
}
