/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import app.reanotes.core.Align
import app.reanotes.core.LRM
import app.reanotes.core.ListKind
import app.reanotes.core.Mark
import app.reanotes.core.RLM
import app.reanotes.core.Span
import app.reanotes.core.TextBox
import app.reanotes.core.covered
import app.reanotes.core.editLists
import app.reanotes.core.fitted
import app.reanotes.core.mark
import app.reanotes.core.merged

/**
 * An invisible character that holds the bullet of an empty last line, because
 * Android cannot style a line with nothing on it. Never saved.
 */
private class Filler

private const val ZERO_WIDTH = '\u200B'

/** How the text at the cursor looks, for the formatting bar. */
data class TextState(
    val box: TextBox,
    val bold: Boolean,
    val italic: Boolean,
    val underline: Boolean,
    val list: ListKind,
    /** The forced direction mark of the cursor's paragraph, or null when automatic. */
    val forced: Char?,
)

/**
 * The live editor for one box, laid out exactly as [TextItem] draws it and scaled
 * into place. Typing, selection, the keyboard, bidirectional cursor movement,
 * stylus handwriting and undo are all Android's own.
 */
@SuppressLint("ViewConstructor", "AppCompatCustomView")
class TextEditor(context: Context, box: TextBox) : EditText(context) {
    var box = box
        private set
    private var lists = fitted(box.lists, box.text)
    private var changing = false
    private var removedBreaks = 0
    /** Styles switched on or off at the cursor, for what is typed next. */
    private val pending = HashMap<Mark, Boolean>()
    private var pendingAt = -1

    var onState: () -> Unit = {}
    /** The text or cursor moved, so it may need scrolling into view. */
    var onCaret: () -> Unit = {}

