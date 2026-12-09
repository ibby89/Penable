/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import app.penable.core.Entry
import app.penable.core.Library
import app.penable.core.ROOT

/**
 * What can be done to a note or folder from its three dots, in the library and in search.
 * [after] runs once a change is saved, to redraw the screen.
 */
class NoteMenu(private val activity: Activity, private val sharing: ShareSheet, private val after: () -> Unit) {
    private val library get() = Store.library

    fun show(entry: Entry, anchor: View) {
        PopupMenu(activity, anchor).apply {
            fun item(label: Int, run: () -> Unit) = menu.add(label).setOnMenuItemClickListener { run(); true }
            item(R.string.rename) { rename(entry) }
            if (!entry.isFolder) item(if (entry.pinned) R.string.unpin else R.string.pin) { done { pin(entry.id, !entry.pinned) } }
            if (!entry.isFolder) item(R.string.change_cover) { recolour(entry) }
            if (!entry.isFolder) item(R.string.share) { sharing.show(entry.id, entry.pages[0].id) }
            item(R.string.move) { chooseFolder(listOf(entry.id)) }
            item(R.string.duplicate) { duplicate(listOf(entry.id)) }
            item(R.string.delete) { delete(listOf(entry.id)) }
            show()
        }
    }

    fun rename(entry: Entry) {
        val name = EditText(activity).apply {
            setText(entry.name)
            setSingleLine()
            selectAll()
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.rename)
            .setView(FrameLayout(activity).apply { setPadding(activity.dp(20), activity.dp(8), activity.dp(20), 0); addView(name) })
            .setPositiveButton(R.string.rename) { _, _ ->
                val value = name.text.toString().trim()
                if (value.isNotEmpty()) done { rename(entry.id, value) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        name.requestFocus()
    }

    fun recolour(entry: Entry) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.change_cover)
            .setSingleChoiceItems(COVERS.map { activity.getString(it.second) }.toTypedArray(), entry.cover) { dialog, which ->
                dialog.dismiss()
                done { recolour(entry.id, which) }
            }
            .show()
    }

    fun chooseFolder(moving: List<Long>) {
        val targets = (listOf(ROOT to activity.getString(R.string.my_notes)) +
            library.folders().map { f -> f.id to library.path(f.id).joinToString(" / ") { it.name } }
                .sortedBy { it.second.lowercase() })
            .filter { (id, _) -> moving.any { library.canMove(it, id) } }
        AlertDialog.Builder(activity)
            .setTitle(R.string.move)
            .setItems(targets.map { it.second }.toTypedArray()) { _, which -> moveTo(moving, targets[which].first) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun moveTo(ids: List<Long>, target: Long) = done { ids.forEach { move(it, target) } }

    fun duplicate(ids: Collection<Long>) {
        val copies = ids.mapNotNull { library.get(it) }.map { it.id to activity.getString(R.string.copy_name, it.name) }
        done { copies.forEach { (id, name) -> duplicate(id, name) } }
    }

    fun delete(ids: List<Long>) = done { ids.forEach { delete(it) } }

    private fun done(work: Library.() -> Unit) = Store.change(work) { after() }
}
