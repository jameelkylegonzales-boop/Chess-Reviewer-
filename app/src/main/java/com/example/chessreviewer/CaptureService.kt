package com.example.chessreviewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class CaptureService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var engine: StockfishEngine
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val tracker = Tracker()
    private val brain = MatchBrain()

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var screenW = 0
    private var screenH = 0
    private var started = false

    private lateinit var secure: SecureCapture
    private var secureMode = false
    private var lastSecureTry = 0L
    private val SECURE_POLL_MS = 500L

    @Volatile private var boardRect: IntArray? = null
    @Volatile private var templates: Templates? = null
    @Volatile private var whiteAtBottom = true
    @Volatile private var busy = false

    private val eloSteps = listOf<Int?>(null, 2500, 2000, 1600, 1320, 1100, 900, 700)
    private var eloIdx = 0

    private var lastFrame: Bitmap? = null
    private var stablePos: CharArray? = null
    private var stableKey: String? = null
    private var lastLearnTry = 0L

    private var arrowView: ArrowOverlayView? = null
    private var panel: View? = null
    private var statusView: TextView? = null
    private var captureButton: Button? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("chess", MODE_PRIVATE)
        engine = StockfishEngine(this)
        secure = SecureCapture(this, cacheDir)
        whiteAtBottom = prefs.getBoolean("whiteBottom", true)
        prefs.getString("tpl", null)?.let { templates = Templates.parse(it) }
        prefs.getString("rect", null)?.let { s ->
            val p = s.split(",").mapNotNull { it.toIntOrNull() }
            if (p.size == 3) boardRect = intArrayOf(p[0], p[1], p[2])
        }
        eloIdx = eloSteps.indexOfFirst { it == EngineSettings.elo(this) }.coerceAtLeast(0)
        engine.setElo(EngineSettings.elo(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (started) {
            applyPreferencesToOverlay()
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        started = true
        setupCapture(code, data)
        attachArrowOverlay()
        buildPanel()
        updateTurnButtonColor()
        return START_NOT_STICKY
    }

    private fun applyPreferencesToOverlay() {
        val color = AppSettings.arrowColor(this)
        engine.setElo(EngineSettings.elo(this))
        handler.post {
            arrowView?.setArrowColor(color)
            updateTurnButtonColor()
        }
    }

    private fun attachArrowOverlay() {
        if (arrowView != null) return
        val av = ArrowOverlayView(this).apply {
            setArrowColor(AppSettings.arrowColor(this@CaptureService))
        }
        try {
            wm.addView(av, ArrowOverlayView.createClickThroughParams())
            arrowView = av
        } catch (_: Exception) {
        }
    }

    private fun updateArrow(bestMove: String?) {
        val rect = boardRect
        val whiteBottom = whiteAtBottom
        handler.post {
            arrowView?.updateMove(bestMove, rect, whiteBottom)
        }
    }

    private fun clearArrow() {
        handler.post {
            arrowView?.clearArrow()
        }
    }

    private fun updateTurnButtonColor() {
        val btn = captureButton ?: return
        val blackTurn = tracker.blackToMove
        val bg = GradientDrawable().apply {
            cornerRadius = 18f * resources.displayMetrics.density
            setColor(if (blackTurn) Color.rgb(28, 30, 36) else Color.rgb(245, 247, 250))
            setStroke(
                (2f * resources.displayMetrics.density).toInt(),
                if (blackTurn) Color.rgb(140, 150, 175) else Color.rgb(45, 50, 60)
            )
        }
        btn.background = bg
        btn.setTextColor(if (blackTurn) Color.WHITE else Color.BLACK)
        btn.text = if (blackTurn) "Capture\n(Black)" else "Capture\n(White)"
    }

    private fun startAsForeground() {
        val ch = NotificationChannel("capture", "Chess Reviewer", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val n = Notification.Builder(this, "capture")
            .setContentTitle("Chess Reviewer is running")
            .setContentText("Tap Capture on the floating dock to analyze the board")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun setupCapture(code: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        reader = r
        vdisplay = proj.createVirtualDisplay(
            "chess-capture", screenW, screenH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
    }

    private fun onCaptureTapped() {
        clearArrow()
        if (busy) return
        busy = true
        setStatus("Capturing board…")
        scope.launch {
            try {
                performCaptureAndAnalyze(forceRedetect = false)
            } catch (e: Exception) {
                setStatus("Error: " + e.message)
            } finally {
                busy = false
            }
        }
    }

    private fun onRefreshTapped() {
        clearArrow()
        if (busy) return
        busy = true
        lastLearnTry = 0L
        stablePos = null
        stableKey = null
        setStatus("Refreshing board & position…")
        scope.launch {
            try {
                performCaptureAndAnalyze(forceRedetect = true)
            } catch (e: Exception) {
                setStatus("Refresh error: " + e.message)
            } finally {
                busy = false
            }
        }
    }

    private fun onClearHistoryTapped() {
        clearArrow()
        brain.clear()
        stablePos = null
        stableKey = null
        tracker.reset()
        handler.post { updateTurnButtonColor() }
        setStatus("Match history cleared. Ready for a new game.")
    }

    private fun onToggleTurnTapped() {
        clearArrow()
        tracker.blackToMove = !tracker.blackToMove
        handler.post { updateTurnButtonColor() }
        val pos = stablePos
        if (pos == null) {
            setStatus("Turn set to ${if (tracker.blackToMove) "Black" else "White"}. Tap Capture.")
            return
        }
        if (busy) return
        busy = true
        scope.launch {
            try {
                analyzeCurrentPosition(pos)
            } finally {
                busy = false
            }
        }
    }

    private fun detectBoard(frame: Bitmap): BoardFinder.Found? {
        val w = minOf(screenW, frame.width)
        val h = minOf(screenH, frame.height)
        val all = IntArray(w * h)
        frame.getPixels(all, 0, w, 0, 0, w, h)
        return BoardFinder.find(all, w, h)
    }

    private fun setRect(f: BoardFinder.Found): IntArray {
        val rect = intArrayOf(f.left, f.top, f.size)
        boardRect = rect
        prefs.edit().putString("rect", "${f.left},${f.top},${f.size}").apply()
        return rect
    }

    private fun cropBoard(frame: Bitmap, rect: IntArray): IntArray? {
        val s = rect[2]
        if (s < Vision.B / 2) return null
        if (rect[0] < 0 || rect[1] < 0 || rect[0] + s > frame.width || rect[1] + s > frame.height) return null
        val px = IntArray(s * s)
        frame.getPixels(px, 0, s, rect[0], rect[1], s, s)
        return px
    }

    private fun startLike(p: CharArray): Boolean {
        var n = 0
        for (i in 0 until 64) if (p[i] != '.') n++
        if (n != 32) return false
        for (i in 16 until 48) if (p[i] != '.') return false
        return true
    }

    private fun saveFrame(frame: Bitmap) {
        var src = frame
        var borrowed = false
        if (looksBlocked(src)) {
            val shot = secure.grab(screenW, screenH)
            if (shot != null && !looksBlocked(shot)) {
                src = shot
                borrowed = true
            } else {
                shot?.recycle()
            }
        }
        try {
            val v = ContentValues()
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "chess_debug_" + System.currentTimeMillis() + ".png")
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ChessReviewer")
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
            if (uri == null) {
                setStatus("Couldn't save the picture.")
                return
            }
            val w = minOf(screenW, src.width)
            val h = minOf(screenH, src.height)
            val crop = Bitmap.createBitmap(src, 0, 0, w, h)
            contentResolver.openOutputStream(uri)?.use { out -> crop.compress(Bitmap.CompressFormat.PNG, 100, out) }
            crop.recycle()
            setStatus("Saved a picture of what I see to Pictures/ChessReviewer.")
        } catch (e: Exception) {
            setStatus("Couldn't save the picture: " + e.message)
        } finally {
            if (borrowed) src.recycle()
        }
    }

    private fun looksBlocked(frame: Bitmap): Boolean {
        val w = minOf(screenW, frame.width)
        val h = minOf(screenH, frame.height)
        if (w < 48 || h < 96) return false
        var dark = 0
        var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = frame.getPixel(x, y)
                if (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255) < 12) dark++
                n++
                x += w / 24
            }
            y += h / 48
        }
        return n > 0 && dark * 100 / n >= 85
    }

    private fun takeProjectionFrame(): Bitmap? {
        val img = try { reader?.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        try {
            val plane = img.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * img.width
            val bmp = Bitmap.createBitmap(
                img.width + rowPadding / plane.pixelStride, img.height, Bitmap.Config.ARGB_8888
            )
            bmp.copyPixelsFromBuffer(plane.buffer)
            return bmp
        } catch (_: Exception) {
            return null
        } finally {
            try { img.close() } catch (_: Exception) { }
        }
    }

    private fun grabFreshFrame(): Bitmap? {
        val proj = takeProjectionFrame()
        if (proj != null) {
            if (!looksBlocked(proj)) {
                if (secureMode) {
                    secureMode = false
                    setStatus("Screen capture is working again.")
                }
                lastFrame?.recycle()
                lastFrame = proj
                return proj
            }
            proj.recycle()
            if (secure.mode == SecureCapture.Mode.UNKNOWN) {
                setStatus("This screen blocks capture. Checking root, then Shizuku…")
            }
            val shot = secureShot()
            if (shot != null) {
                secureMode = true
                lastFrame?.recycle()
                lastFrame = shot
                return shot
            }
            secureMode = false
            blockedHint()
            return null
        }
        if (secureMode) {
            val shot = secureShot()
            if (shot != null) {
                lastFrame?.recycle()
                lastFrame = shot
                return shot
            }
        }
        return lastFrame
    }

    private fun secureShot(): Bitmap? {
        val now = SystemClock.uptimeMillis()
        if (now - lastSecureTry < SECURE_POLL_MS) return null
        lastSecureTry = now
        val shot = secure.grab(screenW, screenH)
        if (shot == null || looksBlocked(shot)) {
            shot?.recycle()
            return null
        }
        return shot
    }

    private fun blockedHint() {
        val detail = secure.lastError.take(90)
        setStatus(
            when (secure.mode) {
                SecureCapture.Mode.ROOT ->
                    "This screen blocks capture and even root saw only black."
                SecureCapture.Mode.SHIZUKU ->
                    "This screen blocks capture and even Shizuku saw only black."
                SecureCapture.Mode.NONE ->
                    "This screen blocks screen capture (FLAG_SECURE) and neither root nor Shizuku could read it" +
                        (if (detail.isBlank()) "" else " ($detail)") + "."
                else ->
                    "This screen blocks capture. Checking root, then Shizuku…"
            }
        )
    }

    private fun saveCurrentFrame() {
        clearArrow()
        if (busy) return
        busy = true
        setStatus("Saving a picture…")
        scope.launch {
            try {
                val frame = grabFreshFrame()
                if (frame != null) {
                    saveFrame(frame)
                } else {
                    setStatus("Couldn't grab a screen frame to save.")
                }
            } finally {
                busy = false
            }
        }
    }

    private fun performCaptureAndAnalyze(forceRedetect: Boolean) {
        val frame = grabFreshFrame() ?: return

        var rect = boardRect
        var px: IntArray? = rect?.let { cropBoard(frame, it) }
        val rectValid = rect != null && px != null &&
            BoardFinder.score(px, rect[2], rect[2], 0, 0, rect[2], 4, 0.12f) >= 0.5f

        if (!rectValid || forceRedetect) {
            val found = detectBoard(frame)
            if (found != null) {
                rect = setRect(found)
                px = cropBoard(frame, rect)
            }
        }

        if (rect == null || px == null) {
            setStatus("I can't find a chess board on the screen. Open the game so the whole board is visible, then tap Capture.")
            return
        }

        val small = Vision.downscale(px, rect[2])
        var tpl = templates
        if (tpl == null) {
            val res = Vision.learn(small)
            if (res.templates != null) {
                tpl = res.templates
                templates = tpl
                whiteAtBottom = res.whiteBottom
                prefs.edit()
                    .putString("tpl", tpl.serialize())
                    .putBoolean("whiteBottom", res.whiteBottom)
                    .apply()
            } else {
                setStatus(res.error ?: "Open a game with the pieces in the START position, then tap Capture.")
                return
            }
        }

        var obs = Vision.readPosition(small, tpl, whiteAtBottom)
        val tNow = SystemClock.uptimeMillis()
        if ((obs == null || (Chess.placement(obs) != Chess.START && startLike(obs))) && tNow - lastLearnTry > 1200) {
            lastLearnTry = tNow
            val res = Vision.learn(small)
            if (res.templates != null) {
                tpl = res.templates
                templates = tpl
                whiteAtBottom = res.whiteBottom
                prefs.edit()
                    .putString("tpl", tpl.serialize())
                    .putBoolean("whiteBottom", res.whiteBottom)
                    .apply()
                obs = Vision.readPosition(small, tpl, whiteAtBottom)
            }
        }

        if (obs != null && Chess.placement(obs) != Chess.START && startLike(obs)) {
            val alt = Vision.readPosition(small, tpl, !whiteAtBottom)
            if (alt != null && Chess.placement(alt) == Chess.START) {
                whiteAtBottom = !whiteAtBottom
                prefs.edit().putBoolean("whiteBottom", whiteAtBottom).apply()
                obs = alt
            }
        }

        if (obs == null) {
            setStatus("Can't read the board (" + Vision.lastProblem + "). Tap Refresh or drag this panel off the board.")
            return
        }

        val key = Chess.placement(obs)
        if (key != stableKey) {
            tracker.update(obs, whiteAtBottom)
            stableKey = key
            stablePos = obs
        } else if (stablePos == null) {
            stablePos = obs
        }

        handler.post { updateTurnButtonColor() }
        analyzeCurrentPosition(stablePos ?: obs)
    }

    private fun cycleElo() {
        eloIdx = (eloIdx + 1) % eloSteps.size
        val v = eloSteps[eloIdx]
        Thread { engine.setElo(v) }.start()
        setStatus("Stockfish strength: " + EngineSettings.label(v) + ". Tap Elo again to change it.")
        val pos = stablePos
        if (pos != null && !busy) {
            busy = true
            scope.launch {
                try {
                    analyzeCurrentPosition(pos)
                } finally {
                    busy = false
                }
            }
        }
    }

    private fun analyzeCurrentPosition(pos: CharArray) {
        if (!engine.available()) {
            clearArrow()
            setStatus("Stockfish isn't inside this APK (libstockfish.so missing).")
            return
        }
        setStatus("Thinking…")
        val r = engine.analyze(tracker.fen(pos))
        if (r == null) {
            clearArrow()
            setStatus("The engine didn't answer. Try the Turn button.")
            return
        }

        val evalText = formatEval(r, tracker.blackToMove)
        brain.recordCapture(
            placement = Chess.placement(pos),
            blackToMove = tracker.blackToMove,
            bestMove = r.best,
            evalSummary = evalText
        )

        updateArrow(r.best)
        handler.post { updateTurnButtonColor() }
        setStatus("${describe(r, pos)}\n${brain.latestSummary()}")
    }

    private fun formatEval(r: EngineResult, black: Boolean): String {
        val mate = r.mate
        val cp = r.cp
        return if (mate != null) {
            val m = if (black) -mate else mate
            if (m > 0) "White mates in $m" else "Black mates in ${-m}"
        } else if (cp != null) {
            val v = (if (black) -cp else cp) / 100.0
            String.format(Locale.US, "%+.2f", v)
        } else "?"
    }

    private fun describe(r: EngineResult, pos: CharArray): String {
        val black = tracker.blackToMove
        val side = if (black) "Black" else "White"
        val b = r.best
        if (b.length < 4 || b == "(none)") return "$side to move: no legal moves (game over?)"
        val from = (b[1] - '1') * 8 + (b[0] - 'a')
        val to = (b[3] - '1') * 8 + (b[2] - 'a')
        if (from !in 0..63 || to !in 0..63) return "$side to move\nBest: $b"
        val names = mapOf('p' to "Pawn", 'n' to "Knight", 'b' to "Bishop", 'r' to "Rook", 'q' to "Queen", 'k' to "King")
        val piece = pos[from].lowercaseChar()
        var move =
            if (piece == 'k' && abs(to % 8 - from % 8) == 2) {
                if (to % 8 > from % 8) "Castle kingside" else "Castle queenside"
            } else {
                (names[piece] ?: "Piece") + " " + b.substring(0, 2) + " → " + b.substring(2, 4)
            }
        if (pos[to] != '.') move += " (capture)"
        if (b.length > 4) move += " =" + b[4].uppercaseChar()

        return "$side to move\nBest: $move  ($b)\nEval (White): ${formatEval(r, black)}"
    }

    private fun setStatus(text: String) {
        handler.post { statusView?.text = text }
    }

    private fun overlayParams(w: Int, h: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        return lp
    }

    private fun makeDraggable(v: View, lp: WindowManager.LayoutParams) {
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX
                    sy = e.rawY
                    ox = lp.x
                    oy = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = ox + (e.rawX - sx).toInt()
                    lp.y = oy + (e.rawY - sy).toInt()
                    wm.updateViewLayout(v, lp)
                }
            }
            true
        }
    }

    private fun buildPanel() {
        val d = resources.displayMetrics.density
        val pad = (8 * d).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xE6111111.toInt())
        root.setPadding(pad, pad, pad, pad)

        val status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.textSize = 13.5f
        status.text = "Open your chess game so the whole board is visible, then tap Capture."
        statusView = status
        root.addView(status)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, (6 * d).toInt(), 0, 0)

        val refreshBtn = Button(this).apply {
            text = "Refresh"
            textSize = 10.5f
            isAllCaps = false
            setPadding(2, 0, 2, 0)
            setOnClickListener { onRefreshTapped() }
        }
        row.addView(refreshBtn, LinearLayout.LayoutParams(0, (42 * d).toInt(), 0.9f).apply {
            rightMargin = (4 * d).toInt()
        })

        val capBtn = Button(this).apply {
            textSize = 11.5f
            isAllCaps = false
            setPadding(4, 0, 4, 0)
            setOnClickListener { onCaptureTapped() }
        }
        captureButton = capBtn
        row.addView(capBtn, LinearLayout.LayoutParams(0, (52 * d).toInt(), 1.35f).apply {
            leftMargin = (2 * d).toInt()
            rightMargin = (4 * d).toInt()
        })

        val clearBtn = Button(this).apply {
            text = "Clear"
            textSize = 10.5f
            isAllCaps = false
            setPadding(2, 0, 2, 0)
            setOnClickListener { onClearHistoryTapped() }
        }
        row.addView(clearBtn, LinearLayout.LayoutParams(0, (42 * d).toInt(), 0.85f).apply {
            rightMargin = (4 * d).toInt()
        })

        val stopBtn = Button(this).apply {
            text = "Stop"
            textSize = 10f
            isAllCaps = false
            setPadding(2, 0, 2, 0)
            setOnClickListener { stopSelf() }
        }
        row.addView(stopBtn, LinearLayout.LayoutParams(0, (42 * d).toInt(), 0.72f))

        root.addView(row)

        val subRow = LinearLayout(this)
        subRow.orientation = LinearLayout.HORIZONTAL
        subRow.setPadding(0, (4 * d).toInt(), 0, 0)
        fun addSubButton(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.textSize = 10.5f
            b.isAllCaps = false
            b.setPadding(2, 0, 2, 0)
            b.setOnClickListener { action() }
            subRow.addView(b, LinearLayout.LayoutParams(0, (36 * d).toInt(), 1f).apply {
                rightMargin = (3 * d).toInt()
            })
        }
        addSubButton("Turn") { onToggleTurnTapped() }
        addSubButton("Elo") { cycleElo() }
        addSubButton("Save") { saveCurrentFrame() }
        root.addView(subRow)

        if (EngineSettings.elo(this) != null) {
            setStatus("Stockfish strength: " + EngineSettings.label(EngineSettings.elo(this)))
        }

        val w = (screenW * 0.96f).toInt()
        val lp = overlayParams(w, WindowManager.LayoutParams.WRAP_CONTENT)
        lp.x = (screenW - w) / 2
        lp.y = (screenH - 250 * d).toInt()
        makeDraggable(root, lp)
        wm.addView(root, lp)
        panel = root

        if (templates != null) {
            setStatus("Piece set already learned. Open a game and tap Capture.")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        try { arrowView?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { vdisplay?.release() } catch (_: Exception) { }
        try { projection?.stop() } catch (_: Exception) { }
        try { reader?.close() } catch (_: Exception) { }
        engine.stop()
        lastFrame?.recycle()
        super.onDestroy()
    }
}
