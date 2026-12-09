package com.example.chessreviewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ArrowOverlayView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 46, 204, 113)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 46, 204, 113)
        style = Paint.Style.FILL
    }

    private val arrowHeadPath = Path()

    @Volatile private var surfaceReady = false
    @Volatile private var boardBounds: RectF? = null
    @Volatile private var uciMove: String? = null
    @Volatile private var whiteAtBottom: Boolean = true

    init {
        setZOrderMediaOverlay(true)
        setSecure(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this)
    }

    fun updateMove(bestMoveUci: String?, rect: IntArray?, whiteBottom: Boolean) {
        if (bestMoveUci == null || bestMoveUci.length < 4 || bestMoveUci == "(none)" || rect == null || rect.size < 3) {
            clearArrow()
            return
        }
        val left = rect[0].toFloat()
        val top = rect[1].toFloat()
        val size = rect[2].toFloat()
        if (size <= 0f) {
            clearArrow()
            return
        }
        boardBounds = RectF(left, top, left + size, top + size)
        uciMove = bestMoveUci.trim().lowercase()
        whiteAtBottom = whiteBottom
        renderArrow()
    }

    fun clearArrow() {
        uciMove = null
        renderArrow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        holder.setFormat(PixelFormat.TRANSLUCENT)
        surfaceReady = true
        renderArrow()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = width > 0 && height > 0
        renderArrow()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
    }

    private fun renderArrow() {
        if (!surfaceReady) return
        val canvas: Canvas = try {
            holder.lockCanvas() ?: return
        } catch (_: Exception) {
            return
        }

        try {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)

            val rect = boardBounds ?: return
            val move = uciMove ?: return
            if (move.length < 4) return

            val start = squareToScreenCenter(move.substring(0, 2), rect, whiteAtBottom) ?: return
            val end = squareToScreenCenter(move.substring(2, 4), rect, whiteAtBottom) ?: return

            val squareSize = rect.width() / 8f
            val strokeWidth = squareSize * 0.18f
            val headLength = squareSize * 0.42f
            val headWidth = squareSize * 0.38f

            shaftPaint.strokeWidth = strokeWidth

            val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
            val shaftEndX = (end.x - (headLength * 0.75f) * cos(angle)).toFloat()
            val shaftEndY = (end.y - (headLength * 0.75f) * sin(angle)).toFloat()

            canvas.drawLine(start.x, start.y, shaftEndX, shaftEndY, shaftPaint)

            val leftWingX = (end.x - headLength * cos(angle) + (headWidth / 2f) * sin(angle)).toFloat()
            val leftWingY = (end.y - headLength * sin(angle) - (headWidth / 2f) * cos(angle)).toFloat()

            val rightWingX = (end.x - headLength * cos(angle) - (headWidth / 2f) * sin(angle)).toFloat()
            val rightWingY = (end.y - headLength * sin(angle) + (headWidth / 2f) * cos(angle)).toFloat()

            arrowHeadPath.reset()
            arrowHeadPath.moveTo(end.x, end.y)
            arrowHeadPath.lineTo(leftWingX, leftWingY)
            arrowHeadPath.lineTo(rightWingX, rightWingY)
            arrowHeadPath.close()

            canvas.drawPath(arrowHeadPath, headPaint)
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
            }
        }
    }

    private fun squareToScreenCenter(square: String, rect: RectF, whiteBottom: Boolean): PointF? {
        if (square.length < 2) return null
        val fileChar = square[0]
        val rankChar = square[1]
        if (fileChar !in 'a'..'h' || rankChar !in '1'..'8') return null

        val fileIndex = fileChar - 'a' // 0..7 ('a'..'h')
        val rankIndex = rankChar - '1' // 0..7 ('1'..'8')

        val col = if (whiteBottom) fileIndex else 7 - fileIndex
        val row = if (whiteBottom) 7 - rankIndex else rankIndex

        val squareSize = rect.width() / 8f
        val centerX = rect.left + (col + 0.5f) * squareSize
        val centerY = rect.top + (row + 0.5f) * squareSize

        return PointF(centerX, centerY)
    }

    companion object {
        fun createClickThroughParams(): WindowManager.LayoutParams {
            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            return WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        }
    }
}
