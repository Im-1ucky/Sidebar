package com.example.sidebar.sidebar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.roundToInt

class AreaSelectionOverlayView(context: Context) : View(context) {

    enum class DragMode {
        NONE,
        MOVE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT
    }

    private val density = resources.displayMetrics.density
    private val handleTouchRadiusPx = 28f * density
    private val handleVisualLengthPx = 18f * density
    private val recordingBorderSlopPx = 16f * density

    private var dragMode = DragMode.NONE
    private var recordingPanActive = false
    private var lastRawX = 0f
    private var lastRawY = 0f

    var activeRecordingMode: Boolean = false
        set(value) {
            field = value
            dragMode = DragMode.NONE
            recordingPanActive = false
            invalidate()
        }

    /** Called in standby mode when dragging/resizing the frame window in screen coordinates. */
    var onWindowAdjust: ((mode: DragMode, dx: Int, dy: Int) -> Unit)? = null

    /** Called in active recording mode when panning the frame window by its border. */
    var onWindowPanBy: ((dx: Int, dy: Int) -> Unit)? = null

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val activeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 4f * density
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val paint = if (activeRecordingMode) activeBorderPaint else borderPaint
        val inset = paint.strokeWidth / 2f
        val r = width.toFloat() - inset
        val b = height.toFloat() - inset

        canvas.drawRect(inset, inset, r, b, paint)

        if (!activeRecordingMode) {
            drawCornerHandles(canvas, inset, inset, r, b)
        }
    }

    private fun drawCornerHandles(
        canvas: Canvas,
        l: Float,
        t: Float,
        r: Float,
        b: Float
    ) {
        val len = handleVisualLengthPx.coerceAtMost((width.coerceAtMost(height)) / 3f)

        canvas.drawLine(l, t + len, l, t, handlePaint)
        canvas.drawLine(l, t, l + len, t, handlePaint)

        canvas.drawLine(r - len, t, r, t, handlePaint)
        canvas.drawLine(r, t, r, t + len, handlePaint)

        canvas.drawLine(l, b - len, l, b, handlePaint)
        canvas.drawLine(l, b, l + len, b, handlePaint)

        canvas.drawLine(r - len, b, r, b, handlePaint)
        canvas.drawLine(r, b - len, r, b, handlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (activeRecordingMode) {
            val x = event.x
            val y = event.y
            val nearBorder = x <= recordingBorderSlopPx ||
                    x >= width - recordingBorderSlopPx ||
                    y <= recordingBorderSlopPx ||
                    y >= height - recordingBorderSlopPx

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!nearBorder) {
                        recordingPanActive = false
                        return false
                    }
                    recordingPanActive = true
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!recordingPanActive) return false
                    val dx = (event.rawX - lastRawX).roundToInt()
                    val dy = (event.rawY - lastRawY).roundToInt()
                    if (dx != 0 || dy != 0) {
                        lastRawX += dx
                        lastRawY += dy
                        onWindowPanBy?.invoke(dx, dy)
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    val wasPanning = recordingPanActive
                    recordingPanActive = false
                    if (wasPanning) performClick()
                    return wasPanning
                }

                MotionEvent.ACTION_CANCEL -> {
                    val wasPanning = recordingPanActive
                    recordingPanActive = false
                    return wasPanning
                }
            }
            return false
        }

        // Standby / screenshot mode: window matches the selection box itself
        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = detectDragMode(x, y)
                if (dragMode == DragMode.NONE) return false
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                val dx = (event.rawX - lastRawX).roundToInt()
                val dy = (event.rawY - lastRawY).roundToInt()
                if (dx != 0 || dy != 0) {
                    lastRawX += dx
                    lastRawY += dy
                    onWindowAdjust?.invoke(dragMode, dx, dy)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                dragMode = DragMode.NONE
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                return true
            }
        }

        return false
    }

    private fun detectDragMode(x: Float, y: Float): DragMode {
        val w = width.toFloat()
        val h = height.toFloat()
        if (hypot(x, y) <= handleTouchRadiusPx) return DragMode.TOP_LEFT
        if (hypot(x - w, y) <= handleTouchRadiusPx) return DragMode.TOP_RIGHT
        if (hypot(x, y - h) <= handleTouchRadiusPx) return DragMode.BOTTOM_LEFT
        if (hypot(x - w, y - h) <= handleTouchRadiusPx) return DragMode.BOTTOM_RIGHT
        if (x in 0f..w && y in 0f..h) return DragMode.MOVE
        return DragMode.NONE
    }

    fun getSelectionRectFromWindow(params: android.view.WindowManager.LayoutParams): Rect {
        return Rect(
            params.x,
            params.y,
            params.x + params.width,
            params.y + params.height
        )
    }
}