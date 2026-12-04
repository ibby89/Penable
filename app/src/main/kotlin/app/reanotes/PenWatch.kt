/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.util.Log
import android.view.MotionEvent
import android.widget.PopupWindow
import app.reanotes.core.PalmGuard

/** When the pencil was last seen in any window, so that pop-ups can reject a palm too. */
object PenWatch {
    private var last = -PalmGuard.HAND_MS

    private fun isPencil(event: MotionEvent) = event.getToolType(event.actionIndex).let {
        it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER
    }

    fun see(event: MotionEvent) {
        if (isPencil(event)) last = event.eventTime
    }

    /**
     * A resting hand must not close a tool pop-up or choose in it: soon after the
     * pencil, fingers outside it are ignored for longer than fingers inside it.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun guard(popup: PopupWindow) {
        var ignoring = false
        popup.contentView.setOnHoverListener { _, event ->
            see(event)
            false
        }
        popup.setTouchInterceptor { _, event ->
            see(event)
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val view = popup.contentView
                val outside = event.x < 0 || event.y < 0 || event.x >= view.width || event.y >= view.height
                val since = event.eventTime - last
                ignoring = !isPencil(event) && since < if (outside) PalmGuard.HAND_MS else PalmGuard.QUIET_MS
                // Temporary, with the rest of the palm log.
                if (ignoring) Log.i("Palm", "popup ignored outside=$outside sincePen=$since")
            }
            // A pencil joining a palm's gesture is still let through.
            ignoring && !isPencil(event)
        }
    }
}
