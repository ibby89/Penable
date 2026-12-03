/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/** One undoable edit. */
class Edit(
    val added: List<StrokeData>,
    val removed: List<StrokeData>,
    val page: Long = 0,
    val addedText: List<TextBox> = emptyList(),
    val removedText: List<TextBox> = emptyList(),
) {
    fun inverse() = Edit(removed, added, page, removedText, addedText)
}

class History(private val limit: Int = 500) {
    private val done = ArrayDeque<Edit>()
    private val undone = ArrayDeque<Edit>()

    val canUndo get() = done.isNotEmpty()
    val canRedo get() = undone.isNotEmpty()

    /** Forgets edits to pages that no longer exist. */
    fun keepPages(pages: Set<Long>) {
        done.removeAll { it.page !in pages }
        undone.removeAll { it.page !in pages }
    }

    /** The page the next undo or redo would change. */
    fun nextPage(redo: Boolean): Long? = (if (redo) undone else done).lastOrNull()?.page

    /** Takes back the record of a mark that turned out to be a tap, so undo skips it. */
    fun forget(strokeId: Long) {
        done.removeAll { e -> e.added.singleOrNull()?.id == strokeId && e.removed.isEmpty() }
    }

    fun record(edit: Edit) {
        done.addLast(edit)
        if (done.size > limit) done.removeFirst()
        undone.clear()
    }

    /** Returns the edit to apply to the page, or null. */
    fun undo(): Edit? = done.removeLastOrNull()?.also { undone.addLast(it) }?.inverse()

    fun redo(): Edit? = undone.removeLastOrNull()?.also { done.addLast(it) }
}
