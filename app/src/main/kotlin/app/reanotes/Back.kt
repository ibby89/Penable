/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Takes the back gesture only while there is something inside the screen to go
 * back from, so Android can still preview leaving the app otherwise.
 * Before Android 13 the activity's onBackPressed must call [handle].
 */
class Back(private val activity: Activity, private val action: () -> Unit) {
    private var callback: Any? = null
    private var wanted = false

    fun set(enabled: Boolean) {
        wanted = enabled
        if (Build.VERSION.SDK_INT < 33) return
        val registered = callback as OnBackInvokedCallback?
        if (enabled && registered == null) {
            val added = OnBackInvokedCallback { action() }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, added,
            )
            callback = added
        } else if (!enabled && registered != null) {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(registered)
            callback = null
        }
    }

    fun handle(): Boolean {
        if (wanted) action()
        return wanted
    }
}
