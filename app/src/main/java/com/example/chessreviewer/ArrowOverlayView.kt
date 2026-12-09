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
import android.view.View
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ArrowOverlayView(context: Context) : View(context) {

    private var currentColor: Int = AppSettings.defaultArrowColor()

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(currentColor, 205)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(currentColor, 235)
        style = Paint.Style.FILL
    }

    private val arrowHeadPath = Path()

    private var boardBounds: RectF? = null
    private var uciMove: String? = null
    private var whiteAtBottom: Boolean = true

    fun setArrowColor(color: Int) {
        currentColor = color
        shaftPaint.color = withAlpha(color, 205)
        headPaint.color = withAlpha(color, 235)
        postInvalidate()
    }

    fun updateMove(bestMoveUci: String?, rect: IntArray?, whiteBottom: Boolean) {
        if (
            bestMoveUci == null ||
            bestMoveUci.length < 4 ||
            bestMoveUci == "(none)" ||
            rect == null ||
            rect.size < 3
        ) {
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
        postInvalidate()
    }

    fun clearArrow() {
        uciMove = null
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val rect = boardBounds ?: return
        val move = uciMove ?: return
        if (move.length < 4) return

        val start = squareToScreenCenter(move.substring(0, 2), rect, whiteAtBottom) ?: return
        val end = squareToScreenCenter(move.substring(2, 4), rect, whiteAtBottom) ?: return

        val squareSize = rect.width() / 8f
        shaftPaint.strokeWidth = squareSize * 0.18f
        val headLength = squareSize * 0.42f
        val headWidth = squareSize * 0.38f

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
    }

    private fun squareToScreenCenter(square: String, rect: RectF, whiteBottom: Boolean): PointF? {
        if (square.length < 2) return null
        val fileChar = square[0]
        val rankChar = square[1]
        if (fileChar !in 'a'..'h' || rankChar !in '1'..'8') return null

        val fileIndex = fileChar - 'a'
        val rankIndex = rankChar - '1'

        val col = if (whiteBottom) fileIndex else 7 - fileIndex
        val row = if (whiteBottom) 7 - rankIndex else rankIndex

        val squareSize = rect.width() / 8f
        return PointF(
            rect.left + (col + 0.5f) * squareSize,
            rect.top + (row + 0.5f) * squareSize
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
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
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        }
    }
}
