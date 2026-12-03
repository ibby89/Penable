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

const val INK = 0xFF17202A.toInt()
const val CHROME = 0xFFF1F3F4.toInt()
const val ACCENT = 0xFF1D4E89.toInt()
const val TINT = 0xFFDDE8F6.toInt()
const val MUTED = 0xFF505A63.toInt()
const val LINE = 0xFFD5DADD.toInt()
const val DANGER = 0xFFB3261E.toInt()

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

/** Noto Naskh Arabic for Arabic; Latin falls back to the system font. */
val textFace: Typeface get() = Fonts.naskh
val boldFace: Typeface by lazy { Typeface.create(Fonts.naskh, Typeface.BOLD) }

/** Whether the interface or [value] needs the Arabic face. */
fun faceFor(value: CharSequence, bold: Boolean): Typeface =
    if (value.any { it in '؀'..'ۿ' || it in 'ݐ'..'ݿ' }) {
        if (bold) boldFace else textFace
    } else if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

fun Context.text(value: CharSequence, size: Float, color: Int = INK, bold: Boolean = false) =
    TextView(this).also {
        it.text = value
        it.typeface = faceFor(value, bold)
        // Naskh draws smaller than the Latin face at the same size.
        val naskh = textFace !== Typeface.DEFAULT && (it.typeface === textFace || it.typeface === boldFace)
        it.textSize = if (naskh) size * 1.15f else size
        it.setTextColor(color)
        // Names line up with the interface, whatever language they are in.
        it.textDirection = View.TEXT_DIRECTION_LOCALE
    }

fun Context.rounded(color: Int, radiusDp: Int, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radiusDp).toFloat()
    if (border != null) setStroke(dp(1), border)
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
        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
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
