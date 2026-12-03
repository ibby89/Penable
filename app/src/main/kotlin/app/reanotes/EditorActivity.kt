/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import app.reanotes.core.Edit
import app.reanotes.core.History
import app.reanotes.core.Journal
import app.reanotes.core.Tool
import app.reanotes.core.nearestPreset
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.stream.Collectors

private const val INK = 0xFF17202A.toInt()
private const val CHROME = 0xFFF1F3F4.toInt()
private const val ACCENT = 0xFF1D4E89.toInt()
private const val TINT = 0xFFDDE8F6.toInt()
private const val PT_TO_MM = 25.4f / 72

/** One thread for all file work, shared so a recreated activity cannot overlap the old one. */
private val disk = Executors.newSingleThreadExecutor()

class EditorActivity : Activity() {
    private lateinit var toolState: ToolState
    private lateinit var canvas: CanvasView
    private lateinit var journal: Journal
    private val history = History()

    private lateinit var undo: ImageButton
    private lateinit var redo: ImageButton
    private lateinit var tools: LinearLayout
    private lateinit var hud: TextView
    private val toolButtons = mutableMapOf<Tool, ImageButton>()
    private var popup: PopupWindow? = null
    private val hideHud = Runnable { hud.visibility = View.GONE }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestHighRefreshRate()
        toolState = ToolState(getSharedPreferences("tools", MODE_PRIVATE))
        journal = Journal(File(filesDir, "page.rnj"))

