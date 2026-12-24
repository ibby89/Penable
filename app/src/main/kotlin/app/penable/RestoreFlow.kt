/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

/** Asks for a password; [given] gets null if the user would rather not. */
fun askPassword(activity: Activity, title: String, message: Int, given: (String?) -> Unit) {
    val field = EditText(activity).apply {
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint = activity.getString(R.string.password)
    }
    val dialog = AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(FrameLayout(activity).apply {
            setPadding(activity.dp(20), activity.dp(8), activity.dp(20), 0)
            addView(field)
        })
        .setPositiveButton(android.R.string.ok) { _, _ -> given(field.text.toString()) }
        .setNegativeButton(R.string.cancel) { _, _ -> given(null) }
        .setOnCancelListener { given(null) }
    if (message != 0) dialog.setMessage(message)
    dialog.show()
}

/**
 * Opens a backup or a shared notebook. A [backup] asks how to bring it back;
 * a notebook simply arrives in [parent].
 */
fun openNotesFile(activity: Activity, from: Uri, parent: Long, backup: Boolean, done: () -> Unit) {
    fun failed() = Toast.makeText(activity, R.string.not_notes_file, Toast.LENGTH_LONG).show()

    fun run(password: String?, folder: String?, replace: Boolean) {
        val waiting = AlertDialog.Builder(activity).setMessage(R.string.restoring).setCancelable(false).show()
        Backups.read(activity, from, password, parent, folder, replace) { result ->
            if (activity.isDestroyed) return@read
            waiting.dismiss()
            when (result) {
                Restored.DONE -> {
                    Toast.makeText(activity, R.string.restored, Toast.LENGTH_SHORT).show()
                    done()
                }
                Restored.PASSWORD -> askPassword(activity, activity.getString(R.string.password), R.string.wrong_password) {
                    if (it != null) run(it, folder, replace)
                }
                Restored.FAILED -> failed()
            }
        }
    }

    fun how(password: String?) {
        if (!backup) return run(password, null, false)
        var replace = false
        val folder = activity.getString(
            R.string.restored_folder, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date()),
        )
        AlertDialog.Builder(activity)
            .setTitle(R.string.restore)
            .setSingleChoiceItems(
                arrayOf(activity.getString(R.string.restore_alongside), activity.getString(R.string.restore_replace)), 0,
            ) { _, which -> replace = which == 1 }
            .setPositiveButton(R.string.restore) { _, _ -> run(password, if (replace) null else folder, replace) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    Backups.inspect(activity, from) { locked ->
        if (activity.isDestroyed) return@inspect
        when (locked) {
            null -> failed()
            true -> askPassword(activity, activity.getString(R.string.password), 0) { if (it != null) how(it) }
            false -> how(null)
        }
    }
}
