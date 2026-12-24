/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import app.penable.core.Page
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * Small pictures of pages, drawn in the background, kept on disk and redrawn when a
 * page changes. All are one size, so that every screen shares them.
 */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(24 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val ui = Handler(Looper.getMainLooper())
    /** Its own thread, so opening a notebook waits for one picture at most. */
    private val painter = Executors.newSingleThreadExecutor()

    /**
     * Calls [done] on the UI thread with the page's picture, at once if it is in memory.
     * Nothing is read or drawn if it is no longer [wanted] when its turn comes.
     */
    fun load(context: Context, page: Page, wanted: () -> Boolean, done: (Bitmap) -> Unit) {
        val width = context.dp(180)
        val file = Store.library.pageFile(page.id)
        val key = "${page.id}:${page.paper}:$width:${file.length()}:${file.lastModified()}"
        cache.get(key)?.let { return done(it) }
        painter.execute {
            if (!wanted()) return@execute
            // One page that cannot be drawn must not stop the library from opening.
            runCatching {
                val kept = File(Store.library.pictureDir()!!, "${page.id}-.jpg")
                read(kept, key, page) ?: Store.readNow(page.id)?.let { content ->
                    paint(page, content, width).also { write(kept, key, it) }
                }
            }.onSuccess { bitmap ->
                if (bitmap != null) ui.post {
                    cache.put(key, bitmap)
                    done(bitmap)
                }
            }.onFailure { Log.e("Penable", "no picture of page ${page.id}", it) }
        }
    }

    // PDF pages can only be painted into the larger format.
    private fun format(page: Page) = if (page.pdf != null) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565

    /** One file a page: what it was drawn from, then the picture. */
    private fun read(kept: File, key: String, page: Page): Bitmap? = runCatching {
        DataInputStream(kept.inputStream().buffered()).use {
            if (it.readUTF() != key) return null
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inPreferredConfig = format(page) })
        }
    }.getOrNull()?.apply { setHasMipMap(true) }

    private fun write(kept: File, key: String, bitmap: Bitmap) {
        runCatching {
            val temp = File(kept.path + ".tmp")
            DataOutputStream(temp.outputStream().buffered()).use {
                it.writeUTF(key)
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)
            }
            temp.renameTo(kept)
        }.onFailure { Log.w("Penable", "picture not kept: $it") }
    }

    private fun paint(page: Page, content: PageContent, width: Int): Bitmap {
        val scale = width / page.width
        // Only the top of an extremely long page.
        val height = (page.height * scale).toInt().coerceIn(1, width * 20)
        val bitmap = Bitmap.createBitmap(width, height, format(page))
        val canvas = Canvas(bitmap)
        val ref = page.pdf
        if (ref != null) check(Pdf.render(ref, bitmap, Matrix().apply { setScale(scale, scale) })) { "PDF not read" }
        canvas.scale(scale, scale)
        if (ref == null) PaperDrawing().draw(canvas, page)
        paintPage(canvas, content.texts.map { TextItem(it) }, content.strokes.map { it.toItem() })
        // Shown smaller in lists.
        return bitmap.apply { setHasMipMap(true) }
    }
}

/**
 * A page's picture. It fills the width and shows the top, where writing starts, or
 * with [whole] the page is fitted in. One scrolled away before its turn is never drawn.
 */
@SuppressLint("ViewConstructor", "AppCompatCustomView")
class PageImage(context: Context, private val page: Page, private val whole: Boolean = false) : ImageView(context) {
    @Volatile private var shown = false

    init {
        scaleType = if (whole) ScaleType.FIT_CENTER else ScaleType.MATRIX
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        shown = true
        if (drawable == null) Thumbs.load(context, page, { shown }) {
            setImageBitmap(it)
            fit()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        shown = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit()

    private fun fit() {
        val picture = drawable ?: return
        if (whole || width == 0 || picture.intrinsicWidth <= 0) return
        val scale = width.toFloat() / picture.intrinsicWidth
        imageMatrix = Matrix().apply { setScale(scale, scale) }
    }
}

/** A page with rounded corners, and down its side the notebook's [colour] if it stands for one. */
fun Context.picture(page: Page?, colour: Int? = null, spineDp: Int = 8) = FrameLayout(this).apply {
    background = rounded(Color.WHITE, 10)
    foreground = rounded(0, 10, LINE)
    clipToOutline = true
    val spine = if (colour == null) 0 else dp(spineDp)
    if (page != null) addView(PageImage(context, page), FrameLayout.LayoutParams(-1, -1).apply { marginStart = spine })
    if (colour != null) addView(
        View(context).apply { setBackgroundColor(COVERS[colour.coerceIn(COVERS.indices)].first) },
        FrameLayout.LayoutParams(spine, -1, Gravity.START),
    )
}
