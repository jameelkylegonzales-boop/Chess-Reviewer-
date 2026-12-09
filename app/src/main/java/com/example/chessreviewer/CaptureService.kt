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

    // reads screens that FLAG_SECURE turns black for the ordinary capture path
    private lateinit var secure: SecureCapture
    private var secureMode = false
    private var lastSecureTry = 0L
    private val SECURE_POLL_MS = 500L

    // settings shared between the UI thread and capture actions
    @Volatile private var boardRect: IntArray? = null   // left, top, size (screen pixels)
    @Volatile private var templates: Templates? = null
    @Volatile private var whiteAtBottom = true
    @Volatile private var busy = false

    // Stockfish strength presets the Elo button cycles through (null = full strength);
    // the low steps sit under UCI_Elo's floor and are played through Skill Level instead
    private val eloSteps = listOf<Int?>(null, 2500, 2000, 1600, 1320, 1100, 900, 700)
    private var eloIdx = 0

    // cached frame and last confirmed board state
    private var lastFrame: Bitmap? = null
    private var stablePos: CharArray? = null
    private var stableKey: String? = null
    private var lastLearnTry = 0L

    // overlay views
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
        // resume the strength the user last picked; the engine applies it on its first start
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

    // ------------------------------------------------------------------ manual tap-to-capture actions

    private fun onCaptureTapped() {
        // Clear old arrow immediately on tap so stale arrows never linger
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

    /** full-resolution pixels of the board area */
    private fun cropBoard(frame: Bitmap, rect: IntArray): IntArray? {
        val s = rect[2]
        if (s < Vision.B / 2) return null
        if (rect[0] < 0 || rect[1] < 0 || rect[0] + s > frame.width || rect[1] + s > frame.height) return null
        val px = IntArray(s * s)
        frame.getPixels(px, 0, s, rect[0], rect[1], s, s)
        return px
    }

    /** 32 pieces, all on ranks 1, 2, 7, 8 */
    private fun startLike(p: CharArray): Boolean {
        var n = 0
        for (i in 0 until 64) if (p[i] != '.') n++
        if (n != 32) return false
        for (i in 16 until 48) if (p[i] != '.') return false
        return true
    }

    /** debug: write what the app sees to Pictures/ChessReviewer so the user can share it */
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
            if (uri == null) { setStatus("Couldn't save the picture."); return }
            val w = minOf(screenW, src.width)
            val h = minOf(screenH, src.height)
            val crop = Bitmap.createBitmap(src, 0, 0, w, h)
            contentResolver.openOutputStream(uri)?.use { out -> crop.compress(Bitmap.CompressFormat.PNG, 100, out) }
            crop.recycle()
            setStatus("Saved a picture of what I see to Pictures/ChessReviewer (open Photos / Gallery). Send it to me.")
        } catch (e: Exception) {
            setStatus("Couldn't save the picture: " + e.message)
        } finally {
            if (borrowed) src.recycle()
        }
    }

    /** secure screens show up as (almost) pure black in a screen capture */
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

    /** whatever MediaProjection last handed us, as a bitmap, or null when nothing arrived */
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
                setStatus("This screen blocks capture. Checking root, then Shizuku, so I can read it anyway…")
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

    /** Root or Shizuku screenshot of the display, throttled to one per SECURE_POLL_MS. */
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
                    "This screen blocks capture and even root saw only black (DRM video does that). Open a screen that allows capture, or type the position into the app."
                SecureCapture.Mode.SHIZUKU ->
                    "This screen blocks capture and even Shizuku saw only black (DRM video does that). Open a screen that allows capture, or type the position into the app."
                SecureCapture.Mode.NONE ->
                    "This screen blocks screen capture (FLAG_SECURE) and neither root nor Shizuku could read it" +
                        (if (detail.isBlank()) "" else " (" + detail + ")") +
                        ". Start Shizuku, grant this app access, and reopen Chess Reviewer so it can reach Shizuku; " +
                        "or type the position into the Chess Reviewer app instead."
                else ->
                    "This screen blocks capture. Looking for root, then Shizuku, so I can read it anyway…"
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

        val small = Vision.down