    init {
        setPadding(PAD_X, PAD_Y, PAD_X, PAD_Y)
        includeFontPadding = false
        isFallbackLineSpacing = true
        breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        gravity = Gravity.TOP or Gravity.START
        minWidth = 0
        minHeight = 0
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setHorizontallyScrolling(false)
        look()
        changing = true
        setText(styled(box))
        text?.let { fill(it) }
        changing = false
        setSelection(text?.let { fillerAt(it) }?.takeIf { it >= 0 } ?: length())
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                removedBreaks = s.subSequence(start, start + count).count { it == '\n' }
            }

            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                if (!changing) edited(s, start, before, count)
            }

            override fun afterTextChanged(s: Editable) {
                if (changing) return
                changing = true
                endList(s)
                fill(s)
                changing = false
                onState()
                post { onCaret() }
            }
        })
    }

    private var newBreakAt = -1

    private fun fillerAt(s: Spanned): Int {
        val mark = s.getSpans(0, s.length, Filler::class.java).firstOrNull() ?: return -1
        val at = s.getSpanStart(mark)
        return if (s.getSpanEnd(mark) > at && s[at] == ZERO_WIDTH) at else -1
    }

    /** Adds or removes the filler as the last line needs it, then restyles the lists. */
    private fun fill(s: Editable) {
        val at = fillerAt(s)
        val listed = fitted(lists, s).last() != ListKind.NONE
        val lineStart = s.lastIndexOf('\n') + 1
        val empty = s.length == lineStart || (s.length == lineStart + 1 && at == lineStart)
        val needed = listed && empty
        if (at >= 0 && !(needed && at == lineStart)) {
            s.getSpans(0, s.length, Filler::class.java).forEach { s.removeSpan(it) }
            s.delete(at, at + 1)
        }
        if (needed && fillerAt(s) < 0) {
            val end = s.length
            val before = selectionEnd == end
            s.append(ZERO_WIDTH)
            s.setSpan(Filler(), end, end + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (before) setSelection(end)
        }
        applyLists(s, lists, box.size * UNITS)
    }

    private fun edited(s: CharSequence, start: Int, before: Int, count: Int) {
        val added = s.subSequence(start, start + count).count { it == '\n' }
        if (removedBreaks > 0 || added > 0) {
            val at = s.subSequence(0, start).count { it == '\n' }
            lists = editLists(lists, at, removedBreaks, added)
        }
        newBreakAt = if (before == 0 && count == 1 && s[start] == '\n') start else -1
        if (count > before && pending.isNotEmpty() && start == pendingAt) {
            val text = text ?: return
            var spans = marksIn(text)
            for ((m, on) in pending) spans = mark(spans, start, start + count, m, on)
            applyMarks(text, merged(spans))
            pending.clear()
        }
    }

    /** Enter on an empty list line ends the list instead of adding another line. */
    private fun endList(s: Editable) {
        val at = newBreakAt
        newBreakAt = -1
        if (at < 0 || (at > 0 && s[at - 1] != '\n')) return
        if (at + 1 < s.length && s[at + 1] != '\n' && fillerAt(s) != at + 1) return
        val paragraph = s.subSequence(0, at).count { it == '\n' }
        if (lists.getOrElse(paragraph) { ListKind.NONE } == ListKind.NONE) return
        s.delete(at, at + 1)
        lists = editLists(lists, paragraph, 1, 0).toMutableList().also { it[paragraph] = ListKind.NONE }
    }

    /** Takes the box's font, size, colours and alignment. */
    private fun look() {
        val paint = textPaint(box)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, paint.textSize)
        typeface = paint.typeface
        paintFlags = paint.flags
        setTextColor(box.color)
        textDirection = if (box.rtl) View.TEXT_DIRECTION_FIRST_STRONG_RTL else View.TEXT_DIRECTION_FIRST_STRONG_LTR
        textAlignment = when (box.align) {
            Align.START -> View.TEXT_ALIGNMENT_TEXT_START
            Align.CENTER -> View.TEXT_ALIGNMENT_CENTER
            Align.END -> View.TEXT_ALIGNMENT_TEXT_END
        }
        background = GradientDrawable().apply {
            setColor(box.background)
            cornerRadius = 4 * UNITS
            setStroke((UNITS * 1.2f).toInt(), ACCENT)
        }
    }

    /** Whole-box changes: font, size, colour, background, alignment. */
    fun restyle(changed: TextBox) {
        val recoloured = changed.color != box.color
        box = changed
        look()
        val text = text ?: return
        changing = true
        if (recoloured) applyMarks(text, marksIn(text).filter { it.mark != Mark.COLOR })
        applyLists(text, lists, box.size * UNITS)
        changing = false
        onState()
        post { onCaret() }
    }

    /** The box as it now stands, with no ids of its own yet. */
    fun result(): TextBox {
        var text: Editable = text ?: return box
        val filler = fillerAt(text)
        if (filler >= 0) text = SpannableStringBuilder(text).delete(filler, filler + 1)
        return box.copy(
            text = text.toString(),
            spans = merged(marksIn(text)),
            lists = fitted(lists, text).dropLastWhile { it == ListKind.NONE },
        )
    }

    private fun paragraphRange(): IntRange {
        val first = text?.subSequence(0, selectionStart.coerceAtLeast(0))?.count { it == '\n' } ?: 0
        val last = text?.subSequence(0, selectionEnd.coerceAtLeast(0))?.count { it == '\n' } ?: 0
        return minOf(first, last)..maxOf(first, last)
    }

    fun state(): TextState {
        val text = text
        val from = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
        val to = maxOf(selectionStart, selectionEnd).coerceAtLeast(0)
        val spans: List<Span> = text?.let { merged(marksIn(it)) } ?: emptyList()
        fun has(m: Mark) = pending[m]
            ?: if (from < to) covered(spans, from, to, m) else spans.any { it.mark == m && it.start < from && from <= it.end }
        val paragraph = paragraphRange().first
        val start = paragraphStart(paragraph)
        val forced = text?.getOrNull(start)?.takeIf { it == LRM || it == RLM }
        return TextState(
            box, has(Mark.BOLD), has(Mark.ITALIC), has(Mark.UNDERLINE),
            lists.getOrElse(paragraph) { ListKind.NONE }, forced,
        )
    }

    /** Applies to the selection, or to what is typed next when nothing is selected. */
    fun toggle(m: Mark) {
        val text = text ?: return
        val from = minOf(selectionStart, selectionEnd)
        val to = maxOf(selectionStart, selectionEnd)
        val now = state().let { if (m == Mark.BOLD) it.bold else if (m == Mark.ITALIC) it.italic else it.underline }
        if (from == to) {
            pendingAt = from
            pending[m] = !now
        } else {
            applyMarks(text, mark(marksIn(text), from, to, m, !now))
        }
        onState()
    }

    /** Colours the selection, or the whole box when nothing is selected. */
    fun colour(color: Int) {
        val text = text ?: return
        val from = minOf(selectionStart, selectionEnd)
        val to = maxOf(selectionStart, selectionEnd)
        if (from == to) return restyle(box.copy(color = color))
        applyMarks(text, mark(marksIn(text), from, to, Mark.COLOR, true, color))
        onState()
    }

    fun toggleList(kind: ListKind) {
        val text = text ?: return
        val range = paragraphRange()
        val all = fitted(lists, text).toMutableList()
        val same = range.all { all[it] == kind || (kind == ListKind.CHECK && all[it] == ListKind.CHECKED) }
        range.forEach { all[it] = if (same) ListKind.NONE else kind }
        lists = all
        changing = true
        fill(text)
        changing = false
        onState()
    }

    private fun paragraphStart(index: Int): Int {
        val text = text ?: return 0
        var start = 0
        repeat(index) { start = text.indexOf('\n', start) + 1 }
        return start
    }

    /**
     * Automatic, then right to left, then left to right. A forced paragraph starts
     * with the Unicode direction mark, which travels with the text when copied.
     */
    fun cycleDirection() {
        val text = text ?: return
        val next = when (state().forced) {
            null -> RLM
            RLM -> LRM
            else -> null
        }
        // From the last, so earlier positions stay true.
        for (paragraph in paragraphRange().reversed()) {
            val start = paragraphStart(paragraph)
            val has = text.getOrNull(start).let { it == LRM || it == RLM }
            text.replace(start, if (has) start + 1 else start, next?.toString() ?: "")
        }
        onState()
    }

    fun showKeyboard() {
        requestFocus()
        post { context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0) }
    }

    fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        // Also called while the superclass is still being built.
        @Suppress("SENSELESS_COMPARISON")
        if (pending == null) return
        // The cursor stays before the filler, never after it.
        val filler = text?.let { fillerAt(it) } ?: -1
        if (filler >= 0 && selStart == selEnd && selStart == filler + 1) return setSelection(filler)
        if (selStart != pendingAt) pending.clear()
        onState()
        post { onCaret() }
    }

    /** Pasting brings words only, never another app's styling. */
    override fun onTextContextMenuItem(id: Int) =
        super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)

    /** As tall as its text, even when that is taller than the screen in layout units. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(
        MeasureSpec.makeMeasureSpec((box.width * UNITS).toInt(), MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
    )

    /** The cursor's line in this view's own units. */
    fun caretLine(): IntRange? {
        val layout = layout ?: return null
        val line = layout.getLineForOffset(selectionEnd.coerceAtLeast(0))
        return PAD_Y + layout.getLineTop(line)..PAD_Y + layout.getLineBottom(line)
    }
}
