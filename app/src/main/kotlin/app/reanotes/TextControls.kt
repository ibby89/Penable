/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.text.SpannableString
import android.text.Spanned
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import app.reanotes.core.Align
import app.reanotes.core.Font
import app.reanotes.core.LRM
import app.reanotes.core.ListKind
import app.reanotes.core.Mark
import app.reanotes.core.RLM
import app.reanotes.core.TextBox
import app.reanotes.core.forcedDirection
import app.reanotes.core.withDirection
import kotlin.math.roundToInt

private val SIZES = floatArrayOf(10f, 12f, 14f, 18f, 24f, 32f, 48f)

private val TEXT_COLOURS = listOf(
    INK to R.string.black,
    0xFF1D4E89.toInt() to R.string.blue,
    0xFFB3261E.toInt() to R.string.red,
    0xFF1E6B45.toInt() to R.string.green,
    0xFF7A3E9D.toInt() to R.string.purple,
    0xFF8A5300.toInt() to R.string.brown,
)

private val BACKGROUNDS = listOf(
    0 to R.string.none,
    0xFFFFF4C2.toInt() to R.string.yellow,
    0xFFDDF3E4.toInt() to R.string.green,
    0xFFDDE8F6.toInt() to R.string.blue,
    0xFFFBE0E0.toInt() to R.string.pink,
)

private val FONTS = listOf(
    Font.SANS to R.string.font_sans,
    Font.NASKH to R.string.font_naskh,
    Font.SERIF to R.string.font_serif,
    Font.MONO to R.string.font_mono,
)

private val ALIGNS = listOf(
    Triple(Align.START, R.drawable.ic_align_start, R.string.align_start),
    Triple(Align.CENTER, R.drawable.ic_align_center, R.string.align_center),
    Triple(Align.END, R.drawable.ic_align_end, R.string.align_end),
)

private fun Activity.chip(label: CharSequence, chosen: Boolean, onClick: (View) -> Unit): TextView =
    text(label, 15f, if (chosen) ACCENT else INK).apply {
        gravity = Gravity.CENTER
        minWidth = dp(44)
        setPadding(dp(10), 0, dp(10), 0)
        if (chosen) background = rounded(TINT, 12)
        isSelected = chosen
        isClickable = true
        // Never takes focus from the text being edited.
        isFocusable = false
        setOnClickListener(onClick)
    }

private fun styledLetter(letter: String, span: Any) =
    SpannableString(letter).apply { setSpan(span, 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }

/** The row of controls shown while text is being typed. */
class FormatBar(private val activity: Activity, private val editor: () -> TextEditor?, private val more: () -> Unit) {
    private val font = activity.chip("", false) { pickFont(it) }
    private val size = activity.text("", 15f).apply { gravity = Gravity.CENTER }
    private val bold = letter("B", BoldSpan(), R.string.bold, Mark.BOLD)
    private val italic = letter("I", ItalicSpan(), R.string.italic, Mark.ITALIC)
    private val underline = letter("U", UnderSpan(), R.string.underline, Mark.UNDERLINE)
    private val colour = View(activity)
    private val align = icon(R.drawable.ic_align_start, R.string.align_start) {
        editor()?.let { e -> e.restyle(e.box.copy(align = Align.entries[(e.box.align.ordinal + 1) % 3])) }
    }
    private val lists = listOf(
        ListKind.BULLET to icon(R.drawable.ic_bullets, R.string.bullets) { editor()?.toggleList(ListKind.BULLET) },
        ListKind.NUMBER to icon(R.drawable.ic_numbers, R.string.numbering) { editor()?.toggleList(ListKind.NUMBER) },
        ListKind.CHECK to icon(R.drawable.ic_checklist, R.string.checklist) { editor()?.toggleList(ListKind.CHECK) },
    )
    private val direction = activity.chip("", false) { editor()?.cycleDirection() }

    val view: View

    init {
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            val high = activity.dp(48)
            fun put(v: View, width: Int = -2) = addView(v, if (width > 0) activity.dp(width) else width, high)
            put(font)
            put(activity.chip("−", false) { step(-1) }.apply { contentDescription = activity.getString(R.string.smaller) }, 40)
            put(size, 28)
            put(activity.chip("+", false) { step(1) }.apply { contentDescription = activity.getString(R.string.larger) }, 40)
            put(bold, 40)
            put(italic, 40)
            put(underline, 40)
            colour.contentDescription = activity.getString(R.string.text_colour)
            colour.isClickable = true
            colour.setOnClickListener { pickColour(it) }
            put(colour, 44)
            put(align, 44)
            lists.forEach { put(it.second, 44) }
            put(icon(R.drawable.ic_outdent, R.string.outdent) { editor()?.indent(-1) }, 44)
            put(icon(R.drawable.ic_indent, R.string.indent) { editor()?.indent(1) }, 44)
            put(direction)
            put(icon(R.drawable.ic_more, R.string.style) { more() }, 44)
        }
        view = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(row, -2, -1)
        }
    }

    private fun letter(letter: String, span: Any, name: Int, mark: Mark) =
        activity.chip(styledLetter(letter, span), false) { editor()?.toggle(mark) }.apply {
            contentDescription = activity.getString(name)
        }

    private fun icon(image: Int, name: Int, onClick: () -> Unit) =
        activity.button(image, name) { onClick() }.apply { isFocusable = false }

    private fun mark(view: View, on: Boolean) {
        view.isSelected = on
        view.background = if (on) activity.rounded(ACCENT, 12) else null
        val tint = if (on) 0xFFFFFFFF.toInt() else INK
        if (view is ImageButton) view.imageTintList = ColorStateList.valueOf(tint)
        if (view is TextView) view.setTextColor(tint)
    }

    fun show(state: TextState) {
        val box = state.box
        font.text = activity.getString(FONTS.first { it.first == box.font }.second) + " ▾"
        size.text = state.size?.roundToInt()?.toString() ?: "–"
        mark(bold, state.bold)
        mark(italic, state.italic)
        mark(underline, state.underline)
        colour.background = swatch(activity, box.color, "", false) {}.background
        val (_, image, name) = ALIGNS.first { it.first == box.align }
        align.setImageResource(image)
        align.contentDescription = activity.getString(name)
        for ((kind, view) in lists) {
            mark(view, state.list == kind || (kind == ListKind.CHECK && state.list == ListKind.CHECKED))
        }
        direction.setText(
            when (state.forced) {
                RLM -> R.string.dir_rtl_short
                LRM -> R.string.dir_ltr_short
                else -> R.string.dir_auto
            },
        )
        direction.contentDescription = activity.getString(R.string.direction) + ": " + direction.text
    }

    private fun step(by: Int) {
        editor()?.resize { size ->
            val at = SIZES.indices.minBy { kotlin.math.abs(SIZES[it] - size) }
            SIZES[(at + by).coerceIn(SIZES.indices)]
        }
    }

    private fun popup(anchor: View, content: LinearLayout) = PopupWindow(content, -2, -2, true).also {
        content.background = activity.rounded(0xFFFFFFFF.toInt(), 14, LINE)
        content.setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
        it.setBackgroundDrawable(ColorDrawable(0))
        it.elevation = activity.dp(8).toFloat()
        // Leaves the keyboard where it is.
        it.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        PenWatch.guard(it)
        it.showAsDropDown(anchor)
    }

    private fun pickFont(anchor: View) {
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var window: PopupWindow? = null
        for ((value, name) in FONTS) {
            val item = activity.chip(activity.getString(name), editor()?.box?.font == value) {
                editor()?.let { e -> e.restyle(e.box.copy(font = value)) }
                window?.dismiss()
            }
            item.typeface = Fonts.face(value)
            list.addView(item, activity.dp(180), activity.dp(48))
        }
        window = popup(anchor, list)
    }

    private fun pickColour(anchor: View) {
        val row = LinearLayout(activity)
        var window: PopupWindow? = null
        for ((value, name) in TEXT_COLOURS) {
            row.addView(
                swatch(activity, value, activity.getString(name), editor()?.box?.color == value) {
                    editor()?.colour(value)
                    window?.dismiss()
                },
                activity.dp(44), activity.dp(44),
            )
        }
        window = popup(anchor, row)
    }
}

