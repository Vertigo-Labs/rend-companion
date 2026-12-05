package com.projectrend.companion

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings as SystemSettings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Date

/**
 * The companion's one screen, laid out the way Rend's live pages are (docs/UI_STYLE_GUIDE.md):
 * a control bar with the live status dot, a cover whose headline is the readings recorded, the
 * readings runway, then hairline sections for the game folder, output and settings.
 *
 * Portrait stacks everything in one column. Landscape puts the status column beside the setup
 * column. Built in code so the app needs no support libraries.
 */
class MainActivity : Activity() {
    private lateinit var settings: Settings
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var statusDot: StatusDot
    private lateinit var statusWord: TextView
    private lateinit var statusLine: TextView
    private lateinit var toggleButton: TextView
    private lateinit var headline: TextView
    private lateinit var heroLastRead: TextView
    private lateinit var heroWrote: TextView
    private lateinit var heroKept: TextView
    private lateinit var heroStored: TextView
    private lateinit var readingEmpty: TextView
    private lateinit var readingRows: LinearLayout
    private val readingValues = HashMap<String, TextView>()
    private lateinit var runway: ReadingsRunway
    private lateinit var runwayLeft: TextView
    private lateinit var problemText: TextView
    private lateinit var accessValue: TextView
    private lateinit var folderValue: TextView
    private lateinit var accessNotice: TextView
    private lateinit var storageButton: TextView
    private lateinit var grantButton: TextView
    private lateinit var rootChip: TextView
    private lateinit var outputValue: TextView
    private lateinit var fileValue: TextView
    private lateinit var chooseButton: TextView
    private lateinit var copyChip: TextView
    private lateinit var filterRow: View
    private val outputSegment = ArrayList<Pair<Int, TextView>>()
    private lateinit var archiveValue: TextView
    private lateinit var archiveOldest: TextView
    private lateinit var archiveSent: TextView
    private lateinit var sendButton: TextView
    @Volatile private var sending = false
    private var sentFiles = -1
    private var archiveSummary: Archive.Summary? = null
    private var archiveCheckedAt = 0L
    private val pollSegment = ArrayList<Pair<Int, TextView>>()
    private val keepSegment = ArrayList<Pair<Int, TextView>>()
    /** Why the last try at access failed (a picker that did not grant the game's folder, root
     *  refused). Shown in place of the setup hint until the game's folder can be read. */
    private var accessProblem: String? = null
    /** Pickers that came back without the game's folder; the next Grant Game Folder tries the next. */
    private var pickerMisses = 0

    private val refresh = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        // Layout checks on a landscape emulator: adb shell am start ... --es orientation portrait
        when (intent?.getStringExtra("orientation")) {
            "portrait" -> requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = Tokens.background
        @Suppress("DEPRECATION")
        window.navigationBarColor = Tokens.background
        window.setBackgroundDrawable(ColorDrawable(Tokens.background))
        val content = build(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        // Android 15 draws apps edge to edge, under the status and navigation bars: pad by them.
        if (Build.VERSION.SDK_INT >= 35) {
            val base = intArrayOf(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom)
            content.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(base[0] + bars.left, base[1] + bars.top, base[2] + bars.right, base[3] + bars.bottom)
                insets
            }
        }
        setContentView(content)
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        statusDot.live = false
        runway.live = false
        super.onPause()
    }

    // --- Building blocks ------------------------------------------------------------------------

