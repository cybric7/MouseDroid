// BuildActivity — "Build on this phone": a progress line and a scrolling log
// over BuildRun. Opened from the launcher; runs in the launcher's process.
//
// It gets a compiler, .NET and Unity's files onto the phone, then builds the game's code (libil2cpp.so) from the player's game files. Once a build is
// installed, Play starts it instead of the code in the APK; "Go back to the code in the app"
// removes it again. The game's data is not built here yet.

package dev.mousedroid.build

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import dev.mousedroid.launcher.FreeSpace
import dev.mousedroid.launcher.LauncherLog
import dev.mousedroid.shell.GameCode

class BuildActivity : Activity() {

    // The launcher's colours (launcher/Ui.java, which is private to its package).
    private val bg = 0xFF121212.toInt()
    private val card = 0xFF1E1E1E.toInt()
    private val text = 0xFFEDE6D6.toInt()
    private val dim = 0xFF9A9384.toInt()
    private val accent = 0xFFE8C46A.toInt()

    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var button: Button
    private lateinit var revert: Button
    private lateinit var freeSpace: Button
    private var asking = false
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private var shownLines = -1

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        LauncherLog.init(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        setContentView(build())
    }

    override fun onResume() {
        super.onResume()
        BuildRun.listener = { refresh() }
        refresh()
    }

    override fun onPause() {
        BuildRun.listener = null
        super.onPause()
    }

    private fun dp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun label(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun matchWrap(top: Float) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            val p = dp(20f)
            setPadding(p, p, p, p)
        }
        root.addView(label("Build on this phone", 28f, text, true))
        root.addView(
            label(
                "Downloads a compiler (about 0.5 GB on the phone) and Unity's own files " +
                    "(a 2.4 GB download, 0.3 GB kept), then builds the game from your game files: its code " +
                    "(about 3 GB of working files, about 20 minutes the first time) and its data (about " +
                    "14 GB beside the game's own 10 GB, about 15 minutes). Play then starts the game " +
                    "built here. Use Wi-Fi, and keep this screen open.",
                14f, dim,
            ),
            matchWrap(6f),
        )

        status = label("", 15f, accent)
        root.addView(status, matchWrap(16f))
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        root.addView(bar, matchWrap(6f))

        button = Button(this).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(0xFF1A1A1A.toInt())
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(accent) }
            stateListAnimator = null
            setOnClickListener { if (BuildRun.running) BuildRun.stop() else BuildRun.start(this@BuildActivity) }
        }
        root.addView(button, matchWrap(12f))

        // Only while a build made here is installed: the way back to the code in the APK.
        revert = Button(this).apply {
            isAllCaps = false
            text = "Go back to the code in the app"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(dim)
            background = null
            setOnClickListener {
                BuildInstallation.remove(BuildInstallation.pkgDir(this@BuildActivity))
                LauncherLog.log("build: the phone-built code was removed; Play uses the code in the APK")
                refresh()
            }
        }
        root.addView(revert, matchWrap(0f))

        // Once the game is built: the game files and the build's copy of the data can go.
        freeSpace = Button(this).apply {
            isAllCaps = false
            text = "Free up space…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(accent)
            background = null
            setOnClickListener { offerFreeSpace() }
        }
        root.addView(freeSpace, matchWrap(0f))

        log = label("", 12f, dim).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(card) }
            val p = dp(12f)
            setPadding(p, p, p, p)
            addView(log)
        }
        root.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(16f)
        })
        return root
    }

    private fun refresh() {
        val running = BuildRun.running
        status.text = when {
            BuildRun.step.isEmpty() -> "Nothing running. Steps already done are skipped."
            BuildRun.detail.isEmpty() -> BuildRun.step
            else -> "${BuildRun.step}: ${BuildRun.detail}"
        }
        bar.visibility = if (running || BuildRun.fraction >= 1f) View.VISIBLE else View.INVISIBLE
        bar.isIndeterminate = running && BuildRun.fraction < 0f
        if (BuildRun.fraction >= 0f) bar.progress = (BuildRun.fraction * 1000).toInt()
        button.text = if (running) "Stop" else "Start"
        val installed = BuildInstallation.installed(BuildInstallation.pkgDir(this)) != null
        // (The APK without an engine has no code of its own to go back to.)
        revert.visibility =
            if (installed && !running && GameCode.engineInApk(this)) View.VISIBLE else View.GONE
        freeSpace.visibility = if (!running && FreeSpace.mayFree(this)) View.VISIBLE else View.GONE
        // A build that just ended well: offer it once, right away.
        if (!running && BuildRun.offerFreeSpace) {
            BuildRun.offerFreeSpace = false
            offerFreeSpace()
        }

        // A long download must not end because the screen timed out and the phone dozed.
        if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (BuildRun.lines.size != shownLines || running) {
            updateLog()
        }
    }

    /**
     * Asks whether to delete what the built game no longer needs (launcher/FreeSpace.java): the
     * Steam download and the build's copy of the data. A folder the player chose is only named.
     * Measuring walks about 11,000 files, so it happens off the main thread.
     */
    private fun offerFreeSpace() {
        if (asking) return
        asking = true
        Thread({
            val offer = FreeSpace.measure(this)
            runOnUiThread {
                asking = false
                if (offer == null || isFinishing || isDestroyed) return@runOnUiThread
                val dialog = AlertDialog.Builder(this).setTitle(offer.title()).setMessage(offer.message())
                if (offer.freeable() > 0) {
                    dialog.setPositiveButton("Free up ${offer.amount()}") { _, _ -> free() }
                    dialog.setNegativeButton("Keep them for now", null)
                } else {
                    dialog.setPositiveButton("OK", null)
                }
                dialog.show()
            }
        }, "FreeSpace-measure").apply { isDaemon = true }.start()
    }

    private fun free() {
        freeSpace.isEnabled = false
        Thread({
            val freed = FreeSpace.free(this)
            runOnUiThread {
                freeSpace.isEnabled = true
                refresh()
                status.text = "Freed ${FreeSpace.Offer.megabytes(freed)}. Play starts the game as before."
            }
        }, "FreeSpace-free").apply { isDaemon = true }.start()
    }

    private fun updateLog() {
        val joined = BuildRun.lines.joinToString("\n")
        if (joined != log.text.toString()) {
            log.text = joined
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
        shownLines = BuildRun.lines.size
    }
}