/** Every style option of a box, at the bottom of the screen. Changes apply at once. */
@SuppressLint("ViewConstructor")
class StyleSheet(
    private val activity: Activity,
    private var box: TextBox,
    private val wholeText: Boolean,
    private val pickSize: (Float) -> Unit,
    private val apply: (TextBox) -> Unit,
) : Dialog(activity, R.style.AppSheet) {
    private lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(28), activity.dp(16), activity.dp(28), activity.dp(24))
        }
        setContentView(ScrollView(context).apply { addView(body) })
        window?.apply {
            setBackgroundDrawable(ColorDrawable(0xFFFFFFFF.toInt()))
            setGravity(Gravity.BOTTOM)
            setLayout(-1, -2)
            // The box stays easy to see while its look changes.
            setDimAmount(0.1f)
        }
        build()
    }

    private fun change(next: TextBox) {
        box = next
        apply(next)
        build()
    }

    private fun row(title: Int, views: List<View>) {
        body.addView(activity.text(activity.getString(title), 13f, MUTED).apply { setPadding(0, activity.dp(12), 0, activity.dp(4)) })
        val line = LinearLayout(context)
        views.forEach { line.addView(it, -2, activity.dp(48)) }
        body.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(line) })
    }

    private fun colours(list: List<Pair<Int, Int>>, chosen: Int, pick: (Int) -> Unit) = list.map { (value, name) ->
        // White would not show, so no colour is said in words.
        if (value == 0) activity.chip(activity.getString(name), value == chosen) { pick(value) }
        else swatch(activity, value, activity.getString(name), value == chosen) { pick(value) }
            .apply { minimumWidth = activity.dp(48) }
    }

    private fun build() {
        body.removeAllViews()
        row(R.string.font, FONTS.map { (value, name) ->
            activity.chip(activity.getString(name), box.font == value) { change(box.copy(font = value)) }
                .apply { typeface = Fonts.face(value) }
        })
        row(R.string.size, SIZES.map { value ->
            activity.chip(value.toInt().toString(), box.size == value) {
                // While typing this sizes the selection, and the box itself stays as it was.
                pickSize(value)
                if (wholeText) box = box.copy(size = value)
                build()
            }
        })
        row(R.string.text_colour, colours(TEXT_COLOURS, box.color) { change(box.copy(color = it)) })
        row(R.string.box_background, colours(BACKGROUNDS, box.background) { change(box.copy(background = it)) })
        row(R.string.alignment, ALIGNS.map { (value, _, name) ->
            activity.chip(activity.getString(name), box.align == value) { change(box.copy(align = value)) }
        })
        // While typing, the formatting bar sets direction paragraph by paragraph.
        if (!wholeText) return
        val forced = forcedDirection(box.text)
        row(R.string.direction, listOf(
            null to R.string.dir_auto, RLM to R.string.dir_rtl, LRM to R.string.dir_ltr,
        ).map { (value, name) ->
            activity.chip(activity.getString(name), forced == value) { change(withDirection(box, value)) }
        })
    }
}
