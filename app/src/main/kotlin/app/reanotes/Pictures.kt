/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import app.reanotes.core.Picture
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SHOWN_PIXELS = 2048
private const val LARGE_BYTES = 2L shl 20

/** Stored pictures and their pixels. A picture's name is the digest of its bytes, so copies are shared. */
object Pictures {
    private val cache = object : LruCache<String, Bitmap>(64 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** No longer than [SHOWN_PIXELS] a side, upright; null if it cannot be read. */
    fun bitmap(name: String): Bitmap? = cache.get(name) ?: runCatching {
        decode(Store.library.imageFile(name), SHOWN_PIXELS)
    }.onFailure { Log.e("ReaNotes", "picture not read", it) }.getOrNull()?.also { cache.put(name, it) }

    fun decode(file: File, longest: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            // Drawn onto software canvases as well as the screen.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val side = maxOf(info.size.width, info.size.height)
            if (side > longest) {
                decoder.setTargetSize(
                    maxOf(1, (info.size.width.toLong() * longest / side).toInt()),
                    maxOf(1, (info.size.height.toLong() * longest / side).toInt()),
                )
            }
        }

    private fun store(source: File, type: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val name = digest.digest().take(16).joinToString("") { "%02x".format(it) } + "." + type
        val to = Store.library.imageFile(name)
        if (!to.exists()) {
            val part = File(to.path + ".tmp")
            source.copyTo(part, overwrite = true)
            check(part.renameTo(to))
        }
        source.delete()
        return name
    }

    /** A smaller copy, no longer than [longest] pixels, keeping any see-through parts. */
    private fun reduce(from: File, to: File, longest: Int, quality: Int): String {
        val bitmap = decode(from, longest)
        val type = if (bitmap.hasAlpha()) "png" else "jpg"
        to.outputStream().use {
            val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            check(bitmap.compress(format, quality, it))
        }
        bitmap.recycle()
        return type
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    /**
     * Copies the picture at [uri] into the library, asking about large ones as set
     * in Settings, then gives it to [done]. [shownPoints] is how wide it will be.
     */
    fun import(context: Context, uri: Uri, shownPoints: Float, done: (Picture) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val temp = File(app.cacheDir, "picture.tmp")
            val result = runCatching {
                app.contentResolver.openInputStream(uri)!!.use { input -> temp.outputStream().use { input.copyTo(it) } }
                var width = 0
                var height = 0
                var mime = ""
                // Reads the size, upright, without keeping the pixels.
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(temp)) { decoder, info, _ ->
                    width = info.size.width
                    height = info.size.height
                    mime = info.mimeType
                    decoder.setTargetSize(1, 1)
                }
                val aspect = height.toFloat() / width
                val type = when (mime) {
                    "image/png" -> "png"
                    "image/webp" -> "webp"
                    "image/gif" -> "gif"
                    "image/jpeg" -> "jpg"
                    else -> mime.substringAfter('/')
                }
                Triple(aspect, type, maxOf(width, height))
            }.onFailure { Log.w("ReaNotes", "not a picture: $it") }.getOrNull()
            if (result == null) {
                temp.delete()
                ui.post { Toast.makeText(app, R.string.picture_failed, Toast.LENGTH_LONG).show() }
                return@execute
            }
            val (aspect, type, side) = result
            val longPoints = shownPoints * maxOf(1f, aspect)
            offer(context, temp, type, side, longPoints) { file ->
                worker.execute {
                    val name = runCatching { store(file.first, file.second) }
                        .onFailure { Log.e("ReaNotes", "picture not stored", it) }.getOrNull()
                    app.cacheDir.listFiles { f -> f.name.startsWith("picture.") }?.forEach { it.delete() }
                    ui.post {
                        if (name != null) done(Picture(name, aspect))
                        else Toast.makeText(app, R.string.picture_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Gives [keep] the file to store and its type: the original or a smaller copy. */
    private fun offer(
        context: Context, original: File, type: String, side: Int, longPoints: Float,
        keep: (Pair<File, String>) -> Unit,
    ) {
        val settings = Settings(context)
        val always = settings.largeFiles
        val limits = Shrink.Level.entries.map { (it.dpi * longPoints / 72).roundToInt() }
        val large = original.length() > LARGE_BYTES || side > limits[0] * 2
        if (!large || always == LargeFiles.ORIGINAL) return keep(original to type)
        val choices = mutableListOf(original to type)
        Shrink.Level.entries.forEachIndexed { i, level ->
            val copy = File(original.parentFile, "picture.${level.name}")
            val made = runCatching { reduce(original, copy, minOf(side, limits[i]), level.quality) }.getOrNull()
            // A copy that failed or came out no smaller counts as the original.
            choices += if (made != null && copy.length() < original.length()) copy to made else original to type
        }
        if (always != LargeFiles.ASK) return keep(choices[if (always == LargeFiles.HIGH) 1 else 2])
        ui.post {
            val labels = listOf(R.string.keep_original, R.string.high_quality, R.string.compact).mapIndexed { i, label ->
                context.getString(label, Formatter.formatShortFileSize(context, choices[i].first.length()))
            }
            var picked = 1
            val remember = CheckBox(context).apply { setText(R.string.remember_choice) }
            fun finish(index: Int) {
                if (remember.isChecked) settings.largeFiles = LargeFiles.entries[index + 1]
                keep(choices[index])
            }
            AlertDialog.Builder(context)
                .setTitle(R.string.picture_size)
                .setSingleChoiceItems(labels.toTypedArray(), picked) { _, which -> picked = which }
                .setView(LinearLayout(context).apply {
                    setPadding(context.dp(20), 0, context.dp(20), 0)
                    addView(remember)
                })
                .setPositiveButton(R.string.insert) { _, _ -> finish(picked) }
                .setOnCancelListener { original.delete() }
                .show()
        }
    }
}

/** Chooses the part of a picture to show; the stored picture keeps all of it. */
fun cropPicture(context: Context, picture: Picture, done: (Picture) -> Unit) {
    val bitmap = Pictures.bitmap(picture.file) ?: return
    val dialog = Dialog(context, android.R.style.Theme_Material_NoActionBar)
    val view = CropView(context, bitmap, picture.turn, picture.shownCrop())
    fun action(label: Int, run: () -> Unit) = context.text(context.getString(label), 16f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        setPadding(context.dp(24), 0, context.dp(24), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { run() }
    }
    dialog.setContentView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(INK)
        addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(LinearLayout(context).apply {
            gravity = Gravity.END
            addView(action(R.string.cancel) { dialog.dismiss() }, -2, context.dp(56))
            addView(action(R.string.done) {
                dialog.dismiss()
                done(picture.cropped(view.crop))
            }, -2, context.dp(56))
        })
        fitsSystemWindows = true
    })
    dialog.show()
}

private class CropView(
    context: Context,
    private val bitmap: Bitmap,
    private val turn: Int,
    /** Left, top, right, bottom fractions of the picture as shown. */
    val crop: FloatArray,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val area = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint().apply { color = 0x99000000.toInt() }
    private val edge = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = Color.WHITE
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var horizontal = -1
    private var vertical = -1

    override fun onDraw(canvas: Canvas) {
        val sideways = turn % 2 == 1
        val w = (if (sideways) bitmap.height else bitmap.width).toFloat()
        val h = (if (sideways) bitmap.width else bitmap.height).toFloat()
        val margin = 24 * density
        val scale = minOf((width - 2 * margin) / w, (height - 2 * margin) / h)
        area.set(0f, 0f, w * scale, h * scale)
        area.offset((width - area.width()) / 2, (height - area.height()) / 2)
        canvas.save()
        canvas.translate(area.centerX(), area.centerY())
        canvas.rotate(turn * 90f)
        val across = if (sideways) area.height() else area.width()
        val down = if (sideways) area.width() else area.height()
        canvas.drawBitmap(bitmap, null, RectF(-across / 2, -down / 2, across / 2, down / 2), paint)
        canvas.restore()
        val box = box()
        canvas.drawRect(area.left, area.top, area.right, box.top, shade)
        canvas.drawRect(area.left, box.bottom, area.right, area.bottom, shade)
        canvas.drawRect(area.left, box.top, box.left, box.bottom, shade)
        canvas.drawRect(box.right, box.top, area.right, box.bottom, shade)
        canvas.drawRect(box, edge)
        for (x in floatArrayOf(box.left, box.right)) {
            for (y in floatArrayOf(box.top, box.bottom)) canvas.drawCircle(x, y, 10 * density, knob)
        }
    }

    private fun box() = RectF(
        area.left + crop[0] * area.width(), area.top + crop[1] * area.height(),
        area.left + crop[2] * area.width(), area.top + crop[3] * area.height(),
    )

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val box = box()
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // The nearer side in each direction: that corner follows the finger.
            horizontal = if (abs(event.x - box.left) < abs(event.x - box.right)) 0 else 2
            vertical = if (abs(event.y - box.top) < abs(event.y - box.bottom)) 1 else 3
        }
        if (area.width() <= 0) return true
        val u = ((event.x - area.left) / area.width()).coerceIn(0f, 1f)
        val v = ((event.y - area.top) / area.height()).coerceIn(0f, 1f)
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            crop[horizontal] = if (horizontal == 0) minOf(u, crop[2] - 0.05f) else maxOf(u, crop[0] + 0.05f)
            crop[vertical] = if (vertical == 1) minOf(v, crop[3] - 0.05f) else maxOf(v, crop[1] + 0.05f)
            invalidate()
        }
        return true
    }
}
