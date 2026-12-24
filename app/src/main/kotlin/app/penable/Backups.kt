/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import app.penable.core.staleBackups
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import app.penable.core.Backup
import app.penable.core.Library
import app.penable.core.ROOT
import app.penable.core.WrongPassword
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

const val NOTES_TYPE = "application/vnd.reanotes"
// New files; ".reanotes" ones from before the rename open as before. The MIME type stays.
const val NOTES_SUFFIX = ".penable"
private const val AUTO = "Penable auto "
private const val PAGES_AT_ONCE = 16
private const val DAY = 24L * 60 * 60 * 1000

/** What reading a file came to. */
enum class Restored { DONE, PASSWORD, FAILED }

/** Writing and reading backups and shared notebooks, off the screen's thread. */
object Backups {
    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    fun prefs(context: Context) = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    /**
     * A copy of the library, or of [ids] alone. PDFs and pictures are never altered
     * once written, so they are read where they are; what does change is copied
     * between saves, a few pages at a time so that a note being opened never waits long.
     */
    private fun snapshot(context: Context, ids: List<Long>?): Pair<File, List<Pair<String, File>>> {
        val staging = File(context.cacheDir, "backup-staging")
        staging.deleteRecursively()
        staging.mkdirs()
        if (ids != null) return staging to Store.onDisk {
            Library(staging).merge(Store.library, ROOT, ids, shared = true)
            Backup.filesOf(staging)
        }
        fun copy(files: List<Pair<String, File>>) = files.mapNotNull { (name, file) ->
            // A page deleted for good since the list was made.
            if (file.isFile) name to file.copyTo(File(staging, name), overwrite = true) else null
        }
        val (index, pages) = Store.onDisk {
            val (first, rest) = Backup.filesOf(context.filesDir).partition { it.first == "library.rnl" }
            copy(first) to rest.filter { it.first.startsWith("pages/") }
        }
        val copied = pages.chunked(PAGES_AT_ONCE).flatMap { Store.onDisk { copy(it) } }
        // Listed last, so that a picture put on a page meanwhile is there too.
        val others = Store.onDisk { Backup.filesOf(context.filesDir).filter { it.first.startsWith("pdf/") || it.first.startsWith("images/") } }
        return staging to index + copied + others
    }

    /** Writes everything, or one notebook, to [to]. Call off the UI thread. */
    private fun writeNow(context: Context, to: Uri, ids: List<Long>?, password: String?) {
        val (staging, files) = snapshot(context, ids)
        try {
            context.contentResolver.openOutputStream(to, "wt")!!.use { Backup.write(files, it, password) }
        } finally {
            staging.deleteRecursively()
        }
    }

    fun write(context: Context, to: Uri, password: String?, done: (Boolean) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val ok = runCatching { writeNow(app, to, null, password) }
                .onFailure { Log.e("Penable", "backup failed", it) }.isSuccess
            if (ok) noted(app)
            ui.post { done(ok) }
        }
    }

    /** One notebook as a file that opens in Penable elsewhere. */
    fun notebook(context: Context, id: Long, to: File, done: (Boolean) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val ok = runCatching {
                val (staging, files) = snapshot(app, listOf(id))
                to.outputStream().use { Backup.write(files, it) }
                staging.deleteRecursively()
            }.onFailure { Log.e("Penable", "notebook not written", it) }.isSuccess
            ui.post { done(ok) }
        }
    }

    /** Whether the file asks for a password. Null when it is not one of ours. */
    fun inspect(context: Context, from: Uri, done: (Boolean?) -> Unit) {
        worker.execute {
            val locked = runCatching {
                context.contentResolver.openInputStream(from)!!.use { Backup.needsPassword(it) }
            }.getOrNull()
            ui.post { done(locked) }
        }
    }

    /**
     * Brings the notebooks in [from] into [parent], or into a new folder named
     * [folder]. With [replace], what was here then goes to Recently deleted.
     * Nothing changes unless all of it arrives.
     */
    fun read(
        context: Context, from: Uri, password: String?, parent: Long, folder: String?, replace: Boolean,
        done: (Restored) -> Unit,
    ) {
        val app = context.applicationContext
        worker.execute {
            val staging = File(app.cacheDir, "restore")
            staging.deleteRecursively()
            staging.mkdirs()
            val result = try {
                app.contentResolver.openInputStream(from)!!.use { Backup.read(it, staging, password) }
                val source = Library(staging)
                if (source.all().isEmpty()) Restored.FAILED else {
                    Store.onDisk {
                        val library = Store.library
                        val old = if (replace) library.children(ROOT) else emptyList()
                        val into = if (folder == null) parent else library.createFolder(parent, folder).id
                        try {
                            library.merge(source, into)
                        } catch (e: Throwable) {
                            if (folder != null) library.destroy(into)
                            throw e
                        }
                        old.forEach { library.delete(it.id) }
                    }
                    Restored.DONE
                }
            } catch (e: WrongPassword) {
                Restored.PASSWORD
            } catch (e: Exception) {
                Log.e("Penable", "restore failed", e)
                Restored.FAILED
            }
            staging.deleteRecursively()
            ui.post { done(result) }
        }
    }

    private fun noted(context: Context) =
        prefs(context).edit().putLong("last", System.currentTimeMillis()).apply()

    /** Backs up to the chosen folder if it is switched on, a day has passed and notes have changed. */
    fun automatic(context: Context) {
        val app = context.applicationContext
        val prefs = prefs(app)
        val tree = prefs.getString("tree", null)?.let(Uri::parse) ?: return
        if (!prefs.getBoolean("auto", false)) return
        worker.execute {
            val last = prefs.getLong("autoLast", 0)
            val now = System.currentTimeMillis()
            if (now - last < DAY || Store.library.lastModified() <= last) return@execute
            runCatching {
                val resolver = app.contentResolver
                // Android may stop the app part way. What that left would count as a good backup.
                prefs.getString("unfinished", null)?.let {
                    runCatching { DocumentsContract.deleteDocument(resolver, Uri.parse(it)) }
                        .onFailure { e -> Log.w("Penable", "unfinished backup not deleted: $e") }
                    prefs.edit().remove("unfinished").commit()
                }
                val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val name = AUTO + SimpleDateFormat("yyyy-MM-dd HHmm", Locale.US).format(Date(now)) + NOTES_SUFFIX
                val to = DocumentsContract.createDocument(resolver, folder, NOTES_TYPE, name)!!
                prefs.edit().putString("unfinished", to.toString()).commit()
                try {
                    writeNow(app, to, null, prefs.getString("password", null))
                } catch (e: Exception) {
                    DocumentsContract.deleteDocument(resolver, to)
                    prefs.edit().remove("unfinished").apply()
                    throw e
                }
                prefs.edit().putLong("autoLast", now).putBoolean("autoFailed", false).remove("unfinished").commit()
                noted(app)
                prune(app, tree, prefs.getInt("keep", 5))
            }.onFailure {
                Log.e("Penable", "automatic backup failed", it)
                prefs.edit().putBoolean("autoFailed", true).apply()
            }
        }
    }

    /** Removes the oldest automatic backups beyond [keep]; no other file is touched. */
    private fun prune(context: Context, tree: Uri, keep: Int) {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val ours = mutableListOf<Pair<String, String>>()
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use {
            while (it.moveToNext()) {
                val name = it.getString(1)
                // Some file apps change the ending, so only the start is relied on.
                ours += name to it.getString(0)
            }
        }
        val stale = staleBackups(ours.map { it.first }, keep).toSet()
        ours.filter { it.first in stale }.forEach {
            DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, it.second))
        }
    }
}
