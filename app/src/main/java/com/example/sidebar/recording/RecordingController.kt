package com.example.sidebar.recording

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.util.Log

class RecordingController(context: Context) {

    private val appContext = context.applicationContext

    fun start(audioMode: RecordingAudioMode) {
        val intent = Intent(
            appContext,
            RecordingConsentActivity::class.java
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(
                ScreenRecordingService.EXTRA_AUDIO_MODE,
                audioMode.name
            )
        }

        appContext.startActivity(intent)
    }

    fun beginRecording(cropRect: Rect? = null) {
        sendServiceAction(ScreenRecordingService.ACTION_BEGIN_RECORDING) {
            if (cropRect != null) {
                putExtra(ScreenRecordingService.EXTRA_CROP_LEFT, cropRect.left)
                putExtra(ScreenRecordingService.EXTRA_CROP_TOP, cropRect.top)
                putExtra(ScreenRecordingService.EXTRA_CROP_RIGHT, cropRect.right)
                putExtra(ScreenRecordingService.EXTRA_CROP_BOTTOM, cropRect.bottom)
            }
        }
    }

    fun updateCropPosition(left: Int, top: Int) {
        sendServiceAction(ScreenRecordingService.ACTION_UPDATE_CROP) {
            putExtra(ScreenRecordingService.EXTRA_CROP_LEFT, left)
            putExtra(ScreenRecordingService.EXTRA_CROP_TOP, top)
        }
    }

    fun pause() {
        sendServiceAction(ScreenRecordingService.ACTION_PAUSE)
    }

    fun resume() {
        sendServiceAction(ScreenRecordingService.ACTION_RESUME)
    }

    fun stop() {
        sendServiceAction(ScreenRecordingService.ACTION_STOP)
    }

    fun cancel() {
        sendServiceAction(ScreenRecordingService.ACTION_CANCEL)
    }

    private fun sendServiceAction(
        action: String,
        configure: (Intent.() -> Unit)? = null
    ) {
        try {
            val intent = Intent(
                appContext,
                ScreenRecordingService::class.java
            ).apply {
                this.action = action
                configure?.invoke(this)
            }

            appContext.startService(intent)
        } catch (exception: Exception) {
            Log.e(TAG, "Recording service action failed: $action", exception)
        }
    }

    private companion object {
        const val TAG = "RecordingController"
    }
}