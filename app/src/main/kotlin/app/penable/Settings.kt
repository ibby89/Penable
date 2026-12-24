/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.penable

import android.app.Activity
import android.app.AlertDialog
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import app.penable.core.ROOT
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import app.penable.core.Font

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

    var leftHanded: Boolean
        get() = prefs.getBoolean("leftHanded", false)
        set(value) = prefs.edit().putBoolean("leftHanded", value).apply()

    var doubleTap: PencilTap
        get() = PencilTap.entries.getOrElse(int("doubleTap", 0)) { PencilTap.ERASER }
        set(value) = put("doubleTap", value.ordinal)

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

/** What a pen button switches to; pressed again it goes back. Stored by position. */
enum class PenButton { ERASER, LASSO, HIGHLIGHTER, PEN, OFF }

/** What the pencil's double tap does. Stored by position. */
enum class PencilTap { ERASER, TOOL, COLOUR, OFF }

/** OPPO's tablets announce the pencil's double tap to apps that hold this. */
const val DOUBLE_TAP_PERMISSION = "com.oplus.ipemanager.permission.receiver.DOUBLE_CLICK"
const val DOUBLE_TAP_ACTION = "com.oplus.ipemanager.action.PENCIL_DOUBLE_CLICK"

/** Whether this tablet can announce a double tap at all. */
fun hasDoubleTap(context: Context) =
    runCatching { context.packageManager.getPermissionInfo(DOUBLE_TAP_PERMISSION, 0) }.isSuccess

/** Stored by position. */
enum class LargeFiles { ASK, ORIGINAL, HIGH, COMPACT }

