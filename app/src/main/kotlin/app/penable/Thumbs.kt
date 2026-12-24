/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import app.penable.core.Page
import java.util.concurrent.Executors

/** Small pictures of pages, drawn in the background and redrawn when a page changes. */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(24 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val ui = Handler(Looper.getMainLooper())
    /** Its own thread, so opening a notebook never waits for pictures. */
    private val painter = Executors.newSingleThreadExecutor()

    fun into(view: ImageView, page: Page, width: Int) {
        val file = Store.library.pageFile(page.id)
        val key = "${page.id}:${page.paper}:$width:${file.length()}:${file.lastModified()}"
        view.tag = key
        view.setImageBitmap(cache.get(key))
        if (cache.get(key) != null) return
        Store.read(page.id, painter) { content ->
            if (content == null || view.tag != key) return@read
            // One page that cannot be drawn must not stop the library from opening.
            runCatching { paint(page, content, width) }.onSuccess { bitmap ->
                ui.post {
                    cache.put(key, bitmap)
                    if (view.tag == key) view.setImageBitmap(bitmap)
                }
            }.onFailure { Log.e("Penable", "no picture of page ${page.id}", it) }
        }
    }

    private fun paint(page: Page, content: PageContent, width: Int): Bitmap {
        val scale = width / page.width
        // Only the top of an extremely long page.
        val height = (page.height * scale).toInt().coerceIn(1, width * 20)
        // PDF pages can only be painted into this format.
        val format = if (page.pdf != null) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        val bitmap = Bitmap.createBitmap(width, height, format)
        val canvas = Canvas(bitmap)
        val ref = page.pdf
        if (ref != null) check(Pdf.render(ref, bitmap, Matrix().apply { setScale(scale, scale) })) { "PDF not read" }
        canvas.scale(scale, scale)
        if (ref == null) PaperDrawing().draw(canvas, page)
        paintPage(canvas, content.texts.map { TextItem(it) }, content.strokes.map { it.toItem() })
        return bitmap
    }
}
