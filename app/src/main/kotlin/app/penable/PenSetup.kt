/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import app.penable.core.MAX_SMOOTHING
import app.penable.core.Pens
import app.penable.core.Signal

class Pen(val id: String, val name: String)

/** What was learned about each pen, kept per pen (see SETTINGS.md). */
class PenBook(context: Context) {
    private val p = context.getSharedPreferences("pens", Context.MODE_PRIVATE)

    fun ids(): List<String> = p.getString("ids", "")!!.split('\n').filter { it.isNotEmpty() }
    fun asked(id: String) = id in ids()
    fun name(id: String) = p.getString("$id.name", id)!!
    fun remember(pen: Pen) {
        if (!asked(pen.id)) p.edit().putString("ids", (ids() + pen.id).joinToString("\n")).apply()
        p.edit().putString("${pen.id}.name", pen.name).apply()
    }

    /** What button 0 (near the nib) or 1 (far side) does: eraser and lasso unless chosen. */
    fun action(id: String, which: Int) = PenButton.entries[p.getInt("$id.b$which", which)]
    fun setAction(id: String, which: Int, to: PenButton) = p.edit().putInt("$id.b$which", to.ordinal).apply()

    fun signal(id: String, which: Int): Signal? = Signal.entries.getOrNull(p.getInt("$id.s$which", -1))
    fun setSignal(id: String, which: Int, s: Signal?) = p.edit().putInt("$id.s$which", s?.ordinal ?: -1).apply()
    fun learned(id: String) = signal(id, 0) != null

    fun smoothing(id: String) = p.getInt("$id.smoothing", 0)
    fun setSmoothing(id: String, to: Int) = p.edit().putInt("$id.smoothing", to).apply()
}

/** Finds the pen in use and offers to set it up: once for the first pen, quietly for later ones. */
object PenSetup {
    const val STYLUS = "stylus"
    private var shown = false
    private var lastCheck = -10_000L

    fun idOf(d: InputDevice?) = Pens.idOf(d?.name, d?.vendorId ?: 0, d?.productId ?: 0)

    fun signalOf(e: MotionEvent): Signal? = when (e.actionMasked) {
        MotionEvent.ACTION_SCROLL -> e.getAxisValue(MotionEvent.AXIS_VSCROLL).let {
            if (!e.isFromSource(InputDevice.SOURCE_MOUSE)) null
            else if (it > 0) Signal.WHEEL_UP else if (it < 0) Signal.WHEEL_DOWN else null
        }
        MotionEvent.ACTION_BUTTON_PRESS -> when (e.actionButton) {
            MotionEvent.BUTTON_STYLUS_PRIMARY -> Signal.PRESS_PRIMARY
            MotionEvent.BUTTON_STYLUS_SECONDARY -> Signal.PRESS_SECONDARY
            else -> null
        }
        else -> null
    }

    fun signalOf(e: KeyEvent): Signal? = if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount != 0) null else when (e.keyCode) {
        KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY -> Signal.KEY_PRIMARY
        KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY -> Signal.KEY_SECONDARY
        else -> null
    }

    /** The pen the tablet reports: a pen we know by name, else one that calls itself a pen, else just "a pen". */
    fun attached(context: Context): Pen {
        val devices = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
        devices.firstOrNull { idOf(it) == Pens.OPPO }?.let { return Pen(Pens.OPPO, "OPPO Pencil") }
        devices.firstOrNull { Pens.looksLikePen(it.name) }?.let { return Pen(idOf(it), it.name) }
        return Pen(STYLUS, context.getString(R.string.your_pen))
    }

    /** Called with every touch and hover: the first time a pen is seen, and when a new one appears. */
    fun offer(a: Activity, e: MotionEvent, host: FrameLayout? = null) {
        val tool = e.getToolType(e.actionIndex)
        if (shown || e.eventTime - lastCheck < 5000 ||
            (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER)
        ) return
        lastCheck = e.eventTime
        val book = PenBook(a)
        val pen = attached(a)
        if (book.asked(pen.id)) return
        if (book.ids().isEmpty()) a.window.decorView.post { open(a, pen) } else if (host != null) banner(a, host, pen)
    }

    /** [change] goes straight to what the pen does (for a pen already set up). */
    fun open(a: Activity, pen: Pen, change: Boolean = false) {
        if (shown) return
        shown = true
        PenSheet(a, pen).apply {
            setOnDismissListener { shown = false }
            show()
            start(change)
        }
    }

    private fun banner(a: Activity, host: FrameLayout, pen: Pen) {
        if (host.findViewWithTag<View>("penBanner") != null) return
        val band = LinearLayout(a).apply {
            tag = "penBanner"
            gravity = Gravity.CENTER_VERTICAL
            setPadding(a.dp(16), a.dp(10), a.dp(8), a.dp(10))
            background = a.rounded(SURFACE, 18, LINE)
            elevation = a.dp(6).toFloat()
        }
        band.addView(
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(a.text(a.getString(R.string.new_pen, pen.name), 16f, INK, true))
                addView(a.text(a.getString(R.string.set_up_buttons), 14f, MUTED))
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        band.addView(a.pill(a.getString(R.string.set_up), true) { host.removeView(band); open(a, pen) })
        band.addView(
            a.button(R.drawable.ic_close, R.string.clear) { host.removeView(band); PenBook(a).remember(pen) },
            LinearLayout.LayoutParams(a.dp(44), a.dp(44)),
        )
        host.addView(band, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(a.dp(24), 0, a.dp(24), a.dp(96)) })
    }
}

