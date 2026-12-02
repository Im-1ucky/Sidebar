package com.example.sidebar.sidebar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.roundToInt

class AreaSelectionOverlayView(context: Context) : View(context) {

    private enum class DragMode {
        NONE,
        MOVE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT
    }

    private val density = resources.displayMetrics.density
    private val minBoxSizePx = 80f * density
    private val handleTouchRadiusPx = 28f * density
    private val handleVisualLengthPx = 18f * density

    private val selectionRect = RectF()
    private var initialized = false
    private var dragMode = DragMode.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f

    var activeRecordingMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onSelectionChanged: ((Rect) -> Unit)? = null
    var onWindowPanBy: ((dx: Int, dy: Int) -> Unit)? = null

    private val scrimPaint = Paint().apply {
        color = Color.argb(115, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val activeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(59, 130, 246)
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(59, 130, 246)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 4f * density
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        if (activeRecordingMode) {
            // In active recording mode, the window itself is sized to the crop area.
            return
        }

        if (!initialized) {
            val boxW = (w * 0.65f).coerceAtLeast(minBoxSizePx)
            val boxH = (h * 0.35f).coerceAtLeast(minBoxSizePx)
            val left = (w - boxW) / 2f
            val top = (h - boxH) / 2f
            selectionRect.set(left, top, left + boxW, top + boxH)
            initialized = true
        } else {
            clampSelectionToBounds(w.toFloat(), h.toFloat())
        }
        notifySelectionChanged()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (activeRecordingMode) {
            val inset = activeBorderPaint.strokeWidth / 2f
            canvas.drawRect(
                inset,
                inset,
                width.toFloat() - inset,
                height.toFloat() - inset,
                activeBorderPaint
            )
            return
        }

        if (!initialized) return

        val saveCount = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        canvas.drawRect(selectionRect, clearPaint)
        canvas.restoreToCount(saveCount)

        canvas.drawRect(selectionRect, borderPaint)
        drawCornerHandles(canvas)
    }

    private fun drawCornerHandles(canvas: Canvas) {
        val l = selectionRect.left
        val t = selectionRect.top
        val r = selectionRect.right
        val b = selectionRect.bottom
        val len = handleVisualLengthPx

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
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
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
                    performClick()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> return true
            }
            return false
        }

        if (!initialized) return false

        val x = event.x
        val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = detectDragMode(x, y)
                if (dragMode == DragMode.NONE) return false
                lastTouchX = x
                lastTouchY = y
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                lastTouchX = x
                lastTouchY = y

                applyDrag(dx, dy)
                invalidate()
                notifySelectionChanged()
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
        if (hypot(x - selectionRect.left, y - selectionRect.top) <= handleTouchRadiusPx) {
            return DragMode.TOP_LEFT
        }
        if (hypot(x - selectionRect.right, y - selectionRect.top) <= handleTouchRadiusPx) {
            return DragMode.TOP_RIGHT
        }
        if (hypot(x - selectionRect.left, y - selectionRect.bottom) <= handleTouchRadiusPx) {
            return DragMode.BOTTOM_LEFT
        }
        if (hypot(x - selectionRect.right, y - selectionRect.bottom) <= handleTouchRadiusPx) {
            return DragMode.BOTTOM_RIGHT
        }
        if (selectionRect.contains(x, y)) {
            return DragMode.MOVE
        }
        return DragMode.NONE
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val maxW = width.toFloat()
        val maxH = height.toFloat()

        when (dragMode) {
            DragMode.MOVE -> {
                val boxW = selectionRect.width()
                val boxH = selectionRect.height()
                val newLeft = (selectionRect.left + dx).coerceIn(0f, (maxW - boxW).coerceAtLeast(0f))
                val newTop = (selectionRect.top + dy).coerceIn(0f, (maxH - boxH).coerceAtLeast(0f))
                selectionRect.set(newLeft, newTop, newLeft + boxW, newTop + boxH)
            }

            DragMode.TOP_LEFT -> {
                selectionRect.left = (selectionRect.left + dx)
                    .coerceIn(0f, selectionRect.right - minBoxSizePx)
                selectionRect.top = (selectionRect.top + dy)
                    .coerceIn(0f, selectionRect.bottom - minBoxSizePx)
            }

            DragMode.TOP_RIGHT -> {
                selectionRect.right = (selectionRect.right + dx)
                    .coerceIn(selectionRect.left + minBoxSizePx, maxW)
                selectionRect.top = (selectionRect.top + dy)
                    .coerceIn(0f, selectionRect.bottom - minBoxSizePx)
            }

            DragMode.BOTTOM_LEFT -> {
                selectionRect.left = (selectionRect.left + dx)
                    .coerceIn(0f, selectionRect.right - minBoxSizePx)
                selectionRect.bottom = (selectionRect.bottom + dy)
                    .coerceIn(selectionRect.top + minBoxSizePx, maxH)
            }

            DragMode.BOTTOM_RIGHT -> {
                selectionRect.right = (selectionRect.right + dx)
                    .coerceIn(selectionRect.left + minBoxSizePx, maxW)
                selectionRect.bottom = (selectionRect.bottom + dy)
                    .coerceIn(selectionRect.top + minBoxSizePx, maxH)
            }

            DragMode.NONE -> Unit
        }
    }

    private fun clampSelectionToBounds(maxW: Float, maxH: Float) {
        val boxW = selectionRect.width().coerceIn(minBoxSizePx.coerceAtMost(maxW), maxW)
        val boxH = selectionRect.height().coerceIn(minBoxSizePx.coerceAtMost(maxH), maxH)
        val newLeft = selectionRect.left.coerceIn(0f, (maxW - boxW).coerceAtLeast(0f))
        val newTop = selectionRect.top.coerceIn(0f, (maxH - boxH).coerceAtLeast(0f))
        selectionRect.set(newLeft, newTop, newLeft + boxW, newTop + boxH)
    }

    fun setSelectionBounds(rect: Rect) {
        selectionRect.set(rect)
        initialized = true
        invalidate()
    }

    fun getSelectionRect(): Rect {
        return Rect(
            selectionRect.left.roundToInt(),
            selectionRect.top.roundToInt(),
            selectionRect.right.roundToInt(),
            selectionRect.bottom.roundToInt()
        )
    }

    private fun notifySelectionChanged() {
        onSelectionChanged?.invoke(getSelectionRect())
    }
}