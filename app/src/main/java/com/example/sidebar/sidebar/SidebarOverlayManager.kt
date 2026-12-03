package com.example.sidebar.sidebar

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import com.example.sidebar.R
import com.example.sidebar.recording.RecordingController
import com.example.sidebar.recording.ScreenRecordingService
import com.example.sidebar.screenshot.ScreenshotCaptureService
import kotlin.math.roundToInt

class SidebarOverlayManager(
    context: Context,
    private val onScreenshot: () -> Unit
) {
    private val appContext = context.applicationContext

    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlay: SidebarOverlayView? = null
    private var onAttachmentChanged: ((Boolean) -> Unit)? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var outsideTouchView: View? = null
    private var outsideTouchParams: WindowManager.LayoutParams? = null

    private var anchoredLeft = false
    private var callbacksRegistered = false

    private val recordingController = RecordingController(appContext)

    // Shared area selection overlay state
    private var areaView: AreaSelectionOverlayView? = null
    private var areaParams: WindowManager.LayoutParams? = null
    private var areaModeActive = false

    // Shared sketch overlay state
    private var annotationView: AnnotationOverlayView? = null
    private var annotationParams: WindowManager.LayoutParams? = null
    private var penModeActive = false

    private var screenshotPill: View? = null
    private var screenshotAreaButton: ImageView? = null
    private var screenshotPenButton: ImageView? = null
    private var screenshotPenDrawer: View? = null
    private var screenshotReceiverRegistered = false

    private var recordingPill: View? = null
    private var recordingTimer: TextView? = null
    private var recordingPrimaryButton: TextView? = null
    private var recordingSecondaryButton: TextView? = null
    private var recordingAreaButton: ImageView? = null
    private var recordingPenButton: ImageView? = null
    private var recordingPenDrawer: View? = null
    private var recordingReceiverRegistered = false
    private var recordingActive = false
    private var recordingPaused = false
    private var recordingStartedAt = 0L
    private var pausedDuration = 0L

    private val recordingHandler = Handler(Looper.getMainLooper())

    private val recordingTimerRunnable = object : Runnable {
        @Suppress("DEPRECATION")
        override fun run() {
            if (recordingPill == null || !recordingActive) return

            val elapsed = if (recordingPaused) {
                pausedDuration
            } else {
                pausedDuration +
                        (SystemClock.elapsedRealtime() - recordingStartedAt)
            }

            val totalSeconds = elapsed / 1000
            recordingTimer?.text = String.format(
                java.util.Locale.US,
                "%02d:%02d",
                totalSeconds / 60,
                totalSeconds % 60
            )

            recordingHandler.postDelayed(this, 1000)
        }
    }

    fun destroy() {
        val oldOverlay = overlay
        hide()
        oldOverlay?.cleanup()
        recordingHandler.removeCallbacksAndMessages(null)
        unregisterRecordingReceiver()
        onAttachmentChanged = null
    }

    private val screenshotPreferences = appContext.getSharedPreferences(
        "sidebar_preferences",
        Context.MODE_PRIVATE
    )

    private val screenshotSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ScreenshotCaptureService.ACTION_SESSION_READY -> {
                    showScreenshotPill()
                }

                ScreenshotCaptureService.ACTION_SESSION_FAILED -> {
                    removeScreenshotPill()
                }

                ScreenshotCaptureService.ACTION_CAPTURE_FINISHED -> {
                    if (areaModeActive) {
                        areaView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private val recordingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ScreenRecordingService.ACTION_RECORDING_STANDBY -> {
                    showRecordingStandbyPill()
                }

                ScreenRecordingService.ACTION_RECORDING_READY -> {
                    switchRecordingPillToActive()
                }

                ScreenRecordingService.ACTION_RECORDING_PAUSED -> {
                    if (recordingActive && !recordingPaused) {
                        pausedDuration +=
                            SystemClock.elapsedRealtime() - recordingStartedAt
                        recordingPaused = true
                        updateRecordingPauseButton()
                    }
                }

                ScreenRecordingService.ACTION_RECORDING_RESUMED -> {
                    if (recordingActive && recordingPaused) {
                        recordingStartedAt = SystemClock.elapsedRealtime()
                        recordingPaused = false
                        updateRecordingPauseButton()
                    }
                }

                ScreenRecordingService.ACTION_RECORDING_STOPPED,
                ScreenRecordingService.ACTION_RECORDING_FAILED -> {
                    removeRecordingPill()
                }
            }
        }
    }

    private val configurationCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            overlay?.refreshTheme()
            overlay?.post {
                repositionForCurrentScreen()
            }
        }

        @Deprecated("Deprecated in the implemented interface")
        override fun onLowMemory() = Unit
    }

    private fun registerScreenshotReceiver() {
        if (screenshotReceiverRegistered) return

        val filter = IntentFilter().apply {
            addAction(ScreenshotCaptureService.ACTION_SESSION_READY)
            addAction(ScreenshotCaptureService.ACTION_SESSION_FAILED)
            addAction(ScreenshotCaptureService.ACTION_CAPTURE_FINISHED)
        }

        ContextCompat.registerReceiver(
            appContext,
            screenshotSessionReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        screenshotReceiverRegistered = true
    }

    private fun unregisterScreenshotReceiver() {
        if (!screenshotReceiverRegistered) return

        try {
            appContext.unregisterReceiver(screenshotSessionReceiver)
        } catch (exception: Exception) {
            Log.w(TAG, "Unable to unregister screenshot receiver", exception)
        } finally {
            screenshotReceiverRegistered = false
        }
    }

    private fun registerRecordingReceiver() {
        if (recordingReceiverRegistered) return

        val filter = IntentFilter().apply {
            addAction(ScreenRecordingService.ACTION_RECORDING_STANDBY)
            addAction(ScreenRecordingService.ACTION_RECORDING_READY)
            addAction(ScreenRecordingService.ACTION_RECORDING_PAUSED)
            addAction(ScreenRecordingService.ACTION_RECORDING_RESUMED)
            addAction(ScreenRecordingService.ACTION_RECORDING_STOPPED)
            addAction(ScreenRecordingService.ACTION_RECORDING_FAILED)
        }

        ContextCompat.registerReceiver(
            appContext,
            recordingReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        recordingReceiverRegistered = true
    }

    private fun unregisterRecordingReceiver() {
        if (!recordingReceiverRegistered) return

        try {
            appContext.unregisterReceiver(recordingReceiver)
        } catch (exception: Exception) {
            Log.w(TAG, "Unable to unregister recording receiver", exception)
        } finally {
            recordingReceiverRegistered = false
        }
    }

    fun isOverlayAttached(): Boolean {
        return overlay?.isAttachedToWindow == true
    }

    fun clearLaunchableAppsCache() {
        overlay?.clearLaunchableAppsCache()
    }

    fun setOnOverlayAttachmentChanged(
        callback: (Boolean) -> Unit
    ) {
        onAttachmentChanged = callback
        callback(isOverlayAttached())
    }

    fun show() {
        if (overlay?.isAttachedToWindow == true) return

        if (overlay != null) {
            Log.w(TAG, "Sidebar view exists but is detached; recreating it")
            val oldOverlay = overlay
            hide()
            oldOverlay?.cleanup()
        }

        check(Settings.canDrawOverlays(appContext)) {
            "Display over other apps permission is required."
        }

        registerScreenshotReceiver()
        registerRecordingReceiver()

        val outsideView = View(appContext).apply {
            background = Color.TRANSPARENT.toDrawable()
            visibility = View.GONE

            @Suppress("ClickableViewAccessibility")
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    this@SidebarOverlayManager.overlay?.collapse()
                }
                true
            }
        }

        val outsideParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val params = WindowManager.LayoutParams(
            dp(12),
            dp(100),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            anchoredLeft = screenshotPreferences.getBoolean(
                KEY_SIDEBAR_LEFT,
                false
            )

            x = if (anchoredLeft) {
                0
            } else {
                screenWidth() - dp(12)
            }

            y = screenshotPreferences.getInt(
                KEY_SIDEBAR_Y,
                (screenHeight() - dp(100)) / 2
            )
        }

        val sidebarView = SidebarOverlayView(
            context = appContext,

            onExpandChanged = { expanded ->
                params.width = dp(if (expanded) 220 else 12)
                params.height = dp(if (expanded) 360 else 100)

                params.x = if (anchoredLeft) {
                    0
                } else {
                    screenWidth() - params.width
                }

                outsideView.visibility =
                    if (expanded) View.VISIBLE else View.GONE

                clampPosition(params, expanded)
                updateOverlayLayout()
            },

            onDragBy = { deltaX, deltaY ->
                params.x = (params.x + deltaX.roundToInt()).coerceIn(
                    0,
                    (screenWidth() - params.width).coerceAtLeast(0)
                )

                params.y = (params.y + deltaY.roundToInt()).coerceIn(
                    0,
                    (screenHeight() - params.height).coerceAtLeast(0)
                )

                updateOverlayLayout()
            },

            onDragFinished = { rawX ->
                anchoredLeft = rawX < screenWidth() / 2f
                params.width = dp(12)

                params.x = if (anchoredLeft) {
                    0
                } else {
                    screenWidth() - params.width
                }

                clampPosition(params, false)

                screenshotPreferences.edit {
                    putBoolean(KEY_SIDEBAR_LEFT, anchoredLeft)
                        .putInt(KEY_SIDEBAR_Y, params.y)
                }

                updateOverlayLayout()
            },

            onDragModeChanged = { active ->
                if (overlay?.isExpanded != true) {
                    params.width = dp(if (active) 20 else 12)

                    params.x = if (anchoredLeft) {
                        0
                    } else {
                        screenWidth() - params.width
                    }

                    updateOverlayLayout()
                }
            },

            onSwipeInward = { dx ->
                val inward = if (anchoredLeft) dx > 0 else dx < 0
                if (inward) overlay?.changeExpanded(true)
            },

            onScreenshot = {
                onScreenshot()
            },

            onRecord = { audioMode ->
                recordingController.start(audioMode)
            }
        )

        overlay = sidebarView
        layoutParams = params
        outsideTouchView = outsideView
        outsideTouchParams = outsideParams

        sidebarView.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    onAttachmentChanged?.invoke(true)
                }

                override fun onViewDetachedFromWindow(view: View) {
                    onAttachmentChanged?.invoke(false)
                }
            }
        )

        try {
            windowManager.addView(outsideView, outsideParams)
            windowManager.addView(sidebarView, params)

            appContext.registerComponentCallbacks(configurationCallbacks)
            callbacksRegistered = true
        } catch (exception: Exception) {
            try {
                if (sidebarView.isAttachedToWindow) {
                    windowManager.removeView(sidebarView)
                }

                if (outsideView.isAttachedToWindow) {
                    windowManager.removeView(outsideView)
                }
            } finally {
                overlay = null
                layoutParams = null
                outsideTouchView = null
                outsideTouchParams = null
                unregisterScreenshotReceiver()
                unregisterRecordingReceiver()
            }

            throw exception
        }
    }

    private fun repositionForCurrentScreen() {
        val sidebarView = overlay ?: return
        val params = layoutParams ?: return
        val outsideView = outsideTouchView ?: return
        val outsideParams = outsideTouchParams ?: return

        if (outsideView.isAttachedToWindow) {
            windowManager.updateViewLayout(outsideView, outsideParams)
        }

        areaView?.let { selectionView ->
            areaParams?.let { selectionParams ->
                if (selectionView.isAttachedToWindow) {
                    if (selectionView.activeRecordingMode) {
                        selectionParams.x = selectionParams.x.coerceIn(
                            0,
                            (screenWidth() - selectionParams.width).coerceAtLeast(0)
                        )
                        selectionParams.y = selectionParams.y.coerceIn(
                            0,
                            (screenHeight() - selectionParams.height).coerceAtLeast(0)
                        )
                        recordingController.updateCropPosition(selectionParams.x, selectionParams.y)
                    }
                    windowManager.updateViewLayout(selectionView, selectionParams)
                }
            }
        }

        annotationView?.let { canvasView ->
            annotationParams?.let { canvasParams ->
                if (canvasView.isAttachedToWindow) {
                    windowManager.updateViewLayout(canvasView, canvasParams)
                }
            }
        }

        params.width = dp(if (sidebarView.isExpanded) 220 else 12)
        params.height = dp(if (sidebarView.isExpanded) 360 else 100)

        params.x = if (anchoredLeft) {
            0
        } else {
            screenWidth() - params.width
        }

        clampPosition(params, sidebarView.isExpanded)
        updateOverlayLayout()

        clampPillPosition(screenshotPill)
        clampPillPosition(recordingPill)
    }

    private fun clampPillPosition(pill: View?) {
        val view = pill ?: return
        if (!view.isAttachedToWindow) return

        val pillParams = view.layoutParams as? WindowManager.LayoutParams ?: return
        val pillWidth = view.width.takeIf { it > 0 } ?: pillParams.width.coerceAtLeast(0)
        val pillHeight = view.height.takeIf { it > 0 } ?: pillParams.height.coerceAtLeast(0)

        pillParams.x = pillParams.x.coerceIn(
            0,
            (screenWidth() - pillWidth).coerceAtLeast(0)
        )
        pillParams.y = pillParams.y.coerceIn(
            0,
            (screenHeight() - pillHeight).coerceAtLeast(0)
        )

        runCatching {
            windowManager.updateViewLayout(view, pillParams)
        }
    }

    private fun clampPosition(
        params: WindowManager.LayoutParams,
        expanded: Boolean
    ) {
        params.x = params.x.coerceIn(
            0,
            (screenWidth() - params.width).coerceAtLeast(0)
        )

        val targetHeight = dp(if (expanded) 360 else 100)

        params.y = params.y.coerceIn(
            0,
            (screenHeight() - targetHeight).coerceAtLeast(0)
        )
    }

    private fun updateOverlayLayout() {
        val sidebarView = overlay ?: return
        val params = layoutParams ?: return

        if (sidebarView.isAttachedToWindow) {
            windowManager.updateViewLayout(sidebarView, params)
        }
    }

    // --- Shared Area Selection Overlay Helpers ---

    private fun getCurrentAreaRect(): Rect? {
        val view = areaView ?: return null
        val params = areaParams ?: return null
        return view.getSelectionRectFromWindow(params)
    }

    private fun setAreaModeEnabled(enabled: Boolean) {
        if (enabled) {
            if (!Settings.canDrawOverlays(appContext)) return

            if (areaView == null) {
                val sw = screenWidth()
                val sh = screenHeight()
                val minBox = dp(80)
                val initialW = (sw * 0.65f).roundToInt().coerceAtLeast(minBox)
                val initialH = (sh * 0.35f).roundToInt().coerceAtLeast(minBox)
                val initialX = ((sw - initialW) / 2).coerceAtLeast(0)
                val initialY = ((sh - initialH) / 2).coerceAtLeast(0)

                val view = AreaSelectionOverlayView(appContext).apply {
                    activeRecordingMode = false
                    onWindowAdjust = { mode, dx, dy ->
                        adjustStandbyAreaWindow(mode, dx, dy)
                    }
                    onWindowPanBy = { dx, dy ->
                        panActiveAreaWindow(dx, dy)
                    }
                }

                val params = WindowManager.LayoutParams(
                    initialW,
                    initialH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = initialX
                    y = initialY
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }

                try {
                    windowManager.addView(view, params)
                    areaView = view
                    areaParams = params

                    // Keep annotation canvas and control pills above the crop overlay in Z-order
                    bringOverlayToFront(annotationView, annotationParams)
                    bringOverlayToFront(screenshotPill)
                    bringOverlayToFront(recordingPill)
                } catch (exception: Exception) {
                    Log.e(TAG, "Unable to attach area selection overlay", exception)
                    return
                }
            } else {
                setAreaOverlayStandbyMode()
                areaView?.visibility = View.VISIBLE
            }
            areaModeActive = true
        } else {
            areaModeActive = false
            removeAreaOverlay()
        }

        updateAreaUiState()
    }

    private fun adjustStandbyAreaWindow(
        mode: AreaSelectionOverlayView.DragMode,
        dx: Int,
        dy: Int
    ) {
        val view = areaView ?: return
        val params = areaParams ?: return
        if (view.activeRecordingMode || !view.isAttachedToWindow) return

        val sw = screenWidth()
        val sh = screenHeight()
        val minBox = dp(80)

        var left = params.x
        var top = params.y
        var right = params.x + params.width
        var bottom = params.y + params.height

        when (mode) {
            AreaSelectionOverlayView.DragMode.MOVE -> {
                val w = params.width
                val h = params.height
                left = (left + dx).coerceIn(0, (sw - w).coerceAtLeast(0))
                top = (top + dy).coerceIn(0, (sh - h).coerceAtLeast(0))
                right = left + w
                bottom = top + h
            }

            AreaSelectionOverlayView.DragMode.TOP_LEFT -> {
                left = (left + dx).coerceIn(0, right - minBox)
                top = (top + dy).coerceIn(0, bottom - minBox)
            }

            AreaSelectionOverlayView.DragMode.TOP_RIGHT -> {
                right = (right + dx).coerceIn(left + minBox, sw)
                top = (top + dy).coerceIn(0, bottom - minBox)
            }

            AreaSelectionOverlayView.DragMode.BOTTOM_LEFT -> {
                left = (left + dx).coerceIn(0, right - minBox)
                bottom = (bottom + dy).coerceIn(top + minBox, sh)
            }

            AreaSelectionOverlayView.DragMode.BOTTOM_RIGHT -> {
                right = (right + dx).coerceIn(left + minBox, sw)
                bottom = (bottom + dy).coerceIn(top + minBox, sh)
            }

            AreaSelectionOverlayView.DragMode.NONE -> return
        }

        params.x = left
        params.y = top
        params.width = (right - left).coerceAtLeast(minBox)
        params.height = (bottom - top).coerceAtLeast(minBox)

        runCatching {
            windowManager.updateViewLayout(view, params)
        }
    }

    private fun setAreaOverlayActiveRecordingMode() {
        val view = areaView ?: return
        val params = areaParams ?: return
        if (!areaModeActive) return

        val evenW = ((params.width / 2) * 2).coerceAtLeast(64)
        val evenH = ((params.height / 2) * 2).coerceAtLeast(64)
        val clampedLeft = params.x.coerceIn(0, (screenWidth() - evenW).coerceAtLeast(0))
        val clampedTop = params.y.coerceIn(0, (screenHeight() - evenH).coerceAtLeast(0))

        view.activeRecordingMode = true
        params.x = clampedLeft
        params.y = clampedTop
        params.width = evenW
        params.height = evenH

        if (view.isAttachedToWindow) {
            runCatching {
                windowManager.updateViewLayout(view, params)
            }
        }
    }

    private fun setAreaOverlayStandbyMode() {
        val view = areaView ?: return
        val params = areaParams ?: return

        if (view.activeRecordingMode) {
            view.activeRecordingMode = false
            if (view.isAttachedToWindow) {
                runCatching {
                    windowManager.updateViewLayout(view, params)
                }
            }
        }
    }

    private fun panActiveAreaWindow(dx: Int, dy: Int) {
        val view = areaView ?: return
        val params = areaParams ?: return
        if (!view.activeRecordingMode || !view.isAttachedToWindow) return

        val maxLeft = (screenWidth() - params.width).coerceAtLeast(0)
        val maxTop = (screenHeight() - params.height).coerceAtLeast(0)

        params.x = (params.x + dx).coerceIn(0, maxLeft)
        params.y = (params.y + dy).coerceIn(0, maxTop)

        runCatching {
            windowManager.updateViewLayout(view, params)
        }

        recordingController.updateCropPosition(params.x, params.y)
    }

    private fun bringOverlayToFront(
        view: View?,
        explicitParams: WindowManager.LayoutParams? = null
    ) {
        val target = view ?: return
        if (!target.isAttachedToWindow) return
        val params = explicitParams
            ?: (target.layoutParams as? WindowManager.LayoutParams)
            ?: return

        runCatching {
            windowManager.removeView(target)
            windowManager.addView(target, params)
        }
    }

    private fun updateAreaUiState() {
        val activeBg = GradientDrawable().apply {
            setColor(Color.rgb(68, 68, 72))
            cornerRadius = dp(20).toFloat()
        }

        screenshotAreaButton?.background = if (areaModeActive) activeBg else null
        recordingAreaButton?.background = if (areaModeActive) activeBg else null
    }

    private fun removeAreaOverlay() {
        areaModeActive = false
        areaView?.let { view ->
            try {
                if (view.isAttachedToWindow) {
                    windowManager.removeView(view)
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Unable to remove area overlay", exception)
            }
        }
        areaView = null
        areaParams = null
        updateAreaUiState()
    }

    private fun removeAreaOverlayIfUnused() {
        if (screenshotPill != null || recordingPill != null) return
        removeAreaOverlay()
    }

    private fun createAreaButton(onToggle: () -> Unit): ImageView {
        return ImageView(appContext).apply {
            setImageResource(R.drawable.ic_area_crop)
            setColorFilter(Color.WHITE)
            contentDescription = "Toggle area capture"
            isClickable = true
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onToggle() }
        }
    }

    // --- Shared Sketch / Annotation Overlay Helpers ---

    private fun ensureAnnotationOverlayAttached() {
        if (annotationView != null) return
        if (!Settings.canDrawOverlays(appContext)) return

        val view = AnnotationOverlayView(appContext).apply {
            drawingEnabled = false
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        try {
            windowManager.addView(view, params)
            annotationView = view
            annotationParams = params
            penModeActive = false
        } catch (exception: Exception) {
            Log.e(TAG, "Unable to attach annotation overlay", exception)
        }
    }

    private fun setPenModeEnabled(enabled: Boolean) {
        if (enabled) {
            ensureAnnotationOverlayAttached()
        }

        penModeActive = enabled
        annotationView?.drawingEnabled = enabled

        val view = annotationView
        val params = annotationParams
        if (view != null && params != null && view.isAttachedToWindow) {
            params.flags = if (enabled) {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }

            runCatching {
                windowManager.updateViewLayout(view, params)
            }
        }

        updatePenUiState()
    }

    private fun updatePenUiState() {
        val activeBg = GradientDrawable().apply {
            setColor(Color.rgb(68, 68, 72))
            cornerRadius = dp(20).toFloat()
        }

        screenshotPenButton?.background = if (penModeActive) activeBg else null
        screenshotPenDrawer?.visibility = if (penModeActive) View.VISIBLE else View.GONE

        recordingPenButton?.background = if (penModeActive) activeBg else null
        recordingPenDrawer?.visibility = if (penModeActive) View.VISIBLE else View.GONE

        screenshotPill?.post { clampPillPosition(screenshotPill) }
        recordingPill?.post { clampPillPosition(recordingPill) }
    }

    private fun removeAnnotationOverlayIfUnused() {
        if (screenshotPill != null || recordingPill != null) return

        penModeActive = false
        annotationView?.let { view ->
            view.clear()
            try {
                if (view.isAttachedToWindow) {
                    windowManager.removeView(view)
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Unable to remove annotation overlay", exception)
            }
        }
        annotationView = null
        annotationParams = null
    }

    private fun createPenButton(onToggle: () -> Unit): ImageView {
        return ImageView(appContext).apply {
            setImageResource(R.drawable.ic_pen_edit)
            setColorFilter(Color.WHITE)
            contentDescription = "Toggle sketch pen"
            isClickable = true
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onToggle() }
        }
    }

    private fun createPenDrawer(leftMarginPx: Int): LinearLayout {
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 30, 30))
                cornerRadii = floatArrayOf(
                    0f, 0f,
                    0f, 0f,
                    dp(22).toFloat(), dp(22).toFloat(),
                    dp(22).toFloat(), dp(22).toFloat()
                )
            }

            val undoButton = TextView(appContext).apply {
                text = "↶"
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                contentDescription = "Undo stroke"
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    annotationView?.undo()
                }
            }

            val clearButton = TextView(appContext).apply {
                text = "✕"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(255, 110, 110))
                contentDescription = "Clear all strokes"
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    annotationView?.clear()
                }
            }

            addView(undoButton, LinearLayout.LayoutParams(dp(40), dp(42)))
            addView(clearButton, LinearLayout.LayoutParams(dp(40), dp(42)))
        }.also { drawer ->
            drawer.layoutParams = LinearLayout.LayoutParams(
                dp(48),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = leftMarginPx
            }
        }
    }

    private class DragHandleView(context: Context) : LinearLayout(context) {
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private fun createDragHandle(
        pill: View,
        params: WindowManager.LayoutParams
    ): View {
        val handle = DragHandleView(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            contentDescription = "Drag to move pill"

            repeat(3) {
                val row = LinearLayout(appContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }

                repeat(2) {
                    val dot = View(appContext).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.LTGRAY)
                        }
                    }

                    row.addView(
                        dot,
                        LinearLayout.LayoutParams(dp(3), dp(3)).apply {
                            setMargins(dp(2), dp(2), dp(2), dp(2))
                        }
                    )
                }

                addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (
                        kotlin.math.abs(event.rawX - downX) > dp(6) ||
                        kotlin.math.abs(event.rawY - downY) > dp(6)
                    ) {
                        moved = true
                    }

                    val pillWidth = pill.width.takeIf { it > 0 } ?: params.width.coerceAtLeast(0)
                    val pillHeight = pill.height.takeIf { it > 0 } ?: params.height.coerceAtLeast(0)

                    params.x = (
                            startX + (event.rawX - downX).roundToInt()
                            ).coerceIn(
                            0,
                            (screenWidth() - pillWidth).coerceAtLeast(0)
                        )

                    params.y = (
                            startY + (event.rawY - downY).roundToInt()
                            ).coerceIn(
                            0,
                            (screenHeight() - pillHeight).coerceAtLeast(0)
                        )

                    try {
                        if (pill.isAttachedToWindow) {
                            windowManager.updateViewLayout(pill, params)
                        }
                    } catch (exception: Exception) {
                        Log.e(TAG, "Unable to move pill", exception)
                    }

                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        handle.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> true

                else -> false
            }
        }

        return handle
    }

    // --- Screenshot T-Shaped Pill ---

    private fun showScreenshotPill() {
        if (screenshotPill != null) return
        if (!Settings.canDrawOverlays(appContext)) return

        ensureAnnotationOverlayAttached()

        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val topBar = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))

            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 30, 30))
                cornerRadius = dp(28).toFloat()
            }
        }

        val cameraButton = ImageView(appContext).apply {
            setImageResource(R.drawable.ic_screenshot)
            setColorFilter(Color.WHITE)
            contentDescription = "Take screenshot"
            isClickable = true
            isFocusable = true
            setPadding(dp(10), dp(10), dp(10), dp(10))

            setOnClickListener {
                val delay = screenshotPreferences.getInt(
                    "screenshot_delay_seconds",
                    0
                )

                val crop = if (areaModeActive) getCurrentAreaRect() else null

                val intent = Intent(
                    appContext,
                    ScreenshotCaptureService::class.java
                ).apply {
                    action = ScreenshotCaptureService.ACTION_CAPTURE
                    putExtra(
                        ScreenshotCaptureService.EXTRA_DELAY_SECONDS,
                        delay
                    )
                    if (crop != null) {
                        putExtra(ScreenshotCaptureService.EXTRA_CROP_LEFT, crop.left)
                        putExtra(ScreenshotCaptureService.EXTRA_CROP_TOP, crop.top)
                        putExtra(ScreenshotCaptureService.EXTRA_CROP_RIGHT, crop.right)
                        putExtra(ScreenshotCaptureService.EXTRA_CROP_BOTTOM, crop.bottom)
                    }
                }

                if (crop != null) {
                    areaView?.visibility = View.INVISIBLE
                    recordingHandler.postDelayed({
                        try {
                            appContext.startService(intent)
                        } catch (exception: Exception) {
                            areaView?.visibility = View.VISIBLE
                            Log.e(TAG, "Unable to request area screenshot", exception)
                        }
                    }, 60L)
                } else {
                    try {
                        appContext.startService(intent)
                    } catch (exception: Exception) {
                        Log.e(TAG, "Unable to request screenshot", exception)
                    }
                }
            }
        }

        topBar.addView(
            cameraButton,
            LinearLayout.LayoutParams(dp(48), dp(48))
        )

        val areaButton = createAreaButton {
            setAreaModeEnabled(!areaModeActive)
        }
        screenshotAreaButton = areaButton

        topBar.addView(
            areaButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val penButton = createPenButton {
            setPenModeEnabled(!penModeActive)
        }
        screenshotPenButton = penButton

        topBar.addView(
            penButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val closeButton = TextView(appContext).apply {
            text = "×"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Close screenshot mode"
            isClickable = true
            isFocusable = true

            setOnClickListener {
                closeScreenshotPill()
            }
        }

        topBar.addView(
            closeButton,
            LinearLayout.LayoutParams(dp(40), dp(48))
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth() - dp(236)) / 2).coerceAtLeast(0)
            y = dp(100)
        }

        topBar.addView(
            createDragHandle(root, params),
            LinearLayout.LayoutParams(dp(32), dp(48))
        )

        root.addView(
            topBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(60)
            )
        )

        val drawer = createPenDrawer(leftMarginPx = dp(100))
        screenshotPenDrawer = drawer
        root.addView(drawer)

        try {
            windowManager.addView(root, params)
            screenshotPill = root
            updateAreaUiState()
            updatePenUiState()
        } catch (exception: Exception) {
            screenshotAreaButton = null
            screenshotPenButton = null
            screenshotPenDrawer = null
            Log.e(TAG, "Unable to show screenshot pill", exception)
        }
    }

    private fun removeScreenshotPill() {
        screenshotPill?.let { pill ->
            try {
                if (pill.isAttachedToWindow) {
                    windowManager.removeView(pill)
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Unable to remove screenshot pill", exception)
            }
        }

        screenshotPill = null
        screenshotAreaButton = null
        screenshotPenButton = null
        screenshotPenDrawer = null
        removeAreaOverlayIfUnused()
        removeAnnotationOverlayIfUnused()
    }

    private fun closeScreenshotPill() {
        removeScreenshotPill()

        try {
            appContext.startService(
                Intent(
                    appContext,
                    ScreenshotCaptureService::class.java
                ).apply {
                    action = ScreenshotCaptureService.ACTION_STOP_SESSION
                }
            )
        } catch (exception: Exception) {
            Log.e(TAG, "Unable to stop screenshot session", exception)
        }
    }

    // --- Recording T-Shaped Pill ---

    private fun showRecordingStandbyPill() {
        if (!Settings.canDrawOverlays(appContext)) return

        recordingHandler.removeCallbacks(recordingTimerRunnable)
        recordingActive = false
        recordingPaused = false
        pausedDuration = 0L
        recordingStartedAt = 0L
        setAreaOverlayStandbyMode()

        if (recordingPill != null) {
            recordingTimer?.text = appContext.getString(R.string.recording_timer_initial)

            recordingPrimaryButton?.apply {
                text = "●"
                textSize = 20f
                setTextColor(Color.rgb(255, 82, 82))
                contentDescription = "Start recording"
            }

            recordingSecondaryButton?.apply {
                text = "×"
                textSize = 24f
                contentDescription = "Close screen recorder"
            }

            recordingAreaButton?.isEnabled = true
            recordingAreaButton?.alpha = 1f
            return
        }

        ensureAnnotationOverlayAttached()

        val root = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val topBar = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))

            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 30, 30))
                cornerRadius = dp(28).toFloat()
            }
        }

        val timer = TextView(appContext).apply {
            text = appContext.getString(R.string.recording_timer_initial)
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        recordingTimer = timer

        topBar.addView(
            timer,
            LinearLayout.LayoutParams(dp(64), dp(48))
        )

        val primaryButton = TextView(appContext).apply {
            text = "●"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 82, 82))
            contentDescription = "Start recording"
            isClickable = true
            isFocusable = true

            setOnClickListener {
                if (!recordingActive) {
                    val cropRect = if (areaModeActive) {
                        getCurrentAreaRect()
                    } else {
                        null
                    }
                    recordingController.beginRecording(cropRect)
                } else if (recordingPaused) {
                    recordingController.resume()
                } else {
                    recordingController.pause()
                }
            }
        }

        recordingPrimaryButton = primaryButton

        topBar.addView(
            primaryButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val areaButton = createAreaButton {
            if (!recordingActive) {
                setAreaModeEnabled(!areaModeActive)
            }
        }
        recordingAreaButton = areaButton

        topBar.addView(
            areaButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val penButton = createPenButton {
            setPenModeEnabled(!penModeActive)
        }
        recordingPenButton = penButton

        topBar.addView(
            penButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val secondaryButton = TextView(appContext).apply {
            text = "×"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Close screen recorder"
            isClickable = true
            isFocusable = true

            setOnClickListener {
                if (!recordingActive) {
                    recordingController.cancel()
                } else {
                    recordingController.stop()
                }
            }
        }

        recordingSecondaryButton = secondaryButton

        topBar.addView(
            secondaryButton,
            LinearLayout.LayoutParams(dp(44), dp(48))
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth() - dp(296)) / 2).coerceAtLeast(0)
            y = dp(100)
        }

        topBar.addView(
            createDragHandle(root, params),
            LinearLayout.LayoutParams(dp(32), dp(48))
        )

        root.addView(
            topBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(60)
            )
        )

        val drawer = createPenDrawer(leftMarginPx = dp(158))
        recordingPenDrawer = drawer
        root.addView(drawer)

        try {
            windowManager.addView(root, params)
            recordingPill = root
            updateAreaUiState()
            updatePenUiState()
        } catch (exception: Exception) {
            recordingPill = null
            recordingTimer = null
            recordingPrimaryButton = null
            recordingSecondaryButton = null
            recordingAreaButton = null
            recordingPenButton = null
            recordingPenDrawer = null
            Log.e(TAG, "Unable to show recording standby pill", exception)
        }
    }

    private fun switchRecordingPillToActive() {
        if (recordingPill == null) {
            showRecordingStandbyPill()
        }

        recordingActive = true
        recordingPaused = false
        pausedDuration = 0L
        recordingStartedAt = SystemClock.elapsedRealtime()

        // Shrink area window to exact crop bounds so outside touches work normally
        setAreaOverlayActiveRecordingMode()
        recordingAreaButton?.isEnabled = false
        recordingAreaButton?.alpha = 0.45f

        recordingPrimaryButton?.apply {
            text = "Ⅱ"
            textSize = 20f
            setTextColor(Color.WHITE)
            contentDescription = "Pause recording"
        }

        recordingSecondaryButton?.apply {
            text = "■"
            textSize = 20f
            contentDescription = "Stop recording"
        }

        recordingHandler.removeCallbacks(recordingTimerRunnable)
        recordingHandler.post(recordingTimerRunnable)
    }

    private fun updateRecordingPauseButton() {
        if (!recordingActive) return

        recordingPrimaryButton?.apply {
            text = if (recordingPaused) "▶" else "Ⅱ"
            contentDescription = if (recordingPaused) {
                "Resume recording"
            } else {
                "Pause recording"
            }
        }
    }

    private fun removeRecordingPill() {
        recordingHandler.removeCallbacks(recordingTimerRunnable)

        recordingPill?.let { pill ->
            try {
                if (pill.isAttachedToWindow) {
                    windowManager.removeView(pill)
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Unable to remove recording pill", exception)
            }
        }

        recordingPill = null
        recordingTimer = null
        recordingPrimaryButton = null
        recordingSecondaryButton = null
        recordingAreaButton = null
        recordingPenButton = null
        recordingPenDrawer = null
        recordingActive = false
        recordingPaused = false
        recordingStartedAt = 0L
        pausedDuration = 0L
        removeAreaOverlayIfUnused()
        removeAnnotationOverlayIfUnused()
    }

    fun hide() {
        closeScreenshotPill()
        removeRecordingPill()
        unregisterScreenshotReceiver()

        try {
            if (callbacksRegistered) {
                appContext.unregisterComponentCallbacks(configurationCallbacks)
                callbacksRegistered = false
            }

            outsideTouchView?.let {
                if (it.isAttachedToWindow) {
                    windowManager.removeView(it)
                }
            }

            overlay?.let {
                if (it.isAttachedToWindow) {
                    windowManager.removeView(it)
                }
            }
        } finally {
            overlay = null
            layoutParams = null
            outsideTouchView = null
            outsideTouchParams = null
        }
    }

    private fun screenWidth(): Int =
        windowManager.currentWindowMetrics.bounds.width()

    private fun screenHeight(): Int =
        windowManager.currentWindowMetrics.bounds.height()

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TAG = "SidebarOverlayManager"
        const val KEY_SIDEBAR_Y = "sidebar_position_y"
        const val KEY_SIDEBAR_LEFT = "sidebar_anchored_left"
    }
}