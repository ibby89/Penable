/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import app.reanotes.core.Page
import app.reanotes.core.pdf.Encrypted
import java.io.File
import java.util.concurrent.Executors

/** Asks how to share a notebook as a PDF, builds it, then sends or saves it. */
class ShareSheet(private val activity: Activity, private val saveRequest: Int) {
    private var built: File? = null

    fun show(notebook: Long, current: Long) {
        val book = Store.library.get(notebook) ?: return
        val all = book.pages.withIndex().map { it.index to it.value }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(8), activity.dp(20), 0)
        }
        fun group(title: Int, vararg choices: Pair<Int, Boolean>): RadioGroup {
            content.addView(activity.text(activity.getString(title), 13f, MUTED).apply { setPadding(0, activity.dp(8), 0, 0) })
            val group = RadioGroup(activity)
            choices.forEachIndexed { i, (label, usable) ->
                group.addView(
                    RadioButton(activity).apply {
                        id = View.generateViewId()
                        setText(label)
                        textSize = 16f
                        isEnabled = usable
                        minHeight = activity.dp(48)
                    },
                )
            }
            group.check(group.getChildAt(0).id)
            content.addView(group)
            return group
        }
        val format = group(
            R.string.share_format, R.string.keep_selectable to true, R.string.flattened to true,
            R.string.share_notebook to true,
        )
        val range = group(
            R.string.share_pages, R.string.pages_all to true, R.string.pages_this to true,
            R.string.pages_marked to all.any { it.second.bookmark != null },
        )
        fun start(save: Boolean) {
            fun chosen(group: RadioGroup) = group.indexOfChild(group.findViewById(group.checkedRadioButtonId))
            if (chosen(format) == 2) return notebookFile(notebook, book.name, save)
            val pages = when (chosen(range)) {
                1 -> all.filter { it.second.id == current }
                2 -> all.filter { it.second.bookmark != null }
                else -> all
            }
            if (pages.isNotEmpty()) build(book.name, pages, chosen(format) == 0, save)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.share)
            .setView(content)
            .setPositiveButton(R.string.share) { _, _ -> start(false) }
            .setNegativeButton(R.string.save_to_device) { _, _ -> start(true) }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun safe(name: String) =
        name.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), " ").trim().trimStart('.').take(60).ifEmpty { "notes" }

    private fun notebookFile(id: Long, name: String, save: Boolean) {
        val folder = ShareProvider.folder(activity)
        folder.deleteRecursively()
        folder.mkdirs()
        val file = File(folder, safe(name) + NOTES_SUFFIX)
        Backups.notebook(activity, id, file) { ok ->
            if (activity.isDestroyed) return@notebook
            if (!ok) Toast.makeText(activity, R.string.export_failed, Toast.LENGTH_LONG).show()
            else if (save) saveAs(file) else send(file)
        }
    }

    private fun type(file: File) = if (file.name.endsWith(NOTES_SUFFIX)) NOTES_TYPE else "application/pdf"

    private fun build(name: String, pages: List<Pair<Int, Page>>, selectable: Boolean, save: Boolean) {
        val message = activity.text(activity.getString(R.string.preparing_pdf), 16f).apply {
            setPadding(activity.dp(24), activity.dp(20), activity.dp(24), activity.dp(20))
        }
        val waiting = AlertDialog.Builder(activity).setView(message).setCancelable(false).show()
        worker.execute {
            val folder = ShareProvider.folder(activity)
            folder.deleteRecursively()
            folder.mkdirs()
            val file = File(folder, safe(name) + ".pdf")
            val result = runCatching {
                val export = Export(activity) { page, of ->
                    activity.runOnUiThread {
                        message.text = activity.getString(R.string.preparing_page, page, of)
                    }
                }
                if (selectable) export.selectable(pages, file) else export.flattened(pages, file)
            }
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                waiting.dismiss()
                val error = result.exceptionOrNull()
                if (error == null) {
                    if (save) saveAs(file) else send(file)
                } else {
                    Log.e("ReaNotes", "export failed", error)
                    Toast.makeText(
                        activity,
                        if (error is Encrypted) R.string.export_protected else R.string.export_failed,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun send(file: File) {
        val uri = ShareProvider.uri(activity, file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType(type(file))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(file.name, uri)
        activity.startActivity(Intent.createChooser(intent, null))
    }

    private fun saveAs(file: File) {
        built = file
        @Suppress("DEPRECATION")
        activity.startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type(file)).putExtra(Intent.EXTRA_TITLE, file.name),
            saveRequest,
        )
    }

    /** The place chosen in the system's save screen. */
    fun save(to: Uri?) {
        // The screen may have been rebuilt meanwhile: the newest file is still there.
        val file = built ?: ShareProvider.folder(activity).listFiles()?.firstOrNull() ?: return
        if (to == null) return
        worker.execute {
            val ok = runCatching {
                activity.contentResolver.openOutputStream(to, "wt")!!.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
            }.onFailure { Log.e("ReaNotes", "not saved", it) }.isSuccess
            activity.runOnUiThread {
                Toast.makeText(activity, if (ok) R.string.saved else R.string.export_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
    }
}
