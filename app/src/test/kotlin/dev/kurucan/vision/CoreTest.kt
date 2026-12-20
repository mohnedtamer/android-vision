package dev.kurucan.vision

import dev.kurucan.vision.ThermalGuard.Level
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CoreTest {
    // Huawei Mate 10 (5.9" 16:9): ~130.6 x 73.5 mm active area with Gear VR SM-R323 default optics
    private val lens = LensGeometry(
        screenWidth = LensGeometry.MATE10_WIDTH_M,
        screenHeight = LensGeometry.MATE10_HEIGHT_M,
        ipd = 0.063f,
        screenToLens = 0.038f,
        k1 = 0.28f,
        k2 = 0.24f,
        viewportScale = 1f,
        verticalOffset = 0f,
    )

    @Test fun lensCenterShowsStraightAhead() {
        val uv = FloatArray(2)
        val w = LensGeometry.MATE10_WIDTH_M
        lens.leftEyeUv((w - 0.063f) / w, 0.5f, uv)
        assertEquals(lens.outer / (lens.outer + lens.inner), uv[0], 1e-3f)
        assertEquals(0.5f, uv[1], 1e-3f)
    }

    @Test fun distortionGrowsTowardsEdge() {
        assertTrue(lens.distort(0.5f) / 0.5f > lens.distort(0.1f) / 0.1f)
        assertTrue(lens.vertical in 1.0f..1.22f)
    }

    @Test fun uprightLandscapePhoneLooksForward() {
        val r = floatArrayOf(0f, 0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f)
        val out = FloatArray(16)
        HeadTracker.headFromDevice(r, 1 /* ROTATION_90 */, out)
        val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        assertArrayEquals(identity, out, 1e-5f)
    }

    @Test fun gyroPredictionMatchesRotation() {
        val out = FloatArray(4)
        HeadTracker.integrate(floatArrayOf(0f, 0f, 0f, 1f), floatArrayOf(0f, 0f, 2f), 0.05f, out)
        assertArrayEquals(floatArrayOf(0f, 0f, sin(0.05f), cos(0.05f)), out, 1e-5f)
    }

    @Test fun panelDirectionLeftAndUpArePositive() {
        val d = FloatArray(3)
        Panel.direction(0f, 0f, d)
        assertArrayEquals(floatArrayOf(0f, 0f, -1f), d, 1e-5f)
        Panel.direction(90f, 0f, d)
        assertArrayEquals(floatArrayOf(-1f, 0f, 0f), d, 1e-5f)
        Panel.direction(0f, 90f, d)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f), d, 1e-5f)
    }

    @Test fun lensFillsWholeScreenWithoutBlack() {
        val out = FloatArray(2)
        for (mm in listOf(32, 38, 42, 60)) for (k1 in listOf(0f, 0.28f, 0.44f)) for (k2 in listOf(0f, 0.24f)) {
            val l = LensGeometry(LensGeometry.MATE10_WIDTH_M, LensGeometry.MATE10_HEIGHT_M, 0.063f, mm / 1000f, k1, k2)
            for (j in 0..32) {
                var last = -1f
                for (i in 0..32) {
                    l.leftEyeUv(i / 32f, j / 32f, out)
                    assertTrue(out[0] in 0f..1f && out[1] in 0f..1f)
                    assertTrue(out[0] >= last)
                    last = out[0]
                }
            }
        }
    }

    @Test fun thermalLevelsHaveHysteresis() {
        assertEquals(Level.COOL, ThermalGuard.classify(0, 38f, Level.COOL))
        assertEquals(Level.WARM, ThermalGuard.classify(0, 39f, Level.COOL))
        assertEquals(Level.WARM, ThermalGuard.classify(0, 38f, Level.WARM))
        assertEquals(Level.COOL, ThermalGuard.classify(0, 37f, Level.WARM))
        assertEquals(Level.HOT, ThermalGuard.classify(3, 30f, Level.COOL))
        assertEquals(Level.CRITICAL, ThermalGuard.classify(0, 47f, Level.HOT))
    }

    @Test fun homeGridIsHoneycomb() {
        val slots = (0 until Scene.PER_PAGE).map(Scene::slot)
        assertEquals(13, slots.toSet().size)
        assertEquals(0f to 0f, slots[6])
        assertEquals(0f, slots.map { it.first }.sum(), 1e-4f)
    }
}