        canvas = CanvasView(this, toolState) { edit ->
            history.record(edit)
            save(edit)
            refreshHistoryButtons()
        }
        setContentView(buildScreen())
        refreshHistoryButtons()
        rebuildTools()
        load()
    }

    private fun load() {
        disk.execute {
            val started = SystemClock.uptimeMillis()
            val result = runCatching {
                // Shaping is the slow part and each stroke is independent: use every core.
                journal.load().values.toList().parallelStream()
                    .map { Item(it, it.toInk()) }.collect(Collectors.toList())
            }
            runOnUiThread {
                result.onSuccess {
                    canvas.show(it)
                    Log.i("ReaNotes", "loaded ${it.size} strokes in ${SystemClock.uptimeMillis() - started} ms")
                }.onFailure {
                    Log.e("ReaNotes", "load failed", it)
                    Toast.makeText(this, R.string.load_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun save(edit: Edit) {
        disk.execute {
            runCatching { journal.append(edit) }.onFailure {
                Log.e("ReaNotes", "save failed", it)
                // A half-written record would hide everything after it: reload to cut it off.
                runCatching { journal.load() }
                runOnUiThread { Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }

    override fun onDestroy() {
        popup?.dismiss()
        disk.execute { journal.close() }
        super.onDestroy()
    }

    /** Left alone, the OPPO Pad Mini runs an app like this at 60 Hz. */
    @Suppress("DEPRECATION")
    private fun requestHighRefreshRate() {
        val display = windowManager.defaultDisplay
        val current = display.mode
        display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.refreshRate < 121f }
            .maxByOrNull { it.refreshRate }
            ?.let { window.attributes = window.attributes.apply { preferredDisplayModeId = it.modeId } }
    }

    private fun buildScreen(): View {
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(12), 0)
            addView(
                TextView(context).apply {
                    setText(R.string.title)
                    textSize = 17f
                    setTextColor(INK)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        undo = button(R.drawable.ic_undo, R.string.undo) { step(history::undo) }
        redo = button(R.drawable.ic_redo, R.string.redo) { step(history::redo) }
        bar.addView(undo, dp(48), dp(48))
        bar.addView(redo, dp(48), dp(48))

        tools = LinearLayout(this).apply { gravity = Gravity.CENTER }

        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = rounded(INK, 28)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val stage = FrameLayout(this).apply {
            addView(canvas)
            addView(
                hud,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = dp(40) },
            )
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CHROME)
            addView(bar, -1, dp(56))
            addView(tools, -1, dp(60))
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(
                        insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun step(take: () -> Edit?) {
        if (!canvas.ready || canvas.busy) return
        val edit = take() ?: return
        canvas.apply(edit)
        save(edit)
        refreshHistoryButtons()
    }

    private fun refreshHistoryButtons() {
        for ((button, enabled) in listOf(undo to history.canUndo, redo to history.canRedo)) {
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.35f
        }
    }

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun button(icon: Int, label: Int, onClick: (View) -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = getString(label)
        tooltipText = getString(label)
        imageTintList = ColorStateList.valueOf(INK)
        background = null
        setOnClickListener(onClick)
    }

    private fun select(view: ImageButton, selected: Boolean) {
        view.isSelected = selected
        view.background = if (selected) rounded(TINT, 12) else null
        view.imageTintList = ColorStateList.valueOf(if (selected) ACCENT else INK)
    }

    private fun swatch(color: Int, name: Int, onPick: () -> Unit) = View(this).apply {
        val chosen = toolState.color == color
        background = object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun draw(canvas: android.graphics.Canvas) {
                val x = bounds.exactCenterX()
                val y = bounds.exactCenterY()
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = color or 0xFF000000.toInt()
                canvas.drawCircle(x, y, dp(12).toFloat(), paint)
                if (!chosen) return
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = dp(2).toFloat()
                canvas.drawCircle(x, y, dp(15).toFloat(), paint)
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(filter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        contentDescription = getString(name)
        isSelected = chosen
        isClickable = true
        isFocusable = true
        setOnClickListener { onPick() }
    }

    private fun separator() = View(this).apply {
        setBackgroundColor(0xFFD5DADD.toInt())
        layoutParams = LinearLayout.LayoutParams(dp(1), dp(24)).apply { marginStart = dp(6); marginEnd = dp(6) }
    }

    private fun rebuildTools() {
        tools.removeAllViews()
        toolButtons.clear()
        for ((tool, icon, label) in listOf(
            Triple(Tool.PEN, R.drawable.ic_pen, R.string.pen),
            Triple(Tool.HIGHLIGHTER, R.drawable.ic_highlighter, R.string.highlighter),
            Triple(Tool.ERASER, R.drawable.ic_eraser, R.string.eraser),
            Triple(Tool.HAND, R.drawable.ic_hand, R.string.hand),
        )) {
            val view = button(icon, label) { anchor ->
                // Tapping the tool you are already using opens its options.
                if (toolState.tool == tool && (tool == Tool.PEN || tool == Tool.HIGHLIGHTER)) {
                    showOptions(anchor)
                } else {
                    toolState.tool = tool
                    rebuildTools()
                }
            }
            select(view, toolState.tool == tool)
            toolButtons[tool] = view
            tools.addView(view, dp(48), dp(48))
        }
        if (toolState.tool == Tool.HAND) return

        tools.addView(separator())
        val erasing = toolState.tool == Tool.ERASER
        if (erasing) {
            for ((rubber, icon, label) in listOf(
                Triple(false, R.drawable.ic_erase_stroke, R.string.erase_strokes),
                Triple(true, R.drawable.ic_erase_area, R.string.rubber),
            )) {
                val mode = button(icon, label) { toolState.rubber = rubber; rebuildTools() }
                select(mode, toolState.rubber == rubber)
                tools.addView(mode, dp(48), dp(48))
            }
        } else {
            for ((color, name) in toolState.colors.take(3)) {
                tools.addView(swatch(color, name) { toolState.color = color; rebuildTools() }, dp(44), dp(44))
            }
        }
        tools.addView(separator())
        val chosen = nearestPreset(toolState.sizeStep, toolState.presets)
        val looks = if (erasing) listOf(
            Triple(8, 8, R.string.small_eraser), Triple(14, 14, R.string.medium_eraser), Triple(22, 22, R.string.large_eraser),
        ) else listOf(
            Triple(22, 2, R.string.fine), Triple(22, 4, R.string.medium), Triple(22, 8, R.string.thick),
        )
        toolState.presets.zip(looks).forEach { (step, look) ->
            val (width, height, name) = look
            val preset = FrameLayout(this).apply {
                contentDescription = getString(name)
                isClickable = true
                isFocusable = true
                isSelected = step == chosen
                if (isSelected) background = rounded(TINT, 12)
                addView(
                    View(context).apply { background = rounded(INK, height) },
                    FrameLayout.LayoutParams(dp(width), dp(height), Gravity.CENTER),
                )
                setOnClickListener { toolState.sizeStep = step; rebuildTools() }
            }
            tools.addView(preset, dp(44), dp(44))
        }
    }

    private fun millimetres() = String.format(Locale.getDefault(), "%.1f", toolState.size * PT_TO_MM)

    private fun showOptions(anchor: View) {
        val label = TextView(this).apply {
            setTextColor(INK)
            text = getString(R.string.thickness_value, millimetres())
        }
        var preview: View? = null
        val slider = SeekBar(this).apply {
            max = toolState.sizes.lastIndex
            progress = toolState.sizeStep
            contentDescription = getString(R.string.thickness)
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    toolState.sizeStep = value
                    label.text = getString(R.string.thickness_value, millimetres())
                    preview?.invalidate()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) = rebuildTools()
            })
        }
        val colors = LinearLayout(this)
        toolState.colors.forEach { (color, name) ->
            colors.addView(
                swatch(color, name) {
                    toolState.color = color
                    popup?.dismiss()
                    rebuildTools()
                },
                dp(44), dp(44),
            )
        }
        val line = LinePreview(this, toolState)
        preview = line
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            background = rounded(Color.WHITE, 20).apply { setStroke(dp(1), 0xFFD5DADD.toInt()) }
            addView(
                TextView(context).apply {
                    setText(if (toolState.tool == Tool.HIGHLIGHTER) R.string.highlighter else R.string.pen)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(INK)
                },
            )
            addView(line, -1, dp(56))
            addView(label)
            addView(slider, -1, dp(48))
            if (toolState.tool == Tool.PEN) addPressureControl(this)
            addView(TextView(context).apply { setText(R.string.ink_colour); setTextColor(INK) })
            addView(colors)
        }
        popup = PopupWindow(panel, dp(312), -2, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
            showAsDropDown(anchor)
        }
    }

    private fun addPressureControl(panel: LinearLayout) {
        val names = intArrayOf(R.string.pressure_soft, R.string.pressure_medium, R.string.pressure_firm)
        fun text() = getString(R.string.pressure_value, getString(names[toolState.pressureResponse]))
        val label = TextView(this).apply {
            setTextColor(INK)
            this.text = text()
        }
        val slider = SeekBar(this).apply {
            max = names.lastIndex
            progress = toolState.pressureResponse
            contentDescription = getString(R.string.pressure)
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    toolState.pressureResponse = value
                    label.text = text()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        panel.addView(label)
        panel.addView(slider, -1, dp(48))
    }

    /** The pencil's swipe arrives as a scroll from its own mouse device. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDevice.SOURCE_MOUSE)
        ) {
            val scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (scroll == 0f) return true
            if (event.device?.name?.contains("Pencil") != true) {
                canvas.scrollPage(scroll)
            } else if (toolState.tool != Tool.HAND) {
                toolState.sizeStep += if (scroll > 0) 1 else -1
                rebuildTools()
                hud.text = if (toolState.tool == Tool.ERASER) {
                    getString(listOf(R.string.small_eraser, R.string.medium_eraser, R.string.large_eraser)[toolState.sizeStep])
                } else getString(R.string.thickness_value, millimetres())
                hud.visibility = View.VISIBLE
                hud.removeCallbacks(hideHud)
                hud.postDelayed(hideHud, 1200)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_Z) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                step(if (event.isShiftPressed) history::redo else history::undo)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/** A sample line in the current colour and thickness, as it looks at normal zoom. */
private class LinePreview(context: android.content.Context, private val tool: ToolState) : View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val path = android.graphics.Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        paint.color = tool.color
        // A page point is about 1.23 dp with the page fitted to this tablet.
        paint.strokeWidth = tool.size * 1.23f * resources.displayMetrics.density
        path.rewind()
        path.moveTo(w * 0.06f, h * 0.65f)
        path.cubicTo(w * 0.3f, 0f, w * 0.45f, h * 0.2f, w * 0.55f, h * 0.55f)
        path.cubicTo(w * 0.68f, h, w * 0.8f, h * 0.8f, w * 0.94f, h * 0.3f)
        canvas.drawPath(path, paint)
    }
}
