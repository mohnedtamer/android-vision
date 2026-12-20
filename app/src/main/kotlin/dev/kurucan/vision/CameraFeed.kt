package dev.kurucan.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.Build
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import java.util.concurrent.Executors

/**
 * Rear camera passthrough only (MediaPipe hand tracking removed for Kirin 970 performance).
 * Runs at 1280x720 (720p) to keep heat and memory bandwidth low on EMUI 12 / Mate 10.
 * Frames stay strictly in memory; the app has no internet permission.
 */
class CameraFeed(
    private val activity: ComponentActivity,
    private val onFrame: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var passthrough = false
    private var analysis: ImageAnalysis? = null

    val lock = Any()
    /** Read under [lock]. */
    var frame: Bitmap? = null
        private set

    fun configure(enabled: Boolean) {
        if (enabled == this.passthrough) return
        this.passthrough = enabled
        if (!enabled) {
            runCatching { provider?.unbindAll() }
            return
        }
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                Log.e("Vision", "camera", e)
                this.passthrough = false
                onError("Couldn't open the camera")
            }
        }, activity.mainExecutor)
    }

    /** Keep the image upright if the display rotates to landscape later. */
    fun onRotation(rotation: Int) {
        analysis?.targetRotation = rotation
    }

    fun close() {
        passthrough = false
        runCatching { provider?.unbindAll() }
        worker.shutdown()
    }

    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) activity.display?.rotation ?: Surface.ROTATION_90
        else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.rotation

    private fun bind() {
        val p = provider ?: return
        p.unbindAll()
        if (!passthrough) return
        val analysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                    ).build(),
            )
            .setTargetRotation(currentRotation())
            .build()
        this.analysis = analysis
        analysis.setAnalyzer(worker) { image ->
            image.use {
                store(it)
                if (passthrough) onFrame()
            }
        }
        p.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
    }

    private fun store(image: ImageProxy) {
        val source = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val sideways = rotation % 180 != 0
        val w = if (sideways) source.height else source.width
        val h = if (sideways) source.width else source.height
        synchronized(lock) {
            val target = frame?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frame = it }
            val m = Matrix().apply {
                postTranslate(-source.width / 2f, -source.height / 2f)
                postRotate(rotation.toFloat())
                postTranslate(w / 2f, h / 2f)
            }
            Canvas(target).drawBitmap(source, m, null)
        }
        source.recycle()
    }
}
