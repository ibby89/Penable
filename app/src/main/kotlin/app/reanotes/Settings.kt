/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes

import android.app.Activity
import android.app.AlertDialog
import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import app.reanotes.core.Font

/**
 * Settings that are about the person, their pencil or the app (see SETTINGS.md).
 * Notebook settings live with the notebook and tool settings in [ToolState].
 */
class Settings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val tools = context.getSharedPreferences("tools", Context.MODE_PRIVATE)

    private fun int(key: String, default: Int) = prefs.getInt(key, default)
    private fun put(key: String, value: Int) = prefs.edit().putInt(key, value).apply()

    var swipe: Swipe
        get() = Swipe.entries.getOrElse(int("swipe", 0)) { Swipe.SIZE }
        set(value) = put("swipe", value.ordinal)

    /** 0 soft, 1 as the pencil reports it, 2 firm. Kept where it has always been. */
    var pressure: Int
        get() = tools.getInt("pressure", 1).coerceIn(0, 2)
        set(value) = tools.edit().putInt("pressure", value).apply()

    var hover: Boolean
        get() = prefs.getBoolean("hover", true)
        set(value) = prefs.edit().putBoolean("hover", value).apply()

    var holdForShapes: Boolean
        get() = prefs.getBoolean("hold", true)
        set(value) = prefs.edit().putBoolean("hold", value).apply()

    var scribbleErases: Boolean
        get() = prefs.getBoolean("scribble", false)
        set(value) = prefs.edit().putBoolean("scribble", value).apply()

    /** The paper a new notebook starts with, or -1 for whatever was chosen last. */
    var paper: Int
        get() = int("paper", -1)
        set(value) = put("paper", value)

    /** The font of a new text box, or -1 for the one used last. */
    var font: Int
        get() = int("font", -1)
        set(value) = put("font", value)

    /** The size of a new text box, or 0 for the one used last. */
    var textSize: Int
        get() = int("textSize", 0)
        set(value) = put("textSize", value)

    var largeFiles: LargeFiles
        get() = LargeFiles.entries.getOrElse(int("large", 0)) { LargeFiles.ASK }
        set(value) = put("large", value.ordinal)
}

enum class Swipe { SIZE, COLOUR, TOOL, OFF }

/** Stored by position. */
enum class LargeFiles { ASK, ORIGINAL, HIGH, COMPACT }

private val TEXT_SIZES = listOf(12, 14, 18, 24, 32)

class SettingsActivity : Activity() {
    private val settings by lazy { Settings(this) }
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.open(this)
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(button(R.drawable.ic_back, R.string.back) { finish() }, dp(48), dp(48))
            addView(text(getString(R.string.settings), 20f, INK, true).apply { setPadding(dp(8), 0, 0, 0) })
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(24))
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFFFFFFFF.toInt())
                addView(bar, -1, dp(56))
                addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
                fitSystemBars(this@SettingsActivity)
            },
        )
        fill()
    }

    private fun group(title: Int) = list.addView(
        text(getString(title), 13f, ACCENT, true).apply { setPadding(0, dp(20), 0, dp(4)) },
    )

    private fun row(title: Int, hint: Int, value: String, onTap: () -> Unit) {
        val words = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(getString(title), 16f))
            if (hint != 0) addView(text(getString(hint), 13f, MUTED))
        }
        list.addView(
            LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                isClickable = true
                isFocusable = true
                contentDescription = "${getString(title)}, $value"
                addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                addView(text(value, 15f, ACCENT).apply { setPadding(dp(12), 0, 0, 0) })
                setOnClickListener { onTap() }
            },
        )
        list.addView(View(this).apply { setBackgroundColor(LINE) }, -1, 1)
    }

    private fun choice(title: Int, hint: Int, names: List<String>, chosen: Int, pick: (Int) -> Unit) =
        row(title, hint, names[chosen.coerceIn(names.indices)]) {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(names.toTypedArray(), chosen) { dialog, which ->
                    dialog.dismiss()
                    pick(which)
                    fill()
                }
                .show()
        }

    private fun toggle(title: Int, hint: Int, on: Boolean, set: (Boolean) -> Unit) =
        row(title, hint, getString(if (on) R.string.on else R.string.off)) {
            set(!on)
            fill()
        }

    private fun strings(vararg ids: Int) = ids.map(::getString)

    private fun fill() {
        list.removeAllViews()
        group(R.string.pencil)
        choice(
            R.string.swipe_action, R.string.swipe_hint,
            strings(R.string.thickness, R.string.colour, R.string.swipe_tool, R.string.off), settings.swipe.ordinal,
        ) { settings.swipe = Swipe.entries[it] }
        choice(
            R.string.pressure, R.string.pressure_hint,
            strings(R.string.pressure_soft, R.string.pressure_medium, R.string.pressure_firm), settings.pressure,
        ) { settings.pressure = it }
        toggle(R.string.hover_preview, R.string.hover_hint, settings.hover) { settings.hover = it }
        toggle(R.string.hold_shapes, R.string.hold_hint, settings.holdForShapes) { settings.holdForShapes = it }
        toggle(R.string.scribble, R.string.scribble_hint, settings.scribbleErases) { settings.scribbleErases = it }

        group(R.string.new_notes)
        val last = getString(R.string.last_used)
        choice(
            R.string.paper, R.string.paper_default_hint,
            listOf(last) + PAPERS.map { getString(it.second) },
            if (settings.paper < 0) 0 else PAPERS.indexOfFirst { it.first.ordinal == settings.paper } + 1,
        ) { settings.paper = if (it == 0) -1 else PAPERS[it - 1].first.ordinal }
        val fonts = listOf(R.string.font_sans, R.string.font_naskh, R.string.font_serif, R.string.font_mono)
        choice(R.string.text_font, 0, listOf(last) + fonts.map(::getString), settings.font + 1) {
            settings.font = minOf(it - 1, Font.entries.lastIndex)
        }
        choice(
            R.string.text_size, 0, listOf(last) + TEXT_SIZES.map { it.toString() },
            TEXT_SIZES.indexOf(settings.textSize) + 1,
        ) { settings.textSize = if (it == 0) 0 else TEXT_SIZES[it - 1] }

        group(R.string.files)
        choice(
            R.string.large_files, R.string.large_files_hint,
            strings(R.string.ask_each_time, R.string.keep_original_choice, R.string.high_choice, R.string.compact_choice),
            settings.largeFiles.ordinal,
        ) { settings.largeFiles = LargeFiles.entries[it] }

        group(R.string.app_section)
        if (Build.VERSION.SDK_INT >= 33) language()
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        row(R.string.about, R.string.licence, version) {
            AlertDialog.Builder(this).setTitle(R.string.about).setMessage(R.string.licence_text)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    @android.annotation.TargetApi(33)
    private fun language() {
        val manager = getSystemService(LocaleManager::class.java)
        val tags = listOf("", "en", "ar")
        val now = manager.applicationLocales.let { if (it.isEmpty) 0 else tags.indexOf(it[0].language) }
        // Each language is named in itself.
        choice(R.string.language, R.string.language_hint, listOf(getString(R.string.system_language), "English", "العربية"), now) {
            manager.applicationLocales = LocaleList.forLanguageTags(tags[it])
        }
    }
}