fun Context.pill(label: String, primary: Boolean, onClick: () -> Unit) = text(label, 16f, if (primary) ON_ACCENT else INK, true).apply {
    gravity = Gravity.CENTER
    minHeight = dp(48)
    setPadding(dp(26), 0, dp(26), 0)
    background = rounded(if (primary) ACCENT else SURFACE, 24, ACCENT).apply { setStroke(dp(2), ACCENT) }
    isClickable = true
    setOnClickListener { onClick() }
}

private class PenSheet(private val a: Activity, private val pen: Pen) : Dialog(a) {
    private val book = PenBook(a)
    private val settings = Settings(a)
    private val panel = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(a.dp(28), a.dp(28), a.dp(28), a.dp(20))
        background = a.rounded(SURFACE, 24, LINE)
    }
    private var onSignal: ((Signal, InputDevice?) -> Unit)? = null
    private var near: Signal? = null
    private var far: Signal? = null
    private var heardFrom: InputDevice? = null
    private var learned = pen
    private val rows = mutableMapOf<Int, View>()

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(panel)
        setCanceledOnTouchOutside(false)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.5f)
            setLayout(minOf(a.dp(520), a.resources.displayMetrics.widthPixels - a.dp(32)), -2)
        }
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        PenWatch.see(e)
        return PenSetup.signalOf(e)?.let { onSignal?.invoke(it, e.device); true } ?: super.dispatchGenericMotionEvent(e)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean =
        PenSetup.signalOf(e)?.let { onSignal?.invoke(it, e.device); true } ?: super.dispatchKeyEvent(e)

    fun start(change: Boolean): Unit = when {
        change && (book.learned(pen.id) || pen.id == Pens.OPPO) -> change()
        pen.id == Pens.OPPO -> known()
        else -> learn()
    }

    private fun fresh(): LinearLayout {
        panel.removeAllViews()
        onSignal = null
        rows.clear()
        return panel
    }

    private fun s(id: Int) = a.getString(id)

    /** A thin line across. Its height is given, because a bare view takes all the room there is. */
    private fun LinearLayout.rule(top: Int) =
        addView(View(a).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(-1, 1).apply { topMargin = a.dp(top) })

    private fun LinearLayout.line(v: View, top: Int = 12) = addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(top) })
    private fun label(id: Int) = a.text(s(id).uppercase(), 13f, MUTED, true).apply { letterSpacing = 0.08f }
    private fun body(t: String, size: Float = 16f) = a.text(t, size, MUTED)
    private fun foot(id: Int) = a.text(s(id), 14f, MUTED)
    private fun where() = a.text(a.getString(R.string.pen_foot, learned.name), 14f, MUTED)

    private fun chips(vararg ids: Int) = LinearLayout(a).apply {
        ids.forEach {
            addView(
                a.text(s(it), 14f, INK, true).apply {
                    setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6))
                    background = a.rounded(TINT, 16)
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = a.dp(8) },
            )
        }
    }

    private fun tile(icon: Int) = ImageView(a).apply {
        setImageResource(icon)
        setColorFilter(INK)
        setPadding(a.dp(9), a.dp(9), a.dp(9), a.dp(9))
        background = a.rounded(TINT, 12)
    }

    /** A line with an icon, a title and either a value or, when [pick] is given, a choice. */
    private fun info(icon: Int, title: String, value: String, key: Int = -1, pick: (() -> Unit)? = null): View =
        info(
            icon, title,
            a.text(value, 15f, if (pick != null) INK else MUTED, pick != null).apply {
                gravity = Gravity.CENTER
                minHeight = a.dp(44)
                if (pick != null) {
                    setPadding(a.dp(14), 0, a.dp(14), 0)
                    background = a.rounded(TINT, 12)
                    isClickable = true
                    setOnClickListener { pick() }
                }
            },
            key,
        )

    private fun info(icon: Int, title: String, value: View, key: Int = -1): View {
        val row = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = a.dp(64)
            addView(tile(icon), a.dp(40), a.dp(40))
            addView(a.text(title, 16f, INK, true).apply { setPaddingRelative(a.dp(14), 0, a.dp(8), 0) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(value)
        }
        if (key >= 0) rows[key] = row
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(View(a).apply { setBackgroundColor(LINE) }, -1, 1)
            addView(row, -1, -2)
        }
    }

    private fun actions(vararg v: View) = LinearLayout(a).apply {
        gravity = Gravity.CENTER_VERTICAL
        v.forEachIndexed { i, it -> addView(it, LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = a.dp(12) }) }
    }

    private fun link(label: String, onClick: () -> Unit) = a.text(label, 16f, INK, true).apply {
        gravity = Gravity.CENTER
        minHeight = a.dp(48)
        setPadding(a.dp(14), 0, a.dp(14), 0)
        paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun done() {
        book.remember(pen)
        dismiss()
    }

    private val swipes get() = listOf(R.string.thickness, R.string.colour, R.string.swipe_tool, R.string.off).map(::s)
    private val taps get() = listOf(R.string.tap_eraser, R.string.swipe_tool, R.string.tap_colour, R.string.off).map(::s)
    private val tools get() = listOf(R.string.eraser, R.string.lasso, R.string.highlighter, R.string.pen, R.string.off).map(::s)

    /** Frame 1: a pen we know, with what it will do. */
    private fun known(): Unit = fresh().let {
        it.addView(label(R.string.pen_found))
        it.line(a.text(pen.name, 28f, INK, true), 6)
        it.line(chips(R.string.pen_pressure, R.string.pen_tilt, R.string.pen_hover, R.string.pen_swipe, R.string.pen_double_tap))
        it.line(body(s(R.string.pen_known_intro)))
        it.line(info(R.drawable.ic_up, s(R.string.swipe_action), swipes[settings.swipe.ordinal]), 8)
        if (hasDoubleTap(a)) it.addView(info(R.drawable.ic_pen, s(R.string.double_tap), taps[settings.doubleTap.ordinal]))
        it.line(actions(a.pill(s(R.string.use_these), true) { done() }, a.pill(s(R.string.change), false) { change() }), 20)
        it.line(where(), 14)
    }

    /** Frame 2: a pen we have not met shows us its buttons. */
    private fun learn(): Unit = fresh().let { p ->
        p.addView(label(R.string.your_pen))
        p.line(a.text(s(R.string.press_buttons), 28f, INK, true), 6)
        p.line(body(s(R.string.press_intro)))
        p.line(PenDiagram(a, near != null, far != null), 12)
        fun step(n: Int, heard: Boolean, title: Int, sub: String) = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = a.dp(64)
            addView(
                a.text(if (heard) "✓" else "$n", 15f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    background = a.rounded(if (heard) 0xFF2E7D5B.toInt() else CREATE, 17)
                },
                a.dp(34), a.dp(34),
            )
            addView(
                LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    setPaddingRelative(a.dp(14), 0, 0, 0)
                    addView(a.text(s(title), 16f, INK, true))
                    addView(body(sub, 14f))
                },
            )
        }
        p.rule(8)
        p.addView(step(1, near != null, R.string.button_near, near?.let { a.getString(R.string.heard_to, tools[0]) } ?: s(R.string.press_first)))
        p.rule(0)
        p.addView(step(2, far != null, R.string.button_far, far?.let { a.getString(R.string.heard_to, tools[1]) } ?: s(R.string.press_now)))
        val use = a.pill(s(R.string.use_these), true) { save() }.apply { if (near == null) alpha = 0.35f; isEnabled = near != null }
        p.line(
            actions(use, if (near == null) link(s(R.string.skip)) { done() } else if (far == null) link(s(R.string.skip_second)) { save() } else View(a)),
            16,
        )
        p.line(foot(R.string.only_standard), 14)
        p.line(where(), 6)
        onSignal = { sig, d ->
            if (near == null) { near = sig; heardFrom = d; learn() } else if (far == null && sig != near) { far = sig; learn() }
        }
    }

    /** Keeps what was learned under the pen that sent it, then offers to share it if it is new to us. */
    private fun save() {
        val d = heardFrom
        val id = PenSetup.idOf(d)
        learned = Pen(id, d?.name?.takeIf { Pens.looksLikePen(it) } ?: pen.name)
        book.remember(pen)
        book.remember(learned)
        book.setSignal(id, 0, near)
        book.setSignal(id, 1, far)
        send()
    }

    private fun signalName(sig: Signal?) = when (sig) {
        null -> s(R.string.none)
        Signal.WHEEL_UP -> s(R.string.sig_up)
        Signal.WHEEL_DOWN -> s(R.string.sig_down)
        Signal.PRESS_PRIMARY -> s(R.string.sig_press1)
        Signal.PRESS_SECONDARY -> s(R.string.sig_press2)
        Signal.KEY_PRIMARY -> s(R.string.sig_key1)
        Signal.KEY_SECONDARY -> s(R.string.sig_key2)
    }

    /** Frame 5: what would be shared, and nothing leaves until the person presses send in their browser. */
    private fun send(): Unit = fresh().let { p ->
        val d = heardFrom
        val tablet = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        val ids = "${d?.vendorId ?: 0}:${d?.productId ?: 0}"
        p.addView(label(R.string.new_to))
        p.line(a.text(s(R.string.help_next), 26f, INK, true), 6)
        p.line(body(s(R.string.send_intro), 15f))
        fun kv(k: Int, v: String) = LinearLayout(a).apply {
            minimumHeight = a.dp(44)
            gravity = Gravity.CENTER_VERTICAL
            addView(a.text(s(k), 15f, MUTED), a.dp(150), -2)
            addView(a.text(v, 15f, INK, true), LinearLayout.LayoutParams(0, -2, 1f))
        }
        p.rule(8)
        listOf(
            R.string.pen_name to learned.name, R.string.device_ids to ids,
            R.string.button1_sent to signalName(near), R.string.button2_sent to signalName(far),
            R.string.tablet_android to tablet,
        ).forEach { (k, v) ->
            p.addView(kv(k, v))
            p.addView(View(a).apply { setBackgroundColor(LINE) }, -1, 1)
        }
        p.line(body(s(R.string.send_note), 14f), 12)
        val report = "Pen: ${learned.name}\nDevice IDs: $ids\nButton 1 sent: ${near ?: "-"}\nButton 2 sent: ${far ?: "-"}\nTablet: $tablet\n"
        val issue = Uri.parse("https://github.com/ibby89/Penable/issues/new").buildUpon()
            .appendQueryParameter("title", "Pen: ${learned.name}").appendQueryParameter("body", report).build()
        p.line(
            actions(
                a.pill(s(R.string.review_send), true) {
                    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, issue)) }
                    dismiss()
                },
                a.pill(s(R.string.no_thanks), false) { dismiss() },
            ),
            16,
        )
        p.line(where(), 14)
    }

    /** Frame 3: change what each button, swipe or tap does, with a live try-out. */
    private fun change(): Unit = fresh().let { p ->
        p.addView(label(R.string.pens))
        p.line(a.text(pen.name, 28f, INK, true), 6)
        p.line(a.text(s(R.string.change_title), 16f, MUTED))
        if (pen.id == Pens.OPPO) {
            p.line(info(R.drawable.ic_up, s(R.string.swipe_action), swipes[settings.swipe.ordinal], 0) { choose(swipes, settings.swipe.ordinal) { settings.swipe = Swipe.entries[it] } }, 8)
            if (hasDoubleTap(a)) p.addView(info(R.drawable.ic_pen, s(R.string.double_tap), taps[settings.doubleTap.ordinal], 1) { choose(taps, settings.doubleTap.ordinal) { settings.doubleTap = PencilTap.entries[it] } })
        } else {
            val id = if (book.learned(pen.id)) pen.id else learned.id
            val icons = listOf(R.drawable.ic_eraser, R.drawable.ic_lasso, R.drawable.ic_highlighter, R.drawable.ic_pen, R.drawable.ic_close)
            p.line(
                info(icons[book.action(id, 0).ordinal], s(R.string.button_near_tip), tools[book.action(id, 0).ordinal], 0) { choose(tools, book.action(id, 0).ordinal) { book.setAction(id, 0, PenButton.entries[it]) } },
                8,
            )
            p.addView(info(icons[book.action(id, 1).ordinal], s(R.string.button_far_end), tools[book.action(id, 1).ordinal], 1) { choose(tools, book.action(id, 1).ordinal) { book.setAction(id, 1, PenButton.entries[it]) } })
            p.line(body(s(R.string.press_hint), 14f), 10)
            onSignal = { sig, _ ->
                rows[Pens.buttonFor(sig, book.signal(id, 0), book.signal(id, 1))]?.let { row ->
                    row.background = a.rounded(TINT, 12)
                    row.postDelayed({ row.background = null }, 700)
                }
            }
        }
        p.addView(smoothing())
        p.line(body(s(R.string.smoothing_hint), 14f), 4)
        p.line(
            actions(
                a.pill(s(R.string.done), true) { done() },
                a.pill(s(R.string.back_suggested), false) {
                    book.setSmoothing(pen.id, 0)
                    if (pen.id == Pens.OPPO) { settings.swipe = Swipe.SIZE; settings.doubleTap = PencilTap.ERASER }
                    else { val id = if (book.learned(pen.id)) pen.id else learned.id; book.setAction(id, 0, PenButton.ERASER); book.setAction(id, 1, PenButton.LASSO) }
                    change()
                },
            ),
            16,
        )
        if (pen.id != Pens.OPPO) p.line(foot(R.string.try_foot), 14)
        p.line(where(), 6)
    }

    /** A slider from 0.0 to 1.0 with its value beside the title. */
    private fun smoothing(): View {
        fun shown(step: Int) = String.format("%.1f", step.toFloat() / MAX_SMOOTHING)
        val now = book.smoothing(pen.id)
        val value = a.text(shown(now), 15f, INK, true)
        val slider = SeekBar(a).apply {
            max = MAX_SMOOTHING
            progress = now
            minimumHeight = a.dp(48)
            contentDescription = s(R.string.smoothing)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, step: Int, byUser: Boolean) {
                    value.text = shown(step)
                    book.setSmoothing(pen.id, step)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(info(R.drawable.ic_pen, s(R.string.smoothing), value.also { it.setPadding(a.dp(14), 0, a.dp(14), 0) }))
            addView(slider, -1, -2)
        }
    }

    private fun choose(names: List<String>, now: Int, pick: (Int) -> Unit) {
        AlertDialog.Builder(a).setSingleChoiceItems(names.toTypedArray(), now) { d, which ->
            d.dismiss()
            pick(which)
            change()
        }.show()
    }
}

