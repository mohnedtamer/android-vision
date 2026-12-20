package dev.kurucan.vision

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min

/**
 * Lens barrel-distortion model. Lengths in meters, angles as tangents.
 * Tuned by default for Samsung Gear VR 2016 (SM-R323, ~101° FOV) paired with
 * a Huawei Mate 10 (5.9" 16:9, ~130.6 x 73.5 mm active area).
 */
class LensGeometry(
    private val screenWidth: Float,
    private val screenHeight: Float,
    private val ipd: Float,
    private val screenToLens: Float,
    private val k1: Float,
    private val k2: Float,
    private val viewportScale: Float = 1f,
    private val verticalOffset: Float = 0f,
) {
    /** Compatibility constructor using Cardboard strength factor (1f = k1 0.441, k2 0.156). */
    constructor(
        screenWidth: Float,
        screenHeight: Float,
        ipd: Float,
        screenToLens: Float,
        strength: Float,
    ) : this(
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        ipd = ipd,
        screenToLens = screenToLens,
        k1 = 0.441f * strength,
        k2 = 0.156f * strength,
        viewportScale = 1f,
        verticalOffset = 0f,
    )

    /** Angle at which a point [r] from the optical center of the lens is seen. */
    fun distort(r: Float): Float {
        val r2 = r * r
        return r * (1f + k1 * r2 + k2 * r2 * r2)
    }

    private val effDist = (screenToLens / viewportScale.coerceIn(0.6f, 1.5f)).coerceAtLeast(0.02f)

    val outer = min(MAX_OUTER, distort((screenWidth - ipd) / 2f / effDist))
    val inner = min(MAX_TAN, distort(ipd / 2f / effDist))
    val vertical = min(MAX_TAN, distort((screenHeight / 2f + kotlin.math.abs(verticalOffset)) / effDist))

    /** Left eye: which texture coordinate is drawn at point (u,v) of the half screen. */
    fun leftEyeUv(u: Float, v: Float, out: FloatArray) {
        val x = (u * screenWidth / 2f - (screenWidth - ipd) / 2f) / effDist
        val y = (v * screenHeight - screenHeight / 2f - verticalOffset) / effDist
        val r = hypot(x, y)
        val f = if (r < 1e-6f) 1f else distort(r) / r
        val ax = x * f
        val sx = if (ax < 0) -outer * fill(-ax / outer) else inner * fill(ax / inner)
        val sy = y * f / vertical
        out[0] = ((sx + outer) / (outer + inner)).coerceIn(0f, 1f)
        out[1] = ((if (sy < 0) 1f - fill(-sy) else 1f + fill(sy)) / 2f).coerceIn(0f, 1f)
    }

    /** Keep corners outside the rendered area from going black: the last fifth compresses smoothly toward the edge. */
    private fun fill(t: Float) = if (t <= KNEE) t else KNEE + (1f - KNEE) * (1f - exp(-(t - KNEE) / (1f - KNEE)))

    companion object {
        const val MAX_TAN = 1.22f // ~50.7° half-angle (~101° vertical/inner bound for SM-R323)
        const val MAX_OUTER = 1.38f // ~54° outer half-angle
        private const val KNEE = 0.8f

        // Huawei Mate 10 (5.9" 16:9) fallback physical size if ROM reports invalid xdpi/ydpi.
        const val MATE10_WIDTH_M = 0.1306f
        const val MATE10_HEIGHT_M = 0.0735f
    }
}