private const val CREATE_BACKUP = 1
private const val PICK_FOLDER = 2
private const val PICK_RESTORE = 3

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
                setBackgroundColor(CHROME)
                addView(bar, -1, dp(56))
                addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
                fitSystemBars(this@SettingsActivity)
            },
        )
        fill()
    }

    /** The card that rows are going into. */
    private lateinit var card: LinearLayout

    private fun group(title: Int) {
        list.addView(text(getString(title), 13f, MUTED, true).apply { setPadding(dp(20), dp(20), dp(20), dp(8)) })
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(SURFACE, 18, LINE)
            setPadding(dp(20), 0, dp(20), 0)
        }
        list.addView(card, -1, -2)
    }

    /** [on] draws a switch in place of the value. */
    private fun row(title: Int, hint: Int, value: String, on: Boolean? = null, onTap: () -> Unit) =
        row(getString(title), hint, value, on, onTap)

    private fun row(title: String, hint: Int, value: String, on: Boolean? = null, onTap: () -> Unit) {
        val words = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 16f))
            if (hint != 0) addView(text(getString(hint), 13f, MUTED))
        }
        if (card.childCount > 0) card.addView(View(this).apply { setBackgroundColor(LINE) }, -1, 1)
        card.addView(
            LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                isFocusable = true
                contentDescription = "$title, $value"
                addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                if (on == null) addView(text(value, 15f, MUTED).apply { setPadding(dp(12), 0, 0, 0) })
                else addView(Switch(context).apply {
                    isChecked = on
                    // The whole row is the control.
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                setOnClickListener { onTap() }
            },
        )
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
        row(title, hint, getString(if (on) R.string.on else R.string.off), on) {
            set(!on)
            fill()
        }

    /** Shows what the pen sends, so a pen we have not met can be added from a screenshot. */
    private fun penTest() {
        val log = text(getString(R.string.pen_test_empty), 13f).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(24), dp(20), dp(24), dp(20))
        }
        val lines = ArrayDeque<String>()
        fun add(line: String) {
            lines.addFirst(line)
            if (lines.size > 12) lines.removeLast()
            log.text = lines.joinToString("\n")
        }
        object : android.app.Dialog(this) {
            override fun dispatchGenericMotionEvent(e: android.view.MotionEvent): Boolean {
                if (e.actionMasked != android.view.MotionEvent.ACTION_HOVER_MOVE) add(
                    "${android.view.MotionEvent.actionToString(e.actionMasked)} tool=${e.getToolType(0)} " +
                        "src=${Integer.toHexString(e.source)} btn=${e.buttonState}/${e.actionButton} " +
                        "scroll=${e.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL)} ${e.device?.name}",
                )
                return true
            }

            @android.annotation.SuppressLint("GestureBackNavigation") // it only lets Back through to close the dialog
            override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
                if (e.keyCode == android.view.KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e)
                if (e.action == android.view.KeyEvent.ACTION_DOWN) add("KEY ${android.view.KeyEvent.keyCodeToString(e.keyCode)}")
                return true
            }
        }.apply {
            setTitle(R.string.pen_test)
            setContentView(log)
            show()
        }
    }

    private fun strings(vararg ids: Int) = ids.map(::getString)

    private fun fill() {
        list.removeAllViews()
        group(R.string.pencil)
        choice(
            R.string.writing_hand, R.string.writing_hand_hint,
            strings(R.string.hand_right, R.string.hand_left), if (settings.leftHanded) 1 else 0,
        ) { settings.leftHanded = it == 1 }
        choice(
            R.string.swipe_action, R.string.swipe_hint,
            strings(R.string.thickness, R.string.colour, R.string.swipe_tool, R.string.off), settings.swipe.ordinal,
        ) { settings.swipe = Swipe.entries[it] }
        if (hasDoubleTap(this)) choice(
            R.string.double_tap, R.string.double_tap_hint,
            strings(R.string.tap_eraser, R.string.swipe_tool, R.string.tap_colour, R.string.off), settings.doubleTap.ordinal,
        ) { settings.doubleTap = PencilTap.entries[it] }
        choice(
            R.string.pressure, R.string.pressure_hint,
            strings(R.string.pressure_soft, R.string.pressure_medium, R.string.pressure_firm), settings.pressure,
        ) { settings.pressure = it }
        toggle(R.string.hover_preview, R.string.hover_hint, settings.hover) { settings.hover = it }
        toggle(R.string.hold_shapes, R.string.hold_hint, settings.holdForShapes) { settings.holdForShapes = it }
        toggle(R.string.scribble, R.string.scribble_hint, settings.scribbleErases) { settings.scribbleErases = it }

        group(R.string.pens)
        val book = PenBook(this)
        val here = PenSetup.attached(this).takeIf { it.id != PenSetup.STYLUS }
        val seen = (book.ids().map { Pen(it, book.name(it)) } + listOfNotNull(here)).distinctBy { it.id }
        seen.forEach { pen ->
            row(pen.name, 0, getString(if (book.asked(pen.id)) R.string.set_up_again else R.string.pen_new)) {
                PenSetup.open(this, pen, change = book.asked(pen.id))
            }
        }
        if (seen.isEmpty()) row(R.string.set_up_pen, R.string.set_up_pen_hint, "") { PenSetup.open(this, PenSetup.attached(this)) }
        row(R.string.pen_test, R.string.pen_test_hint, "") { penTest() }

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

        backup()

        group(R.string.app_section)
        if (Build.VERSION.SDK_INT >= 33) language()
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        row(R.string.about, R.string.licence, version) {
            AlertDialog.Builder(this).setTitle(R.string.about).setMessage(R.string.licence_text)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private val backup by lazy { Backups.prefs(this) }

    private fun backup() {
        group(R.string.backup)
        row(R.string.back_up_now, R.string.back_up_hint, lastBackup()) { backUp() }
        val auto = backup.getBoolean("auto", false)
        val tree = backup.getString("tree", null)
        val hint = when {
            backup.getBoolean("autoFailed", false) -> R.string.auto_failed
            exposesPasswords() -> R.string.pdf_passwords_warning
            else -> R.string.auto_hint
        }
        toggle(R.string.auto_backup, hint, auto) {
            backup.edit().putBoolean("auto", it).apply()
            if (it && tree == null) pickFolder()
        }
        if (tree != null) {
            val name = Uri.parse(tree).lastPathSegment.orEmpty().substringAfterLast(':').ifEmpty { "/" }
            row(R.string.backup_folder, 0, name) { pickFolder() }
            val counts = listOf(3, 5, 10)
            choice(R.string.keep_backups, R.string.keep_hint, counts.map { it.toString() }, counts.indexOf(backup.getInt("keep", 5))) {
                backup.edit().putInt("keep", counts[it]).apply()
            }
        }
        val locked = !backup.getString("password", null).isNullOrEmpty()
        row(R.string.backup_password, R.string.password_hint, getString(if (locked) R.string.on else R.string.off)) {
            askPassword(this, getString(R.string.backup_password), R.string.password_warning) {
                if (it != null) backup.edit().putString("password", it).apply()
                fill()
            }
        }
        row(R.string.restore, R.string.restore_hint, getString(R.string.choose_file)) {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_RESTORE,
            )
        }
    }

    /** Whether a backup would carry the passwords of protected PDFs in the clear. */
    private fun exposesPasswords() =
        backup.getString("password", null).isNullOrEmpty() && Store.library.hasPasswords()

    private fun lastBackup(): String {
        val last = backup.getLong("last", 0)
        return if (last == 0L) getString(R.string.never)
        else DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    }

    private fun backUp() {
        fun pick() {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(NOTES_TYPE).putExtra(Intent.EXTRA_TITLE, "Penable $day$NOTES_SUFFIX"),
                CREATE_BACKUP,
            )
        }
        if (exposesPasswords()) {
            AlertDialog.Builder(this)
                .setMessage(R.string.pdf_passwords_warning)
                .setPositiveButton(R.string.back_up_anyway) { _, _ -> pick() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else pick()
    }

    private fun pickFolder() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data?.takeIf { resultCode == RESULT_OK }
        when (requestCode) {
            CREATE_BACKUP -> if (uri != null) {
                Toast.makeText(this, R.string.backing_up, Toast.LENGTH_SHORT).show()
                Backups.write(this, uri, backup.getString("password", null)) { ok ->
                    Toast.makeText(applicationContext, if (ok) R.string.saved else R.string.backup_failed, Toast.LENGTH_LONG).show()
                    if (!isDestroyed) fill()
                }
            }
            PICK_FOLDER -> {
                if (uri != null) {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    backup.edit().putString("tree", uri.toString()).putLong("autoLast", 0).apply()
                } else if (backup.getString("tree", null) == null) backup.edit().putBoolean("auto", false).apply()
                fill()
            }
            PICK_RESTORE -> if (uri != null) openNotesFile(this, uri, ROOT, backup = true) { fill() }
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
