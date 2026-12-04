/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import app.reanotes.core.Paper

/* Graphite and red pen: selection is graphite, red only creates, DANGER only deletes.
 * These follow the tablet's dark theme and are for the interface only: pages,
 * ink and exports never use them. */
var dark = false
private fun pick(light: Long, night: Long) = (if (dark) night else light).toInt()

val INK get() = pick(0xFF232428, 0xFFE9EAEC)
/** The ground behind screens, and [SURFACE] for what sits on it. */
val CHROME get() = pick(0xFFF6F6F6, 0xFF141416)
val SURFACE get() = pick(0xFFFFFFFF, 0xFF1F2023)
val ACCENT get() = INK
val ON_ACCENT get() = SURFACE
val TINT get() = pick(0xFFE6E6EA, 0xFF2E2F34)
val MUTED get() = pick(0xFF585A61, 0xFFAAACB3)
val LINE get() = pick(0xFFDDDEE2, 0xFF37383E)
val CREATE get() = pick(0xFFB23A28, 0xFFFF9B87)
val ON_CREATE get() = pick(0xFFFFFFFF, 0xFF2A0F0A)
val DANGER get() = pick(0xFFA3261C, 0xFFFF8F84)
/** Handles, outlines and bars drawn over a page or picture, which stay as they are in the dark. */
const val ON_PAGE = 0xFF232428.toInt()

const val EXTRA_NOTEBOOK = "notebook"
const val EXTRA_PAGE = "page"

/** Notebook cover colours, stored by position: only ever add at the end. */
val COVERS = listOf(
    0xFF1D4E89.toInt() to R.string.blue,
    0xFF1E6B45.toInt() to R.string.green,
    0xFF5B4B8A.toInt() to R.string.purple,
    0xFF8A5300.toInt() to R.string.brown,
    0xFFB3261E.toInt() to R.string.red,
    0xFF505A63.toInt() to R.string.grey,
)

val PAPERS = listOf(
    Paper.PLAIN to R.string.paper_plain,
    Paper.RULED to R.string.paper_ruled,
    Paper.GRID to R.string.paper_grid,
    Paper.DOTS to R.string.paper_dots,
    Paper.UK_RULED to R.string.paper_uk_ruled,
    Paper.UK_SQUARED to R.string.paper_uk_squared,
    Paper.JP_A to R.string.paper_jp_a,
    Paper.JP_B to R.string.paper_jp_b,
)

fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

/** The interface face. Text boxes in notes keep their own fonts. */
fun face(bold: Boolean): Typeface = if (bold) boldFace else Fonts.ui
private val boldFace: Typeface by lazy { Typeface.create(Fonts.ui, Typeface.BOLD) }

fun Context.text(value: CharSequence, size: Float, color: Int = INK, bold: Boolean = false) =
    TextView(this).also {
        it.text = value
        it.typeface = face(bold)
        it.textSize = size
        it.setTextColor(color)
        // Names line up with the interface, whatever language they are in.
        it.textDirection = View.TEXT_DIRECTION_LOCALE
    }

fun Context.rounded(color: Int, radiusDp: Int, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radiusDp).toFloat()
    if (border != null) setStroke(dp(1), border)
}

/** A choice among a few: solid graphite when chosen, outlined when not. */
fun Context.chipLook(view: TextView, chosen: Boolean) {
    view.background = if (chosen) rounded(ACCENT, 22) else rounded(SURFACE, 22, LINE)
    view.setTextColor(if (chosen) ON_ACCENT else INK)
    view.isSelected = chosen
}

fun Context.button(icon: Int, label: Int, onClick: (View) -> Unit) = ImageButton(this).apply {
    setImageResource(icon)
    contentDescription = getString(label)
    tooltipText = getString(label)
    imageTintList = ColorStateList.valueOf(INK)
    background = null
    setOnClickListener(onClick)
}

fun swatch(context: Context, color: Int, name: String, chosen: Boolean, onPick: () -> Unit) = View(context).apply {
    background = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            paint.style = Paint.Style.FILL
            paint.color = color or 0xFF000000.toInt()
            canvas.drawCircle(x, y, context.dp(12).toFloat(), paint)
            if (dark) {
                // Black ink has to show against a dark bar.
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = context.dp(1).toFloat()
                paint.color = MUTED
                canvas.drawCircle(x, y, context.dp(12).toFloat(), paint)
                paint.color = INK
            }
            if (!isSelected) return
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dp(2).toFloat()
            canvas.drawCircle(x, y, context.dp(15).toFloat(), paint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(filter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
    contentDescription = name
    isSelected = chosen
    isClickable = true
    isFocusable = true
    setOnClickListener { onPick() }
}

/** Fills its width with the picture and shows it from the top, where writing starts. */
class TopCropImage(context: Context) : ImageView(context) {
    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bitmap: Bitmap?) {
        super.setImageBitmap(bitmap)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit()

    private fun fit() {
        val picture = drawable ?: return
        if (width == 0 || picture.intrinsicWidth <= 0) return
        val scale = width.toFloat() / picture.intrinsicWidth
        imageMatrix = Matrix().apply { setScale(scale, scale) }
    }
}

/** Keeps content clear of the status and navigation bars and the keyboard. */
@Suppress("DEPRECATION")
fun View.fitSystemBars(activity: Activity) {
    setOnApplyWindowInsetsListener { v, insets ->
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            v.setPadding(i.left, i.top, i.right, i.bottom)
        } else {
            v.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
            )
        }
        insets
    }
    activity.window.decorView.systemUiVisibility =
        if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
}

/** Names, renames or removes a page's bookmark. [changed] gets null to remove it. */
fun editBookmark(context: Context, current: String?, changed: (String?) -> Unit) {
    val name = EditText(context).apply {
        setSingleLine()
        setHint(R.string.bookmark_name)
        setText(current.orEmpty())
        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        setSelection(length())
    }
    val frame = FrameLayout(context).apply {
        setPadding(context.dp(20), context.dp(8), context.dp(20), 0)
        addView(name)
    }
    AlertDialog.Builder(context)
        .setTitle(R.string.bookmark)
        .setView(frame)
        .setPositiveButton(R.string.save) { _, _ -> changed(name.text.toString().trim()) }
        .setNegativeButton(R.string.cancel, null)
        .apply { if (current != null) setNeutralButton(R.string.remove) { _, _ -> changed(null) } }
        .show()
}

fun choosePaper(context: Context, current: Paper, chosen: (Paper) -> Unit) {
    AlertDialog.Builder(context)
        .setTitle(R.string.change_paper)
        .setSingleChoiceItems(
            PAPERS.map { context.getString(it.second) }.toTypedArray(),
            PAPERS.indexOfFirst { it.first == current },
        ) { dialog, which ->
            dialog.dismiss()
            chosen(PAPERS[which].first)
        }
        .show()
}
