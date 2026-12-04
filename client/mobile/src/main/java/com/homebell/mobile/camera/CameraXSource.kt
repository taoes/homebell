package com.homebell.mobile.camera

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.Executors

/**
 * CameraXSource — mobile camera capture via Jetpack CameraX.
 *
 * SKELETON: This is a minimal placeholder — WebRTC integration in Step 9+.
 * See KDoc for intended architecture and pitfalls.
 */
class CameraXSource(private val context: Context) {

    private val tag = "CameraXSource"
    private val executor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: androidx.camera.core.Camera? = null

    fun attachPreview(previewView: PreviewView) {
        ProcessCameraProvider.getInstance(context).also { future ->
            future.addListener({
                try {
                    val provider = future.get()
                    cameraProvider = provider

                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }

                    val selector = CameraSelector.DEFAULT_BACK_CAMERA

                    provider.unbindAll()
                    camera = provider.bindToLifecycle(
                        ProcessLifecycleOwner.get(),
                        selector,
                        preview
                    )

                    Log.i(tag, "CameraX attached successfully")
                } catch (e: Exception) {
                    Log.w(tag, "CameraX attach failed: ${e.message}")
                }
            }, ContextCompat.getMainExecutor(context))
        }
    }

    fun release() {
        try {
            cameraProvider?.unbindAll()
            cameraProvider = null
            camera = null
            executor.shutdown()
            Log.d(tag, "CameraX released")
        } catch (e: Exception) {
            Log.w(tag, "release() failed: ${e.message}")
        }
    }
}