    private fun text(
        s: CharSequence = "",
        sp: Float = 14f,
        color: Int = Tokens.foreground,
        face: Typeface = Tokens.sans,
    ): TextView = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = face
        includeFontPadding = false
    }

    private fun mono(s: CharSequence = "", sp: Float = 14f, color: Int = Tokens.foreground, bold: Boolean = true) =
        text(s, sp, color, if (bold) Tokens.monoSemibold else Tokens.mono)

    private fun vertical(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = 0) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dpi(top) }

    private fun rounded(fill: Int, stroke: Int? = null, radiusDp: Float = 6f) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp)
        if (stroke != null) setStroke(dpi(1), stroke)
    }

    private fun pressable(view: View, fill: Int, stroke: Int?, radiusDp: Float = 6f) {
        view.background = RippleDrawable(
            ColorStateList.valueOf(Tokens.alpha(Tokens.foreground, 0.12f)),
            rounded(fill, stroke, radiusDp), null,
        )
        view.isClickable = true
        view.isFocusable = true
    }

    /** Solid primary for the one primary action; outlined on the canvas otherwise. */
    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit): TextView =
        text(label, 14f, if (primary) Tokens.primaryForeground else Tokens.foreground, Tokens.sansSemibold).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(14), dpi(11), dpi(14), dpi(11))
            styleButton(this, primary)
            setOnClickListener { onClick() }
        }

    private fun styleButton(b: TextView, primary: Boolean) {
        b.setTextColor(if (primary) Tokens.primaryForeground else Tokens.foreground)
        pressable(b, if (primary) Tokens.primary else Tokens.background, if (primary) null else Tokens.border)
    }

    /** Section header: title, hairline under it, no subtitle. */
    private fun section(title: String): LinearLayout = vertical().apply {
        layoutParams = lp(top = 32)
        addView(text(title, 16f, face = Tokens.sansSemibold).apply { setPadding(0, 0, 0, dpi(10)) })
        addView(View(this@MainActivity).apply { setBackgroundColor(Tokens.alpha(Tokens.border, 0.9f)) }, lp(h = dpi(1)))
    }

    /** Ledger row: muted label left, mono figure right, hairline under. */
    private fun ledgerRow(label: String, value: TextView): View = vertical().apply {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpi(10), 0, dpi(10))
            addView(text(label, 14f, Tokens.mutedForeground), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            value.gravity = Gravity.END
            value.maxLines = 2
            value.ellipsize = TextUtils.TruncateAt.START
            addView(value, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f).apply { marginStart = dpi(12) })
        }
        addView(row)
        addView(View(this@MainActivity).apply { setBackgroundColor(Tokens.alpha(Tokens.border, 0.6f)) }, lp(h = dpi(1)))
    }

    /** Divided segmented control: options share borders, the active one is a solid primary fill. */
    private fun segmented(
        options: List<Pair<Int, String>>,
        store: MutableList<Pair<Int, TextView>>,
        onPick: (Int) -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(Tokens.background, Tokens.border)
        setPadding(dpi(1), dpi(1), dpi(1), dpi(1))
        options.forEachIndexed { i, (value, label) ->
            if (i > 0) addView(View(this@MainActivity).apply { setBackgroundColor(Tokens.border) }, LinearLayout.LayoutParams(dpi(1), ViewGroup.LayoutParams.MATCH_PARENT))
            val b = text(label, 14f, Tokens.mutedForeground, Tokens.monoSemibold).apply {
                gravity = Gravity.CENTER
                setPadding(dpi(12), dpi(8), dpi(12), dpi(8))
                setOnClickListener { onPick(value); render() }
            }
            store.add(value to b)
            addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun paintSegmented(store: List<Pair<Int, TextView>>, current: Int) {
        for ((value, b) in store) {
            val on = value == current
            b.setTextColor(if (on) Tokens.primaryForeground else Tokens.mutedForeground)
            b.background = if (on) rounded(Tokens.primary, radiusDp = 5f) else null
            b.isSelected = on
            b.contentDescription = if (on) "${b.text}, selected" else b.text
        }
    }

    /** Hero figure: muted label, mono value, with the colored left rule the live cover uses. */
    private fun heroStat(label: String, accent: Int): Pair<View, TextView> {
        val value = mono("", 20f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(View(this@MainActivity).apply { setBackgroundColor(accent) }, LinearLayout.LayoutParams(dpi(2), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(vertical().apply {
                setPadding(dpi(10), dpi(2), 0, dpi(2))
                addView(text(label, 14f, Tokens.mutedForeground))
                addView(value, lp(top = 6))
            })
        }
        return box to value
    }

    // --- Layout ---------------------------------------------------------------------------------

    private fun build(landscape: Boolean): View {
        val statusColumn = vertical().apply {
            addView(controlBar())
            addView(cover(landscape), lp(top = 12))
            addView(readings(), lp(top = 8))
            addView(lastReading())
        }
        val setupColumn = vertical().apply {
            addView(gameFolder())
            addView(output())
            addView(archiveSection())
            addView(settingsSection())
        }
        // The first section header in the setup column sits level with the control bar in landscape.
        (setupColumn.getChildAt(0).layoutParams as LinearLayout.LayoutParams).topMargin = if (landscape) 0 else dpi(32)

        val content: View = if (landscape) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(statusColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(setupColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpi(32) })
            }
        } else {
            vertical().apply {
                addView(statusColumn)
                addView(setupColumn)
            }
        }
        val page = vertical().apply {
            addView(brandBar())
            addView(content, lp(top = 16))
            addView(footer(), lp(top = 40))
        }
        val pad = if (landscape) 28 else 16
        val frame = FrameLayout(this).apply {
            setPadding(dpi(pad), dpi(16), dpi(pad), dpi(24))
            // A wide phone keeps phone-shaped columns rather than stretching across a tablet.
            addView(page, FrameLayout.LayoutParams(
                if (landscape) dpi(960).coerceAtMost(resources.displayMetrics.widthPixels - dpi(2 * pad)) else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL,
            ))
        }
        return ScrollView(this).apply {
            setBackgroundColor(Tokens.background)
            isFillViewport = true
            addView(frame)
        }
    }

    private fun mark(alpha: Float = 1f): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.rend_mark)
        scaleType = ImageView.ScaleType.FIT_CENTER
        adjustViewBounds = true
        this.alpha = alpha
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** The app's name the way the desktop app's sidebar shows it: the mark, then the wordmark. */
    private fun brandBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = "Project Rend Companion"
        addView(mark(), LinearLayout.LayoutParams(dpi(30), dpi(34)))
        addView(vertical().apply {
            setPadding(dpi(10), 0, 0, 0)
            addView(text("Project Rend", 18f, face = Tokens.sansSemibold).apply { letterSpacing = -0.01f })
            addView(text("Companion", 13f, Tokens.brandLavender, Tokens.monoSemibold).apply { letterSpacing = 0.08f })
        })
    }

    private fun footer(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        addView(mark(0.55f), LinearLayout.LayoutParams(dpi(14), dpi(16)))
        addView(text("Project Rend Companion · v" + appVersion(), 13f, Tokens.mutedForeground), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dpi(8) })
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    private fun controlBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(Tokens.alpha(Tokens.card, 0.4f), Tokens.alpha(Tokens.border, 0.6f), 12f)
        setPadding(dpi(12), dpi(8), dpi(8), dpi(8))
        statusDot = StatusDot(this@MainActivity)
        addView(statusDot, LinearLayout.LayoutParams(dpi(20), dpi(20)))
        addView(vertical().apply {
            setPadding(dpi(8), 0, dpi(8), 0)
            statusWord = text("", 14f, face = Tokens.sansSemibold)
            statusLine = text("", 14f, Tokens.mutedForeground).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            addView(statusWord)
            addView(statusLine, lp(top = 3))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toggleButton = button("", primary = true) { toggle() }.apply { setPadding(dpi(14), dpi(9), dpi(14), dpi(9)) }
        addView(toggleButton)
    }

    private fun cover(landscape: Boolean): View {
        val frame = FrameLayout(this)
        frame.background = AccentWash()
        val body = vertical().apply {
            setPadding(dpi(4), dpi(20), dpi(4), dpi(8))
            addView(text("Readings", 14f, Tokens.mutedForeground, Tokens.sansSemibold))
            headline = mono("0", if (landscape) 56f else 60f).apply { letterSpacing = -0.02f }
            addView(headline, lp(top = 10))

            // Hero band over a hairline: two columns on a phone, four when there is room.
            addView(View(this@MainActivity).apply { setBackgroundColor(Tokens.alpha(Tokens.border, 0.4f)) }, lp(h = dpi(1), top = 20))
            val lastRead = heroStat("Last Read", Tokens.primary)
            val wrote = heroStat("Game Wrote", Tokens.success)
            val file = heroStat("Covers", Tokens.highlight)
            val size = heroStat("File Size", Tokens.mutedForeground)
            heroLastRead = lastRead.second; heroWrote = wrote.second; heroKept = file.second; heroStored = size.second
            val cells = listOf(lastRead.first, wrote.first, file.first, size.first)
            val perRow = if (landscape && resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 900) 4 else 2
            cells.chunked(perRow).forEachIndexed { r, chunk ->
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    chunk.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
                }, lp(top = if (r == 0) 18 else 16))
            }
        }
        // The mark as a quiet indigo emblem behind the figures, whole, never cropped by the edge.
        frame.addView(mark(0.28f).apply {
            setColorFilter(Tokens.brandIndigo, android.graphics.PorterDuff.Mode.SRC_IN)
        }, FrameLayout.LayoutParams(dpi(104), dpi(120), Gravity.TOP or Gravity.END).apply {
            topMargin = dpi(20)
            marginEnd = dpi(16)
        })
        frame.addView(body)
        return frame
    }

    private fun readings(): View = vertical().apply {
        setPadding(dpi(4), dpi(16), dpi(4), 0)
        addView(text("Last 2 Hours", 14f, Tokens.mutedForeground, Tokens.sansSemibold))
        runway = ReadingsRunway(this@MainActivity)
        addView(runway, lp(top = 6))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            runwayLeft = mono("", 14f, Tokens.mutedForeground, bold = false)
            addView(runwayLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(mono("Now", 14f, Tokens.mutedForeground, bold = false))
        }, lp(top = 2))
        problemText = text("", 14f, Tokens.amber).apply { setLineSpacing(0f, 1.3f); visibility = View.GONE }
        addView(problemText, lp(top = 14))
    }

    /** The newest export's own figures, so a player can match them against the game. */
    private fun lastReading(): View = section("Last Reading").apply {
        readingEmpty = text("No export read yet.", 14f, Tokens.mutedForeground)
        addView(readingEmpty, lp(top = 12))
        readingRows = vertical()
        for ((key, label, color) in listOf(
            Triple("account", "Account", Tokens.foreground),
            Triple("run", "Run", Tokens.foreground),
            Triple("time", "Run Time", Tokens.foreground),
            Triple("coins", "Coins This Run", Tokens.success),
            Triple("cells", "Cells This Run", Tokens.primary),
            Triple("dice", "Dice This Run", Tokens.highlight),
            Triple("balance", "Coins", Tokens.foreground),
        )) {
            val v = mono("", 14f, color)
            readingValues[key] = v
            readingRows.addView(ledgerRow(label, v))
        }
        addView(readingRows)
    }

    private fun gameFolder(): View = section("Game Folder").apply {
        accessValue = text("", 14f, face = Tokens.sansSemibold)
        folderValue = mono("", 14f, bold = false)
        addView(ledgerRow("Access", accessValue))
        addView(ledgerRow("Folder", folderValue))
        accessNotice = text("", 14f, Tokens.amber).apply { setLineSpacing(0f, 1.3f) }
        addView(accessNotice, lp(top = 12))
        storageButton = button("Allow Storage Access") { requestStorage() }
        addView(storageButton, lp(top = 12))
        grantButton = button("Grant Game Folder") { pickGameFolder() }
        addView(grantButton, lp(top = 8))
        rootChip = text("Use Root", 14f, face = Tokens.sansSemibold).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(14), dpi(8), dpi(14), dpi(8))
            setOnClickListener { toggleRoot() }
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(rootChip)
            val needed = if (Build.VERSION.SDK_INT >= 35) "Android 15 and later" else "When the picker refuses"
            addView(text(needed, 14f, Tokens.mutedForeground).apply { setPadding(dpi(12), 0, 0, 0) })
        }, lp(top = 12))
    }

    private fun output(): View = section("Output").apply {
        addView(segmented(
            listOf(OutputMode.DOWNLOADS.ordinal to "Downloads", OutputMode.GAME.ordinal to "Game Folder", OutputMode.CHOSEN.ordinal to "Other"),
            outputSegment,
        ) { pickOutputMode(OutputMode.entries[it]) }, lp(top = 14))
        outputValue = mono("", 14f, bold = false)
        fileValue = mono("", 14f, bold = false)
        addView(ledgerRow("Folder", outputValue), lp(top = 6))
        addView(ledgerRow("Current File", fileValue))
        filterRow = ledgerRow("FolderSync Filter", mono("rend_timeline", 14f))
        addView(filterRow)
        copyChip = text("Copy tool_export.json Here", 14f, face = Tokens.sansSemibold).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(14), dpi(8), dpi(14), dpi(8))
            setOnClickListener {
                settings.copyExport = !settings.copyExport
                render()
            }
        }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(copyChip)
        }, lp(top = 12))
        chooseButton = button("Choose Folder") { pickOutputFolder() }
        addView(chooseButton, lp(top = 12))
    }

    private fun archiveSection(): View = section("Archive").apply {
        archiveValue = mono("", 14f, bold = false)
        archiveOldest = mono("", 14f, bold = false)
        archiveSent = mono("", 14f, bold = false)
        addView(ledgerRow("Keeps", mono("${Archive.KEEP_DAYS} days", 14f, bold = false)), lp(top = 6))
        addView(ledgerRow("Stored", archiveValue))
        addView(ledgerRow("Oldest", archiveOldest))
        addView(ledgerRow("Last Sent", archiveSent))
        sendButton = button("Send Archive To Sync Folder") { sendArchive() }
        addView(sendButton, lp(top = 12))
    }

    private fun settingsSection(): View = section("Settings").apply {
        addView(text("Check Every", 14f, Tokens.mutedForeground), lp(top = 14))
        addView(segmented(listOf(10 to "10s", 20 to "20s", 60 to "60s", 120 to "2m"), pollSegment) { settings.pollSeconds = it }, lp(top = 8))
        addView(text("Sync File Holds", 14f, Tokens.mutedForeground), lp(top = 16))
        addView(segmented(listOf(24 to "1 day", 72 to "3 days", 168 to "7 days"), keepSegment) { settings.windowHours = it }, lp(top = 8))
        addView(button("Battery Settings") {
            startActivity(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }, lp(top = 16))
    }

    // --- State ----------------------------------------------------------------------------------

    private fun clock(ms: Long): String = android.text.format.DateFormat.getTimeFormat(this).format(Date(ms))

    private fun ago(ms: Long, now: Long): String {
        val min = ((now - ms) / 60_000).toInt()
        return when {
            min < 1 -> "just now"
            min < 60 -> "$min min ago"
            else -> "${min / 60}h ${min % 60}m ago"
        }
    }

    private fun filesLabel(n: Int): String = if (n == 1) "1 file" else "$n files"

    private fun bytes(n: Long): String = when {
        n >= 1024L * 1024 -> String.format("%.1f MB", n / (1024.0 * 1024))
        else -> "${(n + 1023) / 1024} KB"
    }

    /** The game's own notation: 1.23K, 4.56M ... 30.88Q. */
    private fun abbreviate(v: Double): String {
        var x = v
        var i = 0
        while (kotlin.math.abs(x) >= 1000 && i < SUFFIXES.size - 1) {
            x /= 1000
            i++
        }
        return if (i == 0) String.format("%,.0f", x) else String.format("%.2f", x) + SUFFIXES[i]
    }

    private fun duration(seconds: Double): String {
        val total = seconds.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${m}m ${total % 60}s"
    }

    private fun renderLastReading(r: LastReading?) {
        readingEmpty.visibility = if (r == null) View.VISIBLE else View.GONE
        readingRows.visibility = if (r == null) View.GONE else View.VISIBLE
        if (r == null) return
        fun set(key: String, value: String?) {
            val v = readingValues.getValue(key)
            v.text = value ?: "Not in export"
            v.alpha = if (value == null) 0.5f else 1f
        }
        set("account", listOfNotNull(r.userName, r.towerId).joinToString(" · ").ifEmpty { null })
        val between = "Between runs"
        set("run", if (!r.runActive) between else listOfNotNull(
            r.tier?.let { "Tier $it" },
            r.wave?.let { "Wave " + String.format("%,d", it) },
            if (r.tournament) "Tournament" else null,
        ).joinToString(" · "))
        set("time", if (r.runActive) r.runSeconds?.let(::duration) else between)
        set("coins", if (r.runActive) r.coins?.let(::abbreviate) else between)
        set("cells", if (r.runActive) r.cells?.let(::abbreviate) else between)
        set("dice", if (r.runActive) r.dice?.let(::abbreviate) else between)
        set("balance", r.coinBalance?.let(::abbreviate))
    }

    private fun accessLabel(folder: GameFolder?): String = when (folder) {
        is DirectFolder -> "Storage Permission"
        is TreeFolder -> "Folder Grant"
        is RootFolder -> "Root"
        else -> "None"
    }

    private fun render() {
        val now = System.currentTimeMillis()
        val running = RecorderService.running
        val problem = Status.problem
        val stale = running && Status.lastReadAt > 0 && now - Status.lastReadAt > 15 * 60_000

        statusDot.live = running && problem == null && !stale
        statusDot.color = when {
            !running -> Tokens.mutedForeground
            problem != null || stale -> Tokens.amber
            else -> Tokens.success
        }
        statusWord.text = if (running) "Recording" else "Stopped"
        statusLine.text = when {
            !running -> "Start to record the game's exports"
            Status.lastReadAt > 0 -> "Last read ${ago(Status.lastReadAt, now)}"
            else -> "Waiting for the game to write its export"
        }
        toggleButton.text = if (running) "Stop" else "Start Recording"
        styleButton(toggleButton, primary = !running)

        headline.text = Status.framesThisSession.toString()
        heroLastRead.text = if (Status.lastReadAt > 0) clock(Status.lastReadAt) else "Never"
        heroWrote.text = Status.lastExportedAt?.let { at ->
            try {
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                fmt.parse(at.take(19))?.let { clock(it.time) }
            } catch (_: Exception) {
                null
            }
        } ?: "Unknown"
        heroKept.text = if (Status.coversSince > 0) duration((now - Status.coversSince) / 1000.0) else "None"
        heroStored.text = if (Status.fileBytes > 0) bytes(Status.fileBytes) else "None"
        listOf(heroLastRead, heroWrote, heroKept, heroStored).forEach {
            it.setTextColor(if (it.text == "Never" || it.text == "Unknown" || it.text == "None") Tokens.mutedForeground else Tokens.foreground)
        }

        runway.now = now
        runway.sessionStart = if (running) Status.sessionStartedAt else now
        runway.readings = Status.readingsSince(now - runway.windowMs)
        runway.live = running
        runwayLeft.text = if (running && Status.sessionStartedAt > now - runway.windowMs) clock(Status.sessionStartedAt) else "2h ago"
        renderLastReading(Status.lastReading)
        problemText.text = problem ?: ""
        problemText.visibility = if (problem != null && running) View.VISIBLE else View.GONE

        // Through Android 10 the app runs with legacy storage, where both reading the game's folder
        // and writing Download/RendCompanion go through the storage permission. From 11 it does nothing.
        val needsStoragePermission = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        val game = currentGame()
        if (game != null) accessProblem = null
        val accessIssue = accessProblem
        // Android 15 hides Android/data from every file picker (ExternalStorageProvider), so no grant works.
        val pickerBlocked = Build.VERSION.SDK_INT >= 35
        accessValue.text = accessLabel(game)
        accessValue.setTextColor(if (game == null) Tokens.amber else Tokens.foreground)
        folderValue.text = game?.label ?: GAME_FILES_RELATIVE
        accessNotice.text = when {
            game != null -> ""
            needsStoragePermission -> "Allow storage access to read the game's folder."
            accessIssue != null -> accessIssue
            pickerBlocked -> "Android ${Build.VERSION.RELEASE} hides the game's folder from other apps. Use root if the cloud phone offers it."
            else -> "Tap Grant Game Folder, open the game's files folder, then Use This Folder."
        }
        accessNotice.visibility = if (game == null) View.VISIBLE else View.GONE
        storageButton.visibility = if (needsStoragePermission) View.VISIBLE else View.GONE
        grantButton.visibility = if (game is TreeFolder || (game == null && !pickerBlocked)) View.VISIBLE else View.GONE
        val rootOn = settings.useRoot
        rootChip.setTextColor(if (rootOn) Tokens.primaryForeground else Tokens.mutedForeground)
        pressable(rootChip, if (rootOn) Tokens.primary else Tokens.background, if (rootOn) Tokens.primary else Tokens.border, 999f)
        rootChip.isSelected = rootOn
        rootChip.contentDescription = if (rootOn) "Use Root, on" else "Use Root, off"

        val mode = settings.outputMode
        val outputTree = settings.outputTree
        outputValue.text = when {
            mode == OutputMode.GAME -> "Next to tool_export.json"
            mode == OutputMode.CHOSEN && outputTree != null -> Uri.decode(DocumentsContract.getTreeDocumentId(outputTree))
            else -> "Download/${Settings.DOWNLOADS_FOLDER}"
        }
        fileValue.text = Status.segmentName ?: "None yet"
        fileValue.setTextColor(if (Status.segmentName == null) Tokens.mutedForeground else Tokens.foreground)
        // Beside the export, the existing FolderSync pair needs one more filter. Anywhere else the
        // pair syncs the whole folder, and the copy of the export rides along.
        filterRow.visibility = if (mode == OutputMode.GAME) View.VISIBLE else View.GONE
        copyChip.visibility = if (mode == OutputMode.GAME) View.GONE else View.VISIBLE
        val copyOn = settings.copyExport
        copyChip.setTextColor(if (copyOn) Tokens.primaryForeground else Tokens.mutedForeground)
        pressable(copyChip, if (copyOn) Tokens.primary else Tokens.background, if (copyOn) Tokens.primary else Tokens.border, 999f)
        copyChip.contentDescription = if (copyOn) "Copy tool_export.json here, on" else "Copy tool_export.json here, off"
        chooseButton.visibility = if (mode == OutputMode.CHOSEN) View.VISIBLE else View.GONE
        paintSegmented(outputSegment, mode.ordinal)

        paintSegmented(pollSegment, settings.pollSeconds)
        paintSegmented(keepSegment, settings.windowHours)

        val now2 = System.currentTimeMillis()
        if (archiveSummary == null || now2 - archiveCheckedAt >= 10_000) {
            archiveSummary = Archive.summary(settings.archiveDir())
            archiveCheckedAt = now2
        }
        val summary = archiveSummary!!
        archiveValue.text = if (summary.files > 0) "${filesLabel(summary.files)} · ${bytes(summary.bytes)}" else "None yet"
        archiveOldest.text = if (summary.oldest > 0) android.text.format.DateFormat.getMediumDateFormat(this).format(Date(summary.oldest)) else "None"
        val sentAt = settings.archiveSentAt
        archiveSent.text = when {
            sending -> "Sending"
            sentAt <= 0 -> "Never"
            sentFiles >= 0 -> clock(sentAt) + " · " + filesLabel(sentFiles)
            else -> android.text.format.DateFormat.getMediumDateFormat(this).format(Date(sentAt)) + " " + clock(sentAt)
        }
        sendButton.isEnabled = !sending && summary.files > 0
        sendButton.alpha = if (sendButton.isEnabled) 1f else 0.5f
    }

    // --- Actions --------------------------------------------------------------------------------

    private fun toggle() {
        if (RecorderService.running) {
            settings.recording = false
            RecorderService.stop(this)
        } else {
            settings.recording = true
            // Android 13+: without this the recorder still runs, but its notification is hidden.
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            }
            RecorderService.start(this)
        }
        ui.postDelayed({ render() }, 300)
    }

    private var gameCache: GameFolder? = null
    private var gameCheckedAt = 0L

    private fun currentGame(): GameFolder? {
        val now = System.currentTimeMillis()
        if (now - gameCheckedAt >= 10_000) {
            gameCache = settings.resolveGameFolder()
            gameCheckedAt = now
        }
        return gameCache
    }

    private fun toggleRoot() {
        gameCheckedAt = 0
        if (settings.useRoot) {
            settings.useRoot = false
        } else if (RootFolder.available()) {
            settings.useRoot = true
        } else {
            accessProblem = "Root was not granted. Turn on root for Rend Companion in the cloud phone's settings."
        }
        render()
    }

    private fun requestStorage() {
        requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
    }

    private fun treeIntent(hint: Uri?): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        if (hint != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) putExtra(DocumentsContract.EXTRA_INITIAL_URI, hint)
    }

    /** The file pickers on this phone, the phone's own first (see [pickerOrder]). */
    private fun treePickers(): List<String> = try {
        @Suppress("DEPRECATION")
        val found = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL,
        )
        pickerOrder(found.map { it.activityInfo.packageName })
    } catch (_: Exception) {
        emptyList()
    }

    /** Opens a picker at the game's folder: the phone's own first, then after each miss the next. */
    private fun pickGameFolder() {
        val pickers = treePickers()
        val intent = treeIntent(TreeFolder.gameFolderHint())
        // One picker is the default anyway; naming it would only break a phone that has none.
        if (pickers.size > 1) intent.setPackage(pickers[pickerMisses % pickers.size])
        try {
            startActivityForResult(intent, REQ_GAME_TREE)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivityForResult(treeIntent(TreeFolder.gameFolderHint()), REQ_GAME_TREE)
            } catch (_: ActivityNotFoundException) {
                accessProblem = "This phone has no file picker. Use root if the cloud phone offers it."
                render()
            }
        }
    }

    /**
     * Keeps a grant that reaches the game's folder. Any other grant is released: a picker that
     * refuses Android/data opens some other folder, and a player who taps Use This Folder there
     * would leave the app holding a folder it never reads. The next tap then tries the next picker.
     */
    private fun gameFolderPicked(uri: Uri?) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val reached = uri != null && try {
            contentResolver.takePersistableUriPermission(uri, flags)
            isGameFolderDocId(DocumentsContract.getTreeDocumentId(uri)) || TreeFolder(this, uri).canReadExport()
        } catch (_: Exception) {
            false
        }
        if (reached) {
            settings.gameTree = uri
            pickerMisses = 0
            accessProblem = null
        } else {
            // The same folder may already be held as the output folder; keep that grant.
            if (uri != null && uri != settings.outputTree && uri != settings.gameTree) {
                try { contentResolver.releasePersistableUriPermission(uri, flags) } catch (_: Exception) {}
            }
            pickerMisses++
            val pickers = treePickers().size
            accessProblem = when {
                // Android 10 and older restrict no picker: the player only needs to find the folder.
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                    if (uri == null) null else "That was not the game's folder. Tap Grant Game Folder, open $GAME_FILES_RELATIVE, then Use This Folder."
                pickerMisses < pickers ->
                    "That was not the game's folder. Tap Grant Game Folder to try the phone's other file picker."
                uri != null || pickers > 1 ->
                    "No file picker on this phone gave the game's folder. Use root if the cloud phone offers it."
                else -> null
            }
        }
        gameCheckedAt = 0
        render()
    }

    private fun pickOutputFolder() = startActivityForResult(treeIntent(null), REQ_OUTPUT_TREE)

    /** Finish each archived day into the sync folder, off the screen's thread. */
    private fun sendArchive() {
        if (sending) return
        sending = true
        render()
        val output = if (settings.outputMode == OutputMode.GAME) currentGame() else settings.resolveOutputFolder(DirectFolder(settings.gameDir()))
        Thread {
            val n = try {
                if (output == null) -1 else Archive.send(settings.archiveDir(), output)
            } catch (_: Exception) {
                -1
            }
            ui.post {
                sending = false
                if (n >= 0) {
                    settings.archiveSentAt = System.currentTimeMillis()
                    sentFiles = n
                }
                render()
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun pickOutputMode(mode: OutputMode) {
        settings.outputMode = mode
        if (mode == OutputMode.CHOSEN && settings.outputTree == null) pickOutputFolder()
    }

    @Deprecated("Activity result API needs AndroidX; this app has no support libraries")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_GAME_TREE) {
            gameFolderPicked(if (resultCode == RESULT_OK) uri else null)
            return
        }
        if (resultCode != RESULT_OK || uri == null) return
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (requestCode == REQ_OUTPUT_TREE) settings.outputTree = uri
        gameCheckedAt = 0
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        gameCheckedAt = 0
        render()
    }

    companion object {
        private const val REQ_STORAGE = 1
        private const val REQ_GAME_TREE = 2
        private const val REQ_OUTPUT_TREE = 3
        private const val REQ_NOTIFICATIONS = 4
        /** COINS_SUFFIXES in src/lib/constants.ts. */
        private val SUFFIXES = listOf("", "K", "M", "B", "T", "q", "Q", "s", "S", "O", "N", "D", "aa", "ab", "ac", "ad", "ae")
    }
}
