/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/** One undoable edit. */
class Edit(val added: List<StrokeData>, val removed: List<StrokeData>) {
    fun inverse() = Edit(removed, added)
}

class History(private val limit: Int = 500) {
    private val done = ArrayDeque<Edit>()
    private val undone = ArrayDeque<Edit>()

    val canUndo get() = done.isNotEmpty()
    val canRedo get() = undone.isNotEmpty()

    fun record(edit: Edit) {
        done.addLast(edit)
        if (done.size > limit) done.removeFirst()
        undone.clear()
    }

    /** Returns the edit to apply to the page, or null. */
    fun undo(): Edit? = done.removeLastOrNull()?.also { undone.addLast(it) }?.inverse()

    fun redo(): Edit? = undone.removeLastOrNull()?.also { done.addLast(it) }
}
