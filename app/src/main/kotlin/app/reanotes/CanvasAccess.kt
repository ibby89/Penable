/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider

/** Something on a page that a screen reader can reach. */
class Reachable(val key: Long, val sheet: Sheet, val bounds: RectF, val label: String, val box: TextItem?)

/**
 * Lets a screen reader walk the typed boxes, pictures and shapes in view and act
 * on them. Handwriting cannot be read aloud.
 */
class CanvasAccess(private val canvas: CanvasView) : AccessibilityNodeProvider() {
    private var shown = listOf<Reachable>()
    private var focused = -1

    private val context = canvas.context
    private val manager = context.getSystemService(AccessibilityManager::class.java)

    private fun inView(item: Reachable) = Rect().also { out ->
        val r = RectF(item.bounds).apply { offset(item.sheet.area.left, item.sheet.area.top) }
        canvas.pageToView.mapRect(r)
        r.roundOut(out)
    }

    private fun collect() = canvas.sheets.flatMap { sheet ->
        val boxes = sheet.texts.values.map {
            val label = when {
                it.box.picture == null -> context.getString(R.string.spoken_box, it.box.text)
                it.box.text.isEmpty() -> context.getString(R.string.spoken_picture_bare)
                else -> context.getString(R.string.spoken_picture, it.box.text)
            }
            Reachable(it.box.id, sheet, it.bounds, label, it)
        }
        val shapes = sheet.items?.values.orEmpty().filter { it.data.tool.isShape && it.data.size > 0 }
            .map { Reachable(it.data.id, sheet, it.bounds, context.getString(R.string.spoken_shape), null) }
        (boxes + shapes).sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    }.filter { Rect.intersects(inView(it), Rect(0, 0, canvas.width, canvas.height)) }

    private var hovered = -1

    /** A finger exploring the page: says which object is under it. */
    fun hover(event: MotionEvent): Boolean {
        if (!manager.isEnabled || !manager.isTouchExplorationEnabled) return false
        val x = event.x.toInt()
        val y = event.y.toInt()
        // The topmost, which is the last listed.
        val now = if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) -1
        else shown.indices.lastOrNull { inView(shown[it]).contains(x, y) } ?: -1
        if (now != hovered) {
            if (now >= 0) send(now, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (hovered >= 0) send(hovered, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
            hovered = now
        }
        return now >= 0
    }

    /** What is in view has changed. Costs nothing unless a screen reader is running. */
    fun changed() {
        if (manager.isEnabled) canvas.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    @Suppress("DEPRECATION")
    override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
        if (id == HOST_VIEW_ID) {
            val node = AccessibilityNodeInfo.obtain(canvas)
            canvas.onInitializeAccessibilityNodeInfo(node)
            shown = collect()
            val page = canvas.currentPage?.let { canvas.indexOf(it.id) + 1 } ?: 1
            node.contentDescription = context.getString(R.string.page_number, page)
            // The real views too (action bar, text editor), which a provider would otherwise hide.
            for (i in 0 until canvas.childCount) {
                canvas.getChildAt(i).takeIf { it.visibility == View.VISIBLE }?.let(node::addChild)
            }
            shown.indices.forEach { node.addChild(canvas, it) }
            return node
        }
        val item = shown.getOrNull(id) ?: return null
        val node = AccessibilityNodeInfo.obtain(canvas, id)
        node.packageName = context.packageName
        node.className = View::class.java.name
        node.setParent(canvas)
        node.contentDescription = item.label
        val bounds = inView(item)
        node.setBoundsInParent(bounds)
        val at = IntArray(2).also(canvas::getLocationOnScreen)
        bounds.offset(at[0], at[1])
        node.setBoundsInScreen(bounds)
        node.isVisibleToUser = true
        node.isEnabled = true
        node.isFocusable = true
        node.isClickable = true
        node.isAccessibilityFocused = focused == id
        node.addAction(
            if (focused == id) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS,
        )
        val typed = item.box != null && item.box.box.picture == null
        node.addAction(
            AccessibilityAction(
                AccessibilityNodeInfo.ACTION_CLICK, context.getString(if (typed) R.string.edit else R.string.select),
            ),
        )
        node.addAction(AccessibilityAction(R.id.action_select, context.getString(R.string.select)))
        node.addAction(AccessibilityAction(R.id.action_delete, context.getString(R.string.delete)))
        return node
    }

    override fun performAction(id: Int, action: Int, arguments: Bundle?): Boolean {
        val item = shown.getOrNull(id) ?: return false
        when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                focused = id
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                focused = -1
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
            }
            AccessibilityNodeInfo.ACTION_CLICK -> canvas.activate(item, edit = true)
            R.id.action_select -> canvas.activate(item, edit = false)
            R.id.action_delete -> canvas.remove(item)
            else -> return false
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun send(id: Int, type: Int) {
        if (!manager.isEnabled) return
        val event = AccessibilityEvent.obtain(type)
        event.packageName = context.packageName
        event.setSource(canvas, id)
        shown.getOrNull(id)?.let { event.contentDescription = it.label }
        canvas.parent?.requestSendAccessibilityEvent(canvas, event)
    }
}
