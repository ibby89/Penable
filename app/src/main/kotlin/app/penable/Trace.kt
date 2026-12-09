/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.content.Context
import java.io.File
import java.io.FileWriter

/**
 * What the touch rules decided, for palm rejection research (research/palm). Written only by
 * the separate bench app, to its own files folder; every other build ignores it. Times are
 * MotionEvent times, the same clock as the raw recordings (kernel seconds x 1000).
 */
object Trace {
    private var out: FileWriter? = null

    fun start(context: Context) {
        if (out != null || !context.packageName.endsWith(".bench")) return
        out = FileWriter(File(context.getExternalFilesDir(null), "decisions.log"), true)
    }

    fun log(time: Long, what: String) {
        out?.run { write("$time $what\n"); flush() }
    }
}
