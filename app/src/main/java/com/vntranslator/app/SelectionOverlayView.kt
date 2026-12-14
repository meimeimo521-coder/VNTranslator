package com.vntranslator.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 全屏半透明框选蒙层 View：
 * 允许手指拖动绘制矩形框，松手后将窗口坐标换算为屏幕绝对像素 Rect 回调
 */
class SelectionOverlayView(
    context: Context,
    private val onRegionSelected: (Rect) -> Unit,
    private val onSelectionCancelled: () -> Unit
) : View(context) {

    private val density = context.resources.displayMetrics.density

    private val maskPaint = Paint().apply {
        color = Color.parseColor("#88000000")
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC111827")
        style = Paint.Style.FILL
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * density
        textAlign = Paint.Align.CENTER
    }

    private val sizeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        textSize = 12f * density
        textAlign = Paint.Align.LEFT
    }

    private var startX = 0f
    private var startY = 0f
    private var currentX = 0f
    private var currentY = 0f
    private var isDragging = false

    private val selectionRectF = RectF()
    private val hintBgRectF = RectF()
    private val minSelectionPx = (40f * density).roundToInt()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val viewW = width.toFloat()
        val viewH = height.toFloat()

        if (isDragging && selectionRectF.width() > 4f && selectionRectF.height() > 4f) {
            // 在选区四周绘制半透明暗色蒙层，保持选区内部完全通透以便观察台词
            canvas.drawRect(0f, 0f, viewW, selectionRectF.top, maskPaint)
            canvas.drawRect(0f, selectionRectF.bottom, viewW, viewH, maskPaint)
            canvas.drawRect(0f, selectionRectF.top, selectionRectF.left, selectionRectF.bottom, maskPaint)
            canvas.drawRect(selectionRectF.right, selectionRectF.top, viewW, selectionRectF.bottom, maskPaint)

            // 绘制亮青色选区边框
            canvas.drawRect(selectionRectF, borderPaint)

            // 在选区左上角附近展示实时尺寸
            val dimText = "${selectionRectF.width().roundToInt()} × ${selectionRectF.height().roundToInt()}"
            val textY = if (selectionRectF.top > 28f * density) {
                selectionRectF.top - 8f * density
            } else {
                selectionRectF.top + 18f * density
            }
            canvas.drawText(dimText, selectionRectF.left + 4f * density, textY, sizeTextPaint)
        } else {
            canvas.drawRect(0f, 0f, viewW, viewH, maskPaint)
        }

        // 顶部操作提示条
        val hint = "拖动框选英文台词区域，松手完成（轻点屏幕取消）"
        val hintWidth = hintTextPaint.measureText(hint) + 28f * density
        val hintHeight = 36f * density
        val hintTop = 44f * density
        val hintLeft = (viewW - hintWidth) / 2f
        hintBgRectF.set(hintLeft, hintTop, hintLeft + hintWidth, hintTop + hintHeight)
        canvas.drawRoundRect(hintBgRectF, 18f * density, 18f * density, hintBgPaint)

        val fm = hintTextPaint.fontMetrics
        val baselineY = hintBgRectF.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(hint, hintBgRectF.centerX(), baselineY, hintTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x.coerceIn(0f, width.toFloat())
                startY = event.y.coerceIn(0f, height.toFloat())
                currentX = startX
                currentY = startY
                isDragging = true
                updateRectF()
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                currentX = event.x.coerceIn(0f, width.toFloat())
                currentY = event.y.coerceIn(0f, height.toFloat())
                updateRectF()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isDragging) return false
                currentX = event.x.coerceIn(0f, width.toFloat())
                currentY = event.y.coerceIn(0f, height.toFloat())
                updateRectF()
                isDragging = false

                val boxW = abs(currentX - startX).roundToInt()
                val boxH = abs(currentY - startY).roundToInt()
                if (boxW >= minSelectionPx && boxH >= minSelectionPx) {
                    val locationOnScreen = IntArray(2)
                    getLocationOnScreen(locationOnScreen)
                    val screenRect = Rect(
                        selectionRectF.left.roundToInt() + locationOnScreen[0],
                        selectionRectF.top.roundToInt() + locationOnScreen[1],
                        selectionRectF.right.roundToInt() + locationOnScreen[0],
                        selectionRectF.bottom.roundToInt() + locationOnScreen[1]
                    )
                    onRegionSelected(screenRect)
                } else {
                    onSelectionCancelled()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                onSelectionCancelled()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateRectF() {
        selectionRectF.set(
            min(startX, currentX),
            min(startY, currentY),
            max(startX, currentX),
            max(startY, currentY)
        )
    }
}
