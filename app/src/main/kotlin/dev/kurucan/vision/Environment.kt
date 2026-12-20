package dev.kurucan.vision

import android.graphics.Bitmap
import android.opengl.GLES30.*
import android.opengl.GLUtils
import kotlin.math.exp

/** Background: procedural environments or the real world from the rear camera. Used only on the GL thread. */
class Environment(private val drawQuad: () -> Unit) {
    private val generator = Program(Shaders.SCREEN_V, Shaders.ENV_F)
    private val sky = Program(Shaders.SCREEN_V, Shaders.SKY_F)
    private var pano: Target? = null
    private var cameraTex = 0
    private var cameraSize = 0 to 0

    private var shown = -1
    private var wanted = CAMERA
    private var tile = -1
    var fade = 0f
        private set
    /** Environment ready in pano; -1: none or incomplete. */
    private var panoKind = -1
    private var genKind = -1
    /** How much of the real world turns into the virtual environment (0..1); starts in front and spreads around. */
    var immersion = 0f
    var immersionKind = 0
    private var immersionNow = 0f
    private val immersionCenter = floatArrayOf(0f, 0f, -1f)
    /** Cinema: the surroundings dim (0..1). */
    var dim = 0f
    private var dimNow = 0f
    private val blendPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.BLEND_F) }.getOrNull()
    private val shade get() = fade * (1f - 0.8f * dimNow)
    private var genTick = 0

    /** The blend opens around [yaw] (degrees), the gaze direction. */
    fun immersionToward(yaw: Float) {
        Panel.direction(yaw, 0f, immersionCenter)
    }

    /** The real world camera feed is currently shown. */
    val realWorld get() = shown == CAMERA
    val isCamera get() = shown == CAMERA
    val texture get() = if (shown == CAMERA) cameraTex else pano?.tex ?: 0

    fun select(kind: Int) {
        wanted = kind
    }

    fun thumbnail(kind: Int): Int {
        val t = Target(256, 160, mipmaps = true)
        t.bind()
        generator.use()
        glUniform1i(generator["uKind"], kind)
        glUniform1i(generator["uThumb"], 1)
        glDisable(GL_BLEND)
        drawQuad()
        Gl.bind(0, t.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        return t.tex
    }

    /** Spreads generation across frames: doesn't stall or overheat the Kirin 970 GPU. */
    fun update(dt: Float) {
        if (shown != wanted) {
            fade = (fade - dt * 3f).coerceAtLeast(0f)
            if (fade > 0f) return
            if (wanted == CAMERA) {
                if (cameraTex == 0) return // waiting for the first camera frame
                shown = CAMERA
                return
            }
            if (generate(wanted)) shown = wanted
        } else {
            fade = (fade + dt * 1.4f).coerceAtMost(1f)
        }
        // While in camera passthrough, prepare the virtual blend environment slowly in the background.
        if (shown == CAMERA && immersion > 0f && genTick++ % 2 == 0) generate(immersionKind)
        val ready = shown == CAMERA && panoKind == immersionKind && blendPainter != null
        immersionNow += ((if (ready) immersion else 0f) - immersionNow) * (1f - exp(-dt * 2.2f))
        if (immersionNow < 0.002f && immersion == 0f) immersionNow = 0f
        dimNow += (dim - dimNow) * (1f - exp(-dt * 3f))
    }

    /** Generates one tile of the environment; true when all are done. */
    private fun generate(kind: Int): Boolean {
        if (panoKind == kind) return true
        if (genKind != kind) {
            genKind = kind
            panoKind = -1
            tile = -1
        }
        val target = pano ?: Target(PANO_W, PANO_H, mipmaps = true, repeat = true).also { pano = it }
        tile++
        target.bind()
        glEnable(GL_SCISSOR_TEST)
        glScissor(tile % COLS * TILE, tile / COLS * TILE, TILE, TILE)
        generator.use()
        glUniform1i(generator["uKind"], kind)
        glUniform1i(generator["uThumb"], 0)
        glDisable(GL_BLEND)
        drawQuad()
        glDisable(GL_SCISSOR_TEST)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_BLEND)
        if (tile < COLS * ROWS - 1) return false
        Gl.bind(0, target.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        panoKind = kind
        tile = -1
        return true
    }

    fun uploadCamera(bitmap: Bitmap) {
        val size = bitmap.width to bitmap.height
        if (cameraTex == 0 || size != cameraSize) {
            if (cameraTex != 0) Gl.delete(cameraTex)
            cameraTex = Gl.texture(bitmap)
            cameraSize = size
        } else {
            Gl.bind(0, cameraTex)
            GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, bitmap)
            glGenerateMipmap(GL_TEXTURE_2D)
        }
    }

    /** [tan]: tangents of the left, bottom, right and top view angles. */
    fun draw(head: FloatArray, tan: FloatArray) {
        glDisable(GL_BLEND)
        sky.use()
        Gl.bind(0, texture)
        glUniform1i(sky["uEnv"], 0)
        glUniformMatrix4fv(sky["uHead"], 1, false, head, 0)
        glUniform4fv(sky["uTan"], 1, tan, 0)
        glUniform1f(sky["uFade"], shade)
        glUniform1i(sky["uCamera"], if (isCamera) 1 else 0)
        glUniform2f(sky["uCamTan"], CAM_TAN_X, CAM_TAN_Y)
        drawQuad()
        glEnable(GL_BLEND)
        if (shown != CAMERA) return
        val painter = blendPainter
        if (immersionNow > 0.003f && painter != null && panoKind == immersionKind) {
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            painter.use()
            Gl.bind(0, pano!!.tex)
            glUniform1i(painter["uEnv"], 0)
            glUniformMatrix4fv(painter["uHead"], 1, false, head, 0)
            glUniform4fv(painter["uTan"], 1, tan, 0)
            glUniform1f(painter["uFade"], shade)
            glUniform1f(painter["uAmount"], immersionNow)
            glUniform3fv(painter["uCenter"], 1, immersionCenter, 0)
            drawQuad()
        }
    }

    companion object {
        const val CAMERA = 3
        /** Huawei Mate 10 rear camera (27mm eq, 16:9 720p): ~66° HFOV. */
        const val CAM_TAN_X = 0.65f
        const val CAM_TAN_Y = 0.366f
        // Reduced from 4096x2048 for smooth Mali-G72 MP12 performance & 4 GB RAM budget.
        private const val PANO_W = 2048
        private const val PANO_H = 1024
        private const val TILE = 256
        private const val COLS = PANO_W / TILE
        private const val ROWS = PANO_H / TILE
    }
}