/** A pen with two buttons: ticked green when heard, the next one ringed in red. */
private class PenDiagram(context: Context, private val first: Boolean, private val second: Boolean) : View(context) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat(); color = INK }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), context.dp(84))

    override fun onDraw(c: Canvas) {
        val k = width / 590f
        val cy = height / 2f
        fun r(l: Float, t: Float, rr: Float, b: Float) = RectF(l * k, cy - (48 - t) * k, rr * k, cy - (48 - b) * k)
        fill.color = TINT
        c.drawRoundRect(r(70f, 30f, 550f, 66f), 18 * k, 18 * k, fill)
        c.drawRoundRect(r(70f, 30f, 550f, 66f), 18 * k, 18 * k, line)
        val tip = Path().apply { moveTo(70 * k, cy - 18 * k); lineTo(8 * k, cy); lineTo(70 * k, cy + 18 * k); close() }
        fill.color = SURFACE
        c.drawPath(tip, fill)
        c.drawPath(tip, line)
        fun button(x: Float, heard: Boolean, waiting: Boolean) {
            fill.color = if (heard) INK else SURFACE
            c.drawRoundRect(r(x, 38f, x + 62, 58f), 10 * k, 10 * k, fill)
            if (!heard) c.drawRoundRect(r(x, 38f, x + 62, 58f), 10 * k, 10 * k, line)
            if (heard || waiting) {
                val ring = Paint(line).apply {
                    color = if (heard) 0xFF2E7D5B.toInt() else CREATE
                    if (waiting) pathEffect = DashPathEffect(floatArrayOf(6 * k, 6 * k), 0f)
                }
                c.drawCircle((x + 31) * k, cy, 26 * k, ring)
            }
        }
        button(150f, first, !first)
        button(330f, second, first && !second)
    }
}
