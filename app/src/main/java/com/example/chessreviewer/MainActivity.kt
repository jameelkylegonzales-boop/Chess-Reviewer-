package com.example.chessreviewer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.util.Locale

class MainActivity : Activity() {
    private val reqCapture = 100
    private val reqShizuku = 200
    private var engine: StockfishEngine? = null
    private lateinit var shizuku: ShizukuCapture
    private var shizukuOut: TextView? = null
    private var shizukuButtonsBox: LinearLayout? = null

    private var overlaySetupBox: LinearLayout? = null
    private var scrollView: ScrollView? = null

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == reqShizuku) refreshShizuku()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        shizuku = ShizukuCapture(applicationContext)
        engine = StockfishEngine(this)
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }

        buildUi()
        refreshShizuku()
        refreshOverlaySetupVisibility()
    }

    private fun buildUi() {
        val dark = AppSettings.isDarkTheme(this)
        val bgColor = if (dark) Color.rgb(18, 20, 24) else Color.rgb(248, 249, 251)
        val textColor = if (dark) Color.WHITE else Color.rgb(20, 22, 26)
        val subTextColor = if (dark) Color.rgb(190, 196, 206) else Color.rgb(75, 82, 92)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(40, 64, 40, 80)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "Chess Reviewer"
            textSize = 22f
            setTextColor(textColor)
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val gearBtn = Button(this).apply {
            text = "⚙"
            textSize = 18f
            isAllCaps = false
            setOnClickListener { openSettingsDialog() }
        }
        topBar.addView(gearBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(topBar)

        val setupBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 16, 0, 16)
        }
        overlaySetupBox = setupBox

        val tutorialText = TextView(this).apply {
            textSize = 15f
            setTextColor(subTextColor)
            text = "One-time setup:\n" +
                "1. Tap 'Allow overlay' and turn it on.\n" +
                "2. Tap 'Start' to launch the floating dock, then switch to your Chess app.\n" +
                "3. Pick your color (White or Black) and tap Capture whenever you want a move arrow."
        }
        setupBox.addView(tutorialText)

        val overlayBtn = Button(this).apply {
            text = "Allow overlay"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        setupBox.addView(overlayBtn)
        col.addView(setupBox)

        val startBtn = Button(this).apply {
            text = "Start"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    refreshOverlaySetupVisibility()
                    Toast.makeText(this@MainActivity, "Allow 'Display over other apps' first", Toast.LENGTH_LONG).show()
                } else {
                    val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    @Suppress("DEPRECATION")
                    startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
                }
            }
        }
        col.addView(startBtn)

        val stopBtn = Button(this).apply {
            text = "Stop"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        }
        col.addView(stopBtn)

        val shizukuLabel = TextView(this).apply {
            textSize = 16f
            setTextColor(textColor)
            text = "\nProtected screens (FLAG_SECURE):"
        }
        col.addView(shizukuLabel)

        val shizukuOut = TextView(this).apply {
            textSize = 14f
            setTextColor(subTextColor)
        }
        this.shizukuOut = shizukuOut
        col.addView(shizukuOut)

        val shizukuBtns = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        shizukuButtonsBox = shizukuBtns

        val grantBtn = Button(this).apply {
            text = "Grant Shizuku access"
            setOnClickListener { requestShizukuPermission() }
        }
        shizukuBtns.addView(grantBtn)

        val openBtn = Button(this).apply {
            text = "Open Shizuku"
            setOnClickListener { openShizuku() }
        }
        shizukuBtns.addView(openBtn)

        val checkBtn = Button(this).apply {
            text = "Check screen access"
            setOnClickListener {
                shizukuOut.text = "Checking root, then Shizuku…"
                Thread {
                    val secure = SecureCapture(this@MainActivity, cacheDir)
                    val dm = resources.displayMetrics
                    val shot = secure.grab(dm.widthPixels, dm.heightPixels)
                    val message = if (shot == null) {
                        "Can't read protected screens: " + secure.lastError +
                            ".\n" + secure.describe() +
                            "\nThey will stay black; type the position in below instead."
                    } else {
                        val size = shot.width.toString() + "x" + shot.height
                        shot.recycle()
                        "Works (" + secure.describe() + ") read the screen at " + size +
                            ". Protected screens are readable while the app is running."
                    }
                    runOnUiThread { shizukuOut.text = message }
                }.start()
            }
        }
        shizukuBtns.addView(checkBtn)
        col.addView(shizukuBtns)

        val strengthLabel = TextView(this).apply {
            textSize = 16f
            setTextColor(textColor)
            text = "\nStockfish strength:"
        }
        col.addView(strengthLabel)

        val strengthOut = TextView(this).apply {
            textSize = 14f
            setTextColor(subTextColor)
        }
        col.addView(strengthOut)

        val seek = SeekBar(this).apply {
            max = (EngineSettings.MAX_ELO - EngineSettings.MIN_ELO) / EngineSettings.STEP
            progress = ((EngineSettings.elo(this@MainActivity) ?: EngineSettings.MAX_ELO) - EngineSettings.MIN_ELO) / EngineSettings.STEP
        }

        val fullChk = CheckBox(this).apply {
            text = "Full strength"
            setTextColor(textColor)
            isChecked = EngineSettings.elo(this@MainActivity) == null
        }

        fun refreshStrengthOut() {
            val v = EngineSettings.targetElo(fullChk.isChecked, seek.progress)
            strengthOut.text = EngineSettings.label(v) +
                (if (v == null) ". The engine plays its hardest." else " (slide right for stronger play)")
        }
        refreshStrengthOut()

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fullChk.isChecked) refreshStrengthOut()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                if (!fullChk.isChecked) {
                    engine?.setElo(EngineSettings.targetElo(false, seek.progress))
                }
            }
        })

        fullChk.setOnCheckedChangeListener { _, full ->
            refreshStrengthOut()
            engine?.setElo(EngineSettings.targetElo(full, seek.progress))
        }
        col.addView(seek)
        col.addView(fullChk)

        val posLabel = TextView(this).apply {
            textSize = 16f
            setTextColor(textColor)
            text = "\nAnalyze a position by hand:"
        }
        col.addView(posLabel)

        val posInput = EditText(this).apply {
            hint = "Paste a FEN, or UCI moves from the start, e.g. e2e4 e7e5 g1f3"
            setTextColor(textColor)
            setHintTextColor(subTextColor)
            minLines = 2
        }
        col.addView(posInput)

        val result = TextView(this).apply {
            textSize = 18f
            setTextColor(textColor)
        }

        val analyzeBtn = Button(this).apply {
            text = "Analyze position"
            setOnClickListener { analyze(posInput.text.toString(), result) }
        }
        col.addView(analyzeBtn)
        col.addView(result)

        val scroll = scrollView ?: ScrollView(this).also { scrollView = it }
        scroll.setBackgroundColor(bgColor)
        scroll.removeAllViews()
        scroll.addView(col)
        setContentView(scroll)
    }

    private fun openSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        @Suppress("UseSwitchCompatOrMaterialCode")
        val themeSwitch = Switch(this).apply {
            text = "Dark theme"
            isChecked = AppSettings.isDarkTheme(this@MainActivity)
        }
        box.addView(themeSwitch)

        val colorLabel = TextView(this).apply {
            text = "\nArrow color:"
            textSize = 15f
        }
        box.addView(colorLabel)

        val savedColor = AppSettings.arrowColor(this)
        val options = AppSettings.arrowColorOptions
        var selectedIdx = options.indexOfFirst { it.color == savedColor }.coerceAtLeast(0)

        val colorButtons = mutableListOf<Button>()
        fun updateLabels() {
            for (i in options.indices) {
                val opt = options[i]
                colorButtons[i].text = if (i == selectedIdx) "✓ ${opt.name}" else opt.name
            }
        }

        options.forEachIndexed { idx, opt ->
            val btn = Button(this).apply {
                text = if (idx == selectedIdx) "✓ ${opt.name}" else opt.name
                setOnClickListener {
                    selectedIdx = idx
                    updateLabels()
                    Toast.makeText(this@MainActivity, "Selected: ${opt.name}", Toast.LENGTH_SHORT).show()
                }
            }
            colorButtons.add(btn)
            box.addView(btn)
        }

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                AppSettings.setDarkTheme(this, themeSwitch.isChecked)
                AppSettings.setArrowColor(this, options[selectedIdx].color)
                buildUi()
                refreshShizuku()
                refreshOverlaySetupVisibility()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshOverlaySetupVisibility() {
        val granted = Settings.canDrawOverlays(this)
        overlaySetupBox?.visibility = if (granted) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        refreshShizuku()
        refreshOverlaySetupVisibility()
    }

    private fun refreshShizuku() {
        val out = shizukuOut ?: return
        val active = try {
            shizuku.isRunning() && shizuku.hasPermission()
        } catch (_: Throwable) {
            false
        }
        if (active) {
            out.text = "Shizuku is active"
            out.setTextColor(Color.rgb(46, 204, 113))
            shizukuButtonsBox?.visibility = View.GONE
        } else {
            shizukuButtonsBox?.visibility = View.VISIBLE
            out.text = try {
                shizuku.report()
            } catch (e: Throwable) {
                "Shizuku: " + (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun requestShizukuPermission() {
        val out = shizukuOut ?: return
        try {
            if (!shizuku.isRunning()) {
                out.text = "Shizuku is not running yet. Open it, start it, then come back."
                return
            }
            if (shizuku.hasPermission()) {
                refreshShizuku()
                return
            }
            out.text = "Asking Shizuku for access…"
            Shizuku.requestPermission(reqShizuku)
        } catch (e: Throwable) {
            out.text = "Could not ask Shizuku: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun openShizuku() {
        val launch = try {
            packageManager.getLaunchIntentForPackage(ShizukuCapture.PACKAGE_SHIZUKU)
        } catch (_: Throwable) {
            null
        }
        if (launch != null) {
            startActivity(launch)
            return
        }
        val market = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=" + ShizukuCapture.PACKAGE_SHIZUKU)
        )
        try {
            startActivity(market)
        } catch (_: Throwable) {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + ShizukuCapture.PACKAGE_SHIZUKU)
                )
            )
        }
    }

    private fun analyze(input: String, out: TextView) {
        val text = input.trim()
        if (text.isEmpty()) {
            out.text = "Type or paste a position first."
            return
        }
        val cmd: String
        val blackToMove: Boolean
        if (text.contains('/')) {
            val f = text.split(Regex("\\s+")).toMutableList()
            if (f.size < 2) f.add("w")
            if (f.size < 3) f.add("-")
            if (f.size < 4) f.add("-")
            if (f.size < 5) f.add("0")
            if (f.size < 6) f.add("1")
            cmd = "position fen " + f.joinToString(" ")
            blackToMove = f[1] == "b"
        } else {
            val moves = text.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
            val ok = Regex("[a-h][1-8][a-h][1-8][qrbn]?")
            if (moves.any { !ok.matches(it) }) {
                out.text = "Moves must look like e2e4 (start square + end square), not Nf3. Or paste a FEN."
                return
            }
            cmd = "position startpos moves " + moves.joinToString(" ")
            blackToMove = moves.size % 2 == 1
        }

        out.text = "Thinking…"
        Thread {
            val e = engine ?: StockfishEngine(this).also { engine = it }
            val available = e.available()
            val r = if (available) e.analyzeRaw(cmd, 1000) else null
            runOnUiThread {
                out.text =
                    if (!available) "Stockfish isn't inside this APK (libstockfish.so missing)."
                    else if (r == null) "The engine couldn't read that position."
                    else format(r, blackToMove)
            }
        }.start()
    }

    private fun format(r: EngineResult, black: Boolean): String {
        val b = r.best
        if (b.length < 4 || b == "(none)") return "No legal moves (game over)."
        val mate = r.mate
        val cp = r.cp
        val ev = if (mate != null) {
            val m = if (black) -mate else mate
            if (m > 0) "White mates in $m" else "Black mates in ${-m}"
        } else if (cp != null) {
            String.format(Locale.US, "%+.2f", (if (black) -cp else cp) / 100.0)
        } else "?"
        return (if (black) "Black" else "White") + " to move\nBest move: $b\nEval (White): $ev"
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            moveTaskToBack(true)
        }
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
        engine?.stop()
        super.onDestroy()
    }
}
