package com.example.sidebar.recording

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScreenRecordingService : Service() {

    companion object {
        const val ACTION_PREPARE = "com.example.sidebar.RECORD_PREPARE"
        const val ACTION_BEGIN_RECORDING = "com.example.sidebar.RECORD_BEGIN"
        const val ACTION_UPDATE_CROP = "com.example.sidebar.RECORD_UPDATE_CROP"
        const val ACTION_PAUSE = "com.example.sidebar.RECORD_PAUSE"
        const val ACTION_RESUME = "com.example.sidebar.RECORD_RESUME"
        const val ACTION_STOP = "com.example.sidebar.RECORD_STOP"
        const val ACTION_CANCEL = "com.example.sidebar.RECORD_CANCEL"

        const val ACTION_RECORDING_STANDBY = "com.example.sidebar.RECORDING_STANDBY"
        const val ACTION_RECORDING_READY = "com.example.sidebar.RECORDING_READY"
        const val ACTION_RECORDING_PAUSED = "com.example.sidebar.RECORDING_PAUSED"
        const val ACTION_RECORDING_RESUMED = "com.example.sidebar.RECORDING_RESUMED"
        const val ACTION_RECORDING_STOPPED = "com.example.sidebar.RECORDING_STOPPED"
        const val ACTION_RECORDING_FAILED = "com.example.sidebar.RECORDING_FAILED"

        const val EXTRA_AUDIO_MODE = "audio_mode"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        const val EXTRA_CROP_LEFT = "crop_left"
        const val EXTRA_CROP_TOP = "crop_top"
        const val EXTRA_CROP_RIGHT = "crop_right"
        const val EXTRA_CROP_BOTTOM = "crop_bottom"

        private const val TAG = "ScreenRecording"
        private const val CHANNEL_ID = "sidebar_recording"
        private const val NOTIFICATION_ID = 2002
        private const val PREFS_NAME = "sidebar_preferences"
        private const val KEY_RECORDING_FOLDER_URI = "recording_folder_uri"
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var cropImageReader: ImageReader? = null
    private var cropWorkerThread: HandlerThread? = null
    private var cropWorkerHandler: Handler? = null
    private var reusableScreenBitmap: Bitmap? = null

    private var outputUri: Uri? = null
    private var outputIsMediaStore = false
    private var isRecording = false
    private var isPaused = false
    private var isFinishing = false
    private var cleanupComplete = false
    private var preparationInProgress = false
    private var audioMode = RecordingAudioMode.NONE

    private val cropFrameActive = AtomicBoolean(false)
    private val liveCropLeft = AtomicInteger(0)
    private val liveCropTop = AtomicInteger(0)
    private var screenWidthPx = 0
    private var screenHeightPx = 0
    private var lockedCropWidth = 0
    private var lockedCropHeight = 0

    private val recordingExecutor: ExecutorService =
        Executors.newSingleThreadExecutor()

    private val mainHandler = Handler(Looper.getMainLooper())

    private data class PreparedRecording(
        val recorder: MediaRecorder,
        val descriptor: ParcelFileDescriptor,
        val outputUri: Uri,
        val outputIsMediaStore: Boolean,
        val videoWidth: Int,
        val videoHeight: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val density: Int,
        val initialCropRect: Rect?
    )

    private fun broadcastRecordingState(action: String) {
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        when (intent?.action) {
            ACTION_PREPARE -> prepareSession(intent)
            ACTION_BEGIN_RECORDING -> beginRecording(intent)
            ACTION_UPDATE_CROP -> updateCropPosition(intent)
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopCurrentClip()
            ACTION_CANCEL -> closeSession()
        }

        return START_NOT_STICKY
    }

    private fun updateCropPosition(intent: Intent) {
        if (!cropFrameActive.get() || screenWidthPx <= 0 || screenHeightPx <= 0) return

        val left = intent.getIntExtra(EXTRA_CROP_LEFT, liveCropLeft.get())
        val top = intent.getIntExtra(EXTRA_CROP_TOP, liveCropTop.get())

        val maxLeft = (screenWidthPx - lockedCropWidth).coerceAtLeast(0)
        val maxTop = (screenHeightPx - lockedCropHeight).coerceAtLeast(0)

        liveCropLeft.set(left.coerceIn(0, maxLeft))
        liveCropTop.set(top.coerceIn(0, maxTop))
    }

    private fun prepareSession(intent: Intent) {
        if (
            projection != null ||
            preparationInProgress ||
            isFinishing ||
            cleanupComplete
        ) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)

        val resultData: Intent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    EXTRA_RESULT_DATA,
                    Intent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            broadcastRecordingState(ACTION_RECORDING_FAILED)
            stopSelf()
            return
        }

        audioMode = runCatching {
            RecordingAudioMode.valueOf(
                intent.getStringExtra(EXTRA_AUDIO_MODE)
                    ?: RecordingAudioMode.NONE.name
            )
        }.getOrDefault(RecordingAudioMode.NONE)

        try {
            startForegroundCompat()

            val manager =
                getSystemService(MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager

            projection = manager.getMediaProjection(
                resultCode,
                resultData
            ) ?: error("Screen capture permission was not granted")

            projection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        closeSession()
                    }
                },
                mainHandler
            )

            broadcastRecordingState(ACTION_RECORDING_STANDBY)
        } catch (exception: Exception) {
            Log.e(TAG, "Failed to prepare recording session", exception)
            broadcastRecordingState(ACTION_RECORDING_FAILED)
            closeSession()
        }
    }

    private fun beginRecording(intent: Intent) {
        val activeProjection = projection ?: return
        if (
            isRecording ||
            preparationInProgress ||
            isFinishing ||
            cleanupComplete
        ) return

        try {
            val windowManager =
                getSystemService(WINDOW_SERVICE) as WindowManager

            val bounds = windowManager.currentWindowMetrics.bounds
            val fullWidth = (bounds.width() / 2) * 2
            val fullHeight = (bounds.height() / 2) * 2

            require(fullWidth > 0 && fullHeight > 0) {
                "Invalid screen dimensions"
            }

            val cropLeft = intent.getIntExtra(EXTRA_CROP_LEFT, -1)
            val cropTop = intent.getIntExtra(EXTRA_CROP_TOP, -1)
            val cropRight = intent.getIntExtra(EXTRA_CROP_RIGHT, -1)
            val cropBottom = intent.getIntExtra(EXTRA_CROP_BOTTOM, -1)

            val validCropRect: Rect? = if (
                cropLeft >= 0 && cropTop >= 0 &&
                cropRight > cropLeft && cropBottom > cropTop
            ) {
                val safeLeft = cropLeft.coerceIn(0, (fullWidth - 64).coerceAtLeast(0))
                val safeTop = cropTop.coerceIn(0, (fullHeight - 64).coerceAtLeast(0))
                val rawW = (cropRight - safeLeft).coerceIn(64.coerceAtMost(fullWidth), fullWidth - safeLeft)
                val rawH = (cropBottom - safeTop).coerceIn(64.coerceAtMost(fullHeight), fullHeight - safeTop)
                val evenW = ((rawW / 2) * 2).coerceAtLeast(2)
                val evenH = ((rawH / 2) * 2).coerceAtLeast(2)
                Rect(safeLeft, safeTop, safeLeft + evenW, safeTop + evenH)
            } else {
                null
            }

            val targetWidth = validCropRect?.width() ?: fullWidth
            val targetHeight = validCropRect?.height() ?: fullHeight
            val density = resources.configuration.densityDpi

            preparationInProgress = true

            recordingExecutor.execute {
                val result = runCatching {
                    prepareRecorder(
                        videoWidth = targetWidth,
                        videoHeight = targetHeight,
                        screenWidth = fullWidth,
                        screenHeight = fullHeight,
                        density = density,
                        initialCropRect = validCropRect
                    )
                }

                mainHandler.post {
                    preparationInProgress = false

                    val prepared = result.getOrNull()

                    if (prepared == null) {
                        result.exceptionOrNull()?.let {
                            Log.e(TAG, "Failed to prepare recorder", it)
                        }

                        broadcastRecordingState(ACTION_RECORDING_FAILED)
                        isFinishing = true
                        completeCloseSession()
                        return@post
                    }

                    if (isFinishing || projection == null) {
                        discardPreparedRecording(prepared)
                        completeCloseSession()
                        return@post
                    }

                    recorder = prepared.recorder
                    outputUri = prepared.outputUri
                    outputIsMediaStore = prepared.outputIsMediaStore

                    try {
                        val crop = prepared.initialCropRect
                        if (crop != null) {
                            startCroppedCapturePipeline(activeProjection, prepared, crop)
                        } else {
                            cropFrameActive.set(false)
                            virtualDisplay = activeProjection.createVirtualDisplay(
                                "SidebarRecording",
                                prepared.videoWidth,
                                prepared.videoHeight,
                                prepared.density,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                prepared.recorder.surface,
                                null,
                                null
                            ) ?: error("Could not create virtual display")
                        }

                        prepared.recorder.start()
                        isRecording = true

                        broadcastRecordingState(ACTION_RECORDING_READY)
                    } catch (exception: Exception) {
                        Log.e(
                            TAG,
                            "Failed to start recording",
                            exception
                        )

                        releaseCropPipeline()

                        outputUri?.let {
                            runCatching {
                                contentResolver.delete(it, null, null)
                            }
                        }

                        outputUri = null
                        outputIsMediaStore = false

                        broadcastRecordingState(ACTION_RECORDING_FAILED)
                        closeSession()
                    } finally {
                        runCatching {
                            prepared.descriptor.close()
                        }
                    }
                }
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Failed to begin recording", exception)
            broadcastRecordingState(ACTION_RECORDING_FAILED)
            closeSession()
        }
    }

    private fun startCroppedCapturePipeline(
        activeProjection: MediaProjection,
        prepared: PreparedRecording,
        crop: Rect
    ) {
        releaseCropPipeline()

        screenWidthPx = prepared.screenWidth
        screenHeightPx = prepared.screenHeight
        lockedCropWidth = prepared.videoWidth
        lockedCropHeight = prepared.videoHeight
        liveCropLeft.set(crop.left)
        liveCropTop.set(crop.top)
        cropFrameActive.set(true)

        val thread = HandlerThread("SidebarAreaRecord").also { it.start() }
        val handler = Handler(thread.looper)
        cropWorkerThread = thread
        cropWorkerHandler = handler

        val reader = ImageReader.newInstance(
            prepared.screenWidth,
            prepared.screenHeight,
            PixelFormat.RGBA_8888,
            2
        )
        cropImageReader = reader

        val targetSurface = prepared.recorder.surface
        val srcRect = Rect()
        val dstRect = Rect(0, 0, prepared.videoWidth, prepared.videoHeight)

        reader.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener

            try {
                if (!cropFrameActive.get() || !isRecording || isPaused) {
                    return@setOnImageAvailableListener
                }

                val plane = image.planes[0]
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * prepared.screenWidth
                val bufferWidth = prepared.screenWidth + rowPadding / pixelStride

                var screenBmp = reusableScreenBitmap
                if (
                    screenBmp == null ||
                    screenBmp.isRecycled ||
                    screenBmp.width != bufferWidth ||
                    screenBmp.height != prepared.screenHeight
                ) {
                    screenBmp?.recycle()
                    screenBmp = createBitmap(
                        bufferWidth,
                        prepared.screenHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    reusableScreenBitmap = screenBmp
                }

                plane.buffer.rewind()
                screenBmp.copyPixelsFromBuffer(plane.buffer)

                val left = liveCropLeft.get()
                val top = liveCropTop.get()
                srcRect.set(
                    left,
                    top,
                    left + prepared.videoWidth,
                    top + prepared.videoHeight
                )

                val canvas = targetSurface.lockCanvas(null)
                try {
                    canvas.drawBitmap(screenBmp, srcRect, dstRect, null)
                } finally {
                    targetSurface.unlockCanvasAndPost(canvas)
                }
            } catch (exception: Exception) {
                if (cropFrameActive.get()) {
                    Log.w(TAG, "Dropped cropped video frame", exception)
                }
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = activeProjection.createVirtualDisplay(
            "SidebarAreaRecording",
            prepared.screenWidth,
            prepared.screenHeight,
            prepared.density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        ) ?: error("Could not create virtual display for area recording")
    }

    private fun releaseCropPipeline() {
        cropFrameActive.set(false)

        try {
            cropImageReader?.setOnImageAvailableListener(null, null)
            cropImageReader?.close()
        } catch (_: Exception) {
        }
        cropImageReader = null

        cropWorkerThread?.quitSafely()
        cropWorkerThread = null
        cropWorkerHandler = null

        reusableScreenBitmap?.let {
            if (!it.isRecycled) {
                it.recycle()
            }
        }
        reusableScreenBitmap = null
    }

    private fun prepareRecorder(
        videoWidth: Int,
        videoHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        density: Int,
        initialCropRect: Rect?
    ): PreparedRecording {
        val timestamp = SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            Locale.US
        ).format(Date())

        val fileName = "Sidebar_$timestamp.mp4"

        val customFolderUri = getSharedPreferences(
            PREFS_NAME,
            MODE_PRIVATE
        ).getString(KEY_RECORDING_FOLDER_URI, null)

        var createdUri: Uri? = null
        var isMediaStore = false
        var descriptor: ParcelFileDescriptor? = null
        var createdRecorder: MediaRecorder? = null

        try {
            var usedCustomFolder = false

            if (customFolderUri != null) {
                runCatching {
                    val treeUri = customFolderUri.toUri()
                    val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri)
                    )
                    createdUri = DocumentsContract.createDocument(
                        contentResolver,
                        parentDocumentUri,
                        "video/mp4",
                        fileName
                    ) ?: error("Could not create video in selected folder")

                    descriptor = contentResolver.openFileDescriptor(createdUri!!, "w")
                        ?: error("Could not open video in selected folder")

                    usedCustomFolder = true
                }.onFailure {
                    Log.w(TAG, "Custom recording folder unavailable; falling back to default", it)
                    createdUri?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
                    createdUri = null
                    descriptor = null
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit {
                            remove(KEY_RECORDING_FOLDER_URI)
                        }
                }
            }

            if (!usedCustomFolder) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Pictures/Sidebar")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }

                createdUri = contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: error("Could not create output video")

                isMediaStore = true

                descriptor = contentResolver.openFileDescriptor(createdUri, "w")
                    ?: error("Could not open output video")
            }

            val outputDescriptor = descriptor!!
            val finalOutputUri = createdUri!!

            val configuredRecorder =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }

            createdRecorder = configuredRecorder

            if (audioMode == RecordingAudioMode.MICROPHONE) {
                configuredRecorder.setAudioSource(
                    MediaRecorder.AudioSource.MIC
                )
            }

            configuredRecorder.setVideoSource(
                MediaRecorder.VideoSource.SURFACE
            )

            configuredRecorder.setOutputFormat(
                MediaRecorder.OutputFormat.MPEG_4
            )

            configuredRecorder.setOutputFile(
                outputDescriptor.fileDescriptor
            )

            configuredRecorder.setVideoEncoder(
                MediaRecorder.VideoEncoder.H264
            )

            configuredRecorder.setVideoSize(videoWidth, videoHeight)
            configuredRecorder.setVideoFrameRate(30)
            configuredRecorder.setVideoEncodingBitRate(8_000_000)

            if (audioMode == RecordingAudioMode.MICROPHONE) {
                configuredRecorder.setAudioEncoder(
                    MediaRecorder.AudioEncoder.AAC
                )

                configuredRecorder.setAudioEncodingBitRate(128_000)
                configuredRecorder.setAudioSamplingRate(44_100)
            }

            configuredRecorder.prepare()

            return PreparedRecording(
                recorder = configuredRecorder,
                descriptor = outputDescriptor,
                outputUri = finalOutputUri,
                outputIsMediaStore = isMediaStore,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                density = density,
                initialCropRect = initialCropRect
            )
        } catch (exception: Exception) {
            createdRecorder?.let {
                runCatching { it.reset() }
                runCatching { it.release() }
            }

            descriptor?.let {
                runCatching { it.close() }
            }

            createdUri?.let {
                runCatching {
                    contentResolver.delete(it, null, null)
                }
            }

            throw exception
        }
    }

    private fun discardPreparedRecording(
        prepared: PreparedRecording
    ) {
        runCatching { prepared.recorder.reset() }
        runCatching { prepared.recorder.release() }
        runCatching { prepared.descriptor.close() }

        runCatching {
            contentResolver.delete(
                prepared.outputUri,
                null,
                null
            )
        }
    }

    private fun pauseRecording() {
        if (isRecording && !isPaused && !isFinishing) {
            try {
                recorder?.pause()
                isPaused = true

                broadcastRecordingState(ACTION_RECORDING_PAUSED)
            } catch (exception: Exception) {
                Log.e(TAG, "Pause failed", exception)
            }
        }
    }

    private fun resumeRecording() {
        if (isRecording && isPaused && !isFinishing) {
            try {
                recorder?.resume()
                isPaused = false

                broadcastRecordingState(ACTION_RECORDING_RESUMED)
            } catch (exception: Exception) {
                Log.e(TAG, "Resume failed", exception)
            }
        }
    }

    private fun stopCurrentClip() {
        if (!isRecording || isFinishing || cleanupComplete) return

        releaseCropPipeline()

        try {
            recorder?.stop()
        } catch (exception: Exception) {
            Log.e(TAG, "Could not finalize recording", exception)

            outputUri?.let {
                runCatching {
                    contentResolver.delete(it, null, null)
                }
            }

            outputUri = null
        } finally {
            isRecording = false
            isPaused = false

            runCatching {
                virtualDisplay?.release()
            }
            virtualDisplay = null

            runCatching {
                recorder?.release()
            }
            recorder = null

            finalizeSavedOutput()

            if (projection != null && !isFinishing && !cleanupComplete) {
                broadcastRecordingState(ACTION_RECORDING_STANDBY)
            } else {
                closeSession()
            }
        }
    }

    private fun finalizeSavedOutput() {
        outputUri?.let { uri ->
            if (outputIsMediaStore) {
                val values = ContentValues().apply {
                    put(
                        MediaStore.Video.Media.IS_PENDING,
                        0
                    )
                }

                runCatching {
                    contentResolver.update(
                        uri,
                        values,
                        null,
                        null
                    )
                }.onFailure {
                    Log.e(
                        TAG,
                        "Could not finalize saved video",
                        it
                    )
                }
            }
        }

        outputUri = null
        outputIsMediaStore = false
    }

    private fun closeSession() {
        if (isFinishing || cleanupComplete) return

        isFinishing = true

        if (preparationInProgress) {
            runCatching {
                projection?.stop()
            }
            return
        }

        completeCloseSession()
    }

    private fun completeCloseSession() {
        if (cleanupComplete) return
        cleanupComplete = true

        releaseCropPipeline()

        try {
            if (isRecording) {
                recorder?.stop()
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Could not finalize recording", exception)

            outputUri?.let {
                runCatching {
                    contentResolver.delete(it, null, null)
                }
            }

            outputUri = null
        } finally {
            isRecording = false
            isPaused = false

            runCatching {
                virtualDisplay?.release()
            }
            virtualDisplay = null

            runCatching {
                recorder?.release()
            }
            recorder = null

            val activeProjection = projection
            projection = null

            runCatching {
                activeProjection?.stop()
            }

            finalizeSavedOutput()

            stopForeground(STOP_FOREGROUND_REMOVE)

            broadcastRecordingState(ACTION_RECORDING_STOPPED)
            stopSelf()
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()

        var type =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

        if (audioMode == RecordingAudioMode.MICROPHONE) {
            type = type or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        startForeground(
            NOTIFICATION_ID,
            notification,
            type
        )
    }

    private fun buildNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sidebar screen recorder")
            .setContentText("Screen recording is active")
            .setSmallIcon(
                android.R.drawable.presence_video_online
            )
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sidebar screen recording",
            NotificationManager.IMPORTANCE_LOW
        )

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    override fun onDestroy() {
        closeSession()
        recordingExecutor.shutdown()
        super.onDestroy()
    }
}