/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.penable.core.Page
import app.penable.core.PageSize
import app.penable.core.Paper

/** The sheet for a new notebook or folder. Remembers the last cover, paper and size. */
class NewItemDialog(
    private val activity: Activity,
    private val parent: Long,
    private val importPdf: () -> Unit,
    private val importNote: () -> Unit,
    private val openNotes: () -> Unit,
    private val created: (Long, Boolean) -> Unit,
) : Dialog(activity, R.style.AppSheet) {
    private val prefs = activity.getSharedPreferences("library", Activity.MODE_PRIVATE)
    private var folder = false
    private var cover = prefs.getInt("cover", 0).coerceIn(COVERS.indices)
    private var paper = Settings(activity).paper.takeIf { it >= 0 }.let { fixed ->
        Paper.entries.getOrElse(fixed ?: prefs.getInt("paper", 1)) { Paper.RULED }
    }
    private var size = PageSize.entries.getOrElse(prefs.getInt("size", 0)) { PageSize.A4 }
    private lateinit var name: EditText
    private lateinit var body: LinearLayout
    private var paperScroll = 0

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        name = EditText(context).apply {
            setSingleLine()
            hint = today()
            background = activity.rounded(SURFACE, 14, LINE)
            setPaddingRelative(activity.dp(16), 0, activity.dp(16), 0)
        }
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(28), activity.dp(20), activity.dp(28), activity.dp(20))
        }
        setContentView(ScrollView(context).apply { addView(body) })
        window?.apply {
            setBackgroundDrawable(GradientDrawable().apply {
                setColor(SURFACE)
                val r = activity.dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            })
            setGravity(Gravity.BOTTOM)
            setLayout(-1, -2)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        fill()
    }

    private fun label(value: Int) = activity.text(activity.getString(value), 13f, MUTED, true).apply {
        setPadding(0, activity.dp(14), 0, activity.dp(6))
    }

    private fun chip(value: Int, chosen: Boolean, pick: () -> Unit) = chip(activity.getString(value), chosen, pick)

    private fun chip(value: String, chosen: Boolean, pick: () -> Unit): TextView =
        activity.text(value, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(activity.dp(18), 0, activity.dp(18), 0)
            activity.chipLook(this, chosen)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                pick()
                if (isShowing) fill()
            }
        }

    private fun row(views: List<View>) = LinearLayout(context).apply {
        views.forEach {
            addView(it, LinearLayout.LayoutParams(-2, activity.dp(44)).apply { marginEnd = activity.dp(8) })
        }
    }

    private fun fill() {
        body.removeAllViews()
        (name.parent as? LinearLayout)?.removeView(name)
        // Scrolls where the choices are wider than the screen.
        val kinds = row(listOf(
            chip(R.string.notebook, !folder) { folder = false },
            chip(R.string.folder, folder) { folder = true },
            // Goes straight to the file picker.
            chip(R.string.import_pdf, false) {
                dismiss()
                importPdf()
            },
            chip(R.string.open_notes_file, false) {
                dismiss()
                openNotes()
            },
            chip(R.string.import_notability, false) {
                dismiss()
                importNote()
            },
        ))
        body.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(kinds)
        })
        body.addView(label(R.string.name))
        body.addView(name, -1, activity.dp(52))
        if (!folder) {
            body.addView(label(R.string.cover))
            body.addView(LinearLayout(context).apply {
                COVERS.forEachIndexed { i, (color, title) ->
                    addView(
                        swatch(context, color, activity.getString(title), i == cover) { cover = i; fill() },
                        activity.dp(48), activity.dp(48),
                    )
                }
            })
            body.addView(label(R.string.paper))
            // Wider with larger text, so that names do not break inside words.
            val wide = (activity.dp(72) * activity.resources.configuration.fontScale.coerceIn(1f, 2f)).toInt()
            val papers = LinearLayout(context).apply {
                for ((kind, title) in PAPERS) {
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        addView(PaperSample(Page(0, kind, PageSize.A5), kind == paper), wide, activity.dp(100))
                        addView(activity.text(activity.getString(title), 13f).apply { gravity = Gravity.CENTER }, wide, -2)
                        isClickable = true
                        isFocusable = true
                        isSelected = kind == paper
                        contentDescription = activity.getString(title)
                        setOnClickListener {
                            paper = kind
                            if (kind == Paper.UK_RULED || kind == Paper.UK_SQUARED) size = PageSize.EXERCISE
                            if (kind == Paper.JP_A || kind == Paper.JP_B) size = PageSize.B5
                            fill()
                        }
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = activity.dp(16) })
                }
            }
            body.addView(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(papers)
                post { scrollTo(paperScroll, 0) }
                setOnScrollChangeListener { _, x, _, _, _ -> paperScroll = x }
            })
            body.addView(label(R.string.size))
            val names = listOf("A4", "A5", "Letter", "B5", activity.getString(R.string.size_exercise))
            body.addView(row(names.mapIndexed { i, title ->
                chip(title, size.ordinal == i) { size = PageSize.entries[i] }
            }))
        }
        body.addView(LinearLayout(context).apply {
            gravity = Gravity.END
            setPadding(0, activity.dp(18), 0, 0)
            addView(activity.text(activity.getString(R.string.cancel), 16f).apply {
                gravity = Gravity.CENTER
                setPadding(activity.dp(20), 0, activity.dp(20), 0)
                setOnClickListener { dismiss() }
            }, -2, activity.dp(48))
            addView(activity.text(activity.getString(R.string.create), 16f, ON_CREATE, true).apply {
                gravity = Gravity.CENTER
                setPadding(activity.dp(28), 0, activity.dp(28), 0)
                background = activity.rounded(CREATE, 24)
                setOnClickListener { create(this) }
            }, -2, activity.dp(48))
        })
    }

    /** A new note's name unless one is typed: the day, as in Wed 9 Dec 2026. */
    private fun today() = java.text.SimpleDateFormat("EEE d MMM yyyy", java.util.Locale.getDefault()).format(java.util.Date())

    private fun create(button: View) {
        button.isEnabled = false // one tap, one notebook
        val title = name.text.toString().trim().ifEmpty {
            if (folder) activity.getString(R.string.untitled_folder) else today()
        }
        prefs.edit().putInt("cover", cover).putInt("paper", paper.ordinal).putInt("size", size.ordinal).apply()
        var id = 0L
        val isFolder = folder
        Store.change({
            id = if (isFolder) createFolder(parent, title).id
            else createNotebook(parent, title, cover, paper, size).id
        }) {
            dismiss()
            if (id != 0L) created(id, isFolder)
        }
    }

    private inner class PaperSample(private val page: Page, private val chosen: Boolean) : View(context) {
        private val drawing = PaperDrawing()

        override fun onDraw(canvas: android.graphics.Canvas) {
            val inset = activity.dp(3).toFloat()
            canvas.save()
            canvas.translate(inset, inset)
            // Part of a page at a scale where the pattern can be seen.
            canvas.clipRect(0f, 0f, width - 2 * inset, height - 2 * inset)
            canvas.scale(activity.dp(1) / 2f, activity.dp(1) / 2f)
            drawing.draw(canvas, page)
            canvas.restore()
            val frame = activity.rounded(0, 8, if (chosen) ACCENT else LINE)
            if (chosen) frame.setStroke(activity.dp(3), ACCENT)
            frame.setBounds(0, 0, width, height)
            frame.draw(canvas)
        }
    }
}
