package dev.kurucan.vision

import android.content.ComponentName
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

class VrActivity : ComponentActivity(), GLSurfaceView.Renderer, Scene.Host {
    private lateinit var view: GLSurfaceView
    private lateinit var prefs: Prefs
    private lateinit var head: HeadTracker
    private lateinit var thermal: ThermalGuard
    private lateinit var shell: ShellClient
    private lateinit var camera: CameraFeed
    private lateinit var audio: AudioManager
    private var started = false
    private val io = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var scene: Scene? = null
    @Volatile private var apps: List<AppEntry> = emptyList()
    @Volatile private var level = ThermalGuard.Level.COOL
    @Volatile private var stereo = true
    @Volatile private var rotation = Surface.ROTATION_90
    @Volatile private var lensDirty = true

    // Gamepad state (written from UI thread, read/integrated on GL thread)
    @Volatile private var leftStickX = 0f
    @Volatile private var leftStickY = 0f
    @Volatile private var rightStickX = 0f
    @Volatile private var rightStickY = 0f
    private var lbDown = false
    private var rbDown = false
    private var lbComboFired = false
    private var lastScrollAt = 0L
    private var lastTriggerAt = 0L
    private var lastHatX = 0f
    private var lastHatY = 0f
    private var cursorYaw = 0f
    private var cursorPitch = 0f

    private var statFrames = 0
    private var statWorst = 0f
    private var statSince = 0L

    private fun currentDisplay(): Display? =
        if (Build.VERSION.SDK_INT >= 30) display
        else @Suppress("DEPRECATION") windowManager.defaultDisplay

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            val d = getSystemService(DisplayManager::class.java).getDisplay(id) ?: return
            val myId = currentDisplay()?.displayId ?: -1
            if (id == myId) {
                rotation = d.rotation
                camera.onRotation(d.rotation)
            } else if (d.rotation % 2 == 1) {
                post { it.onDisplayRotated(id) }
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        if (intent.hasExtra("stereo")) {
            prefs.stereo = intent.getBooleanExtra("stereo", true)
        }
        stereo = prefs.stereo
        head = HeadTracker(this)
        audio = getSystemService(AudioManager::class.java)
        volumeControlStream = AudioManager.STREAM_MUSIC
        shell = ShellClient(this, onReady = { post { it.onShellReady() } }) {
            post {
                it.closeAll()
                it.toast("Lost connection to Shizuku")
            }
        }
        shell.bind()
        // Keep 60 Hz for smooth 3DoF head tracking on Kirin 970 / Mate 10.
        window.attributes = window.attributes.apply { preferredRefreshRate = 60f }
        thermal = ThermalGuard(this, ::onHeat)
        camera = CameraFeed(this, { }, { m -> post { it.toast(m) } })

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(RecordableConfigChooser)
            preserveEGLContextOnPause = true
            setRenderer(this@VrActivity)
        }
        setContentView(view)
        hideBars()
        rotation = currentDisplay()?.rotation ?: Surface.ROTATION_90
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (scene == null) exit() else post { it.onBack() }
            }
        })
        // Load installed apps on a dedicated thread so it never stalls the GL/window thread or crashes silently.
        Thread({
            val loaded = AppRepository.load(this)
            apps = loaded
            post { it.setApps(loaded) }
        }, "load-apps").start()
        io.scheduleWithFixedDelay(::watchWindows, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStart() {
        super.onStart()
        started = true
        head.start()
        thermal.start()
        view.onResume()
        applyCamera()
        post { s ->
            s.openWindows().forEach { w ->
                if (w.isBrowser) {
                    w.browser?.setSurface(w.surface)
                    w.browser?.resume()
                } else {
                    shell.call { it.setSurface(w.displayId, w.surface) }
                }
            }
        }
    }

    override fun onStop() {
        post { s ->
            s.openWindows().forEach { w ->
                if (w.isBrowser) {
                    w.browser?.pause()
                    w.browser?.setSurface(null)
                } else {
                    shell.call { it.setSurface(w.displayId, null) }
                }
            }
        }
        view.queueEvent(::stopDemo)
        camera.configure(false)
        head.stop()
        thermal.stop()
        view.onPause()
        started = false
        super.onStop()
    }

    override fun onDestroy() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        camera.close()
        io.shutdownNow()
        shell.unbind()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.run {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
        }
    }

    private fun post(block: (Scene) -> Unit): Unit = view.queueEvent { scene?.let(block) }

    // ---------------------------------------------------------------- heat and camera

    private fun onHeat(next: ThermalGuard.Level) {
        level = next
        when (next) {
            ThermalGuard.Level.HOT -> {
                post { it.toast("Phone is warm (${thermal.batteryTemp.toInt()}°C): camera paused") }
                applyCamera()
            }
            ThermalGuard.Level.CRITICAL -> {
                Toast.makeText(
                    this,
                    "VR closed because the phone got too hot (${thermal.batteryTemp.toInt()}°C). Let it cool down.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
            }
            else -> applyCamera()
        }
    }

    private fun cameraAllowed() =
        checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun applyCamera() {
        if (!started || scene == null) return
        val wantsCamera = prefs.environment == Environment.CAMERA
        val allowed = level < ThermalGuard.Level.HOT && cameraAllowed()
        if (wantsCamera && !allowed) {
            if (level < ThermalGuard.Level.HOT) {
                post { it.toast("No camera permission. Grant it on the start screen") }
            }
            post { it.environment.select(prefs.lastVirtualEnv) }
            camera.configure(false)
            return
        }
        post { it.syncEnvironment() }
        camera.configure(wantsCamera && allowed)
    }

    override fun toggleCamera() = runOnUiThread {
        if (prefs.environment == Environment.CAMERA) {
            prefs.environment = prefs.lastVirtualEnv
            post {
                it.syncEnvironment()
                it.toast("Camera OFF → virtual environment")
            }
        } else {
            if (level >= ThermalGuard.Level.HOT) {
                post { it.toast("Phone is too warm for camera right now") }
                return@runOnUiThread
            }
            if (!cameraAllowed()) {
                post { it.toast("Grant camera permission on the start screen") }
                return@runOnUiThread
            }
            prefs.environment = Environment.CAMERA
            post {
                it.syncEnvironment()
                it.toast("Camera ON (720p)")
            }
        }
        applyCamera()
    }

    // ---------------------------------------------------------------- Scene.Host

    override fun openWindow(window: AppWindow) {
        if (window.isBrowser) {
            window.browser = BrowserBackend(
                activity = this,
                surface = window.surface,
                width = window.pixelW,
                height = window.pixelH,
                dpi = AppWindow.DPI,
                initialUrl = prefs.browserStartUrl,
            ) { label, _ ->
                post { it.updateBrowserLabel(window, label) }
            }
            return
        }
        val w = window.pixelW
        val h = window.pixelH
        io.execute {
            if (window.closed) return@execute
            val error = try {
                val service = shell.service ?: error("Shizuku is not connected")
                window.displayId = service.createDisplay("Vision: ${window.app.label}", w, h, AppWindow.DPI, window.surface)
                service.launch(window.displayId, window.app.component)
            } catch (e: Exception) {
                Log.e("Vision", "window", e)
                e.message ?: e.javaClass.simpleName
            }
            if (window.closed) shell.call { it.releaseDisplay(window.displayId) }
            else if (error != null) {
                Log.e("Vision", "launch: $error")
                post {
                    it.close(window)
                    it.toast("Couldn't open ${window.app.label}. Long-press its icon to open on phone")
                }
            }
        }
    }

    override fun closeWindow(window: AppWindow) {
        if (window.isBrowser) {
            window.browser?.destroy()
            window.browser = null
            return
        }
        if (window.displayId >= 0) runCatching { io.execute { shell.call { it.releaseDisplay(window.displayId) } } }
    }

    private fun watchWindows() {
        val s = scene ?: return
        val open = java.util.concurrent.CompletableFuture<List<AppWindow>>()
        view.queueEvent { open.complete(s.openWindows()) }
        val windows = runCatching { open.get(500, TimeUnit.MILLISECONDS) }.getOrNull() ?: return
        for (w in windows) {
            if (w.isBrowser || w.displayId < 0) continue
            when (shell.call { it.hasContent(w.displayId) }) {
                1 -> w.hadContent = true
                -1 -> w.hadContent = true
                0 -> {
                    val failed = !w.hadContent
                    if (failed && SystemClock.uptimeMillis() - w.launchedAt < 8000) continue
                    post {
                        it.close(w)
                        if (failed) it.toast("${w.app.label} didn't open in a window")
                    }
                }
            }
        }
    }

    override fun launchOnPhone(component: String) = runOnUiThread {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(ComponentName.unflattenFromString(component))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { post { it.toast("Couldn't open the app") } }
    }

    override fun settingsChanged() {
        stereo = prefs.stereo
        lensDirty = true
        runOnUiThread(::applyCamera)
    }

    override fun reconnect() = runOnUiThread(shell::bind)

    override fun recenter() {
        head.recenter()
        lookYaw = 0f
        lookPitch = 0f
        cursorYaw = 0f
        cursorPitch = 0f
        scene?.recentered()
    }

    override fun volume(step: Int): String {
        if (step != 0) audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC, if (step > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0,
        )
        return "${audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}%"
    }

    override fun exit() = runOnUiThread(::finish)

    // ---------------------------------------------------------------- input (Touch / Mouse / Bluetooth Controller)

    private var touching = false
    private var looking = false
    private var touchX = 0f
    private var touchY = 0f
    private var lookYaw = 0f
    private var lookPitch = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        val x = e.x
        val y = e.y
        post { s ->
            if (stereo) {
                if (action == MotionEvent.ACTION_DOWN) s.press()
                else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) s.release()
                return@post
            }
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    touchX = x; touchY = y
                    aim(s)
                    looking = !s.press()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (looking) {
                        lookYaw += (x - touchX) * MONO_FOV / height
                        lookPitch = (lookPitch + (y - touchY) * MONO_FOV / height).coerceIn(-80f, 80f)
                    }
                    touchX = x; touchY = y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    aim(s)
                    s.release()
                    touching = false
                    looking = false
                }
            }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            post { it.onScroll(h, v) }
            return true
        }
        val isJoystick = e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.isFromSource(InputDevice.SOURCE_GAMEPAD)
        if (isJoystick && e.actionMasked == MotionEvent.ACTION_MOVE) {
            leftStickX = deadzone(e.getAxisValue(MotionEvent.AXIS_X))
            leftStickY = deadzone(e.getAxisValue(MotionEvent.AXIS_Y))

            val rx = deadzone(e.getAxisValue(MotionEvent.AXIS_Z)).let { if (it != 0f) it else deadzone(e.getAxisValue(MotionEvent.AXIS_RX)) }
            val ry = deadzone(e.getAxisValue(MotionEvent.AXIS_RZ)).let { if (it != 0f) it else deadzone(e.getAxisValue(MotionEvent.AXIS_RY)) }
            rightStickX = rx
            rightStickY = ry

            // D-pad hat support
            val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
            if (hx != lastHatX || hy != lastHatY) {
                lastHatX = hx
                lastHatY = hy
                if (abs(hx) > 0.5f || abs(hy) > 0.5f) {
                    post { it.onScroll(hx, -hy) }
                }
            }

            // Analog triggers LT / RT to resize focused window
            val lt = max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
            val rt = max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
            val now = SystemClock.uptimeMillis()
            if ((lt > 0.6f || rt > 0.6f) && now - lastTriggerAt > 220L) {
                lastTriggerAt = now
                val larger = rt > lt
                post { it.triggerResize(larger) }
            }
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val up = e.action == KeyEvent.ACTION_UP
        val gamepad = e.isFromSource(InputDevice.SOURCE_GAMEPAD) || e.isFromSource(InputDevice.SOURCE_JOYSTICK)
        when (e.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (!stereo && e.keyCode == KeyEvent.KEYCODE_VOLUME_UP) return super.dispatchKeyEvent(e)
                if (e.repeatCount == 0) post { if (down) it.press() else if (up) it.release() }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_Y -> {
                if (!stereo && e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e)
                if (down && e.repeatCount == 0) post { it.onHome() }
            }
            KeyEvent.KEYCODE_BUTTON_B -> {
                if (down && e.repeatCount == 0) post { it.onBack() }
            }
            KeyEvent.KEYCODE_BUTTON_X -> {
                if (down && e.repeatCount == 0) toggleCamera()
            }
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR -> {
                if (down && e.repeatCount == 0) post { recenter() }
            }
            KeyEvent.KEYCODE_BUTTON_L1 -> {
                if (down && e.repeatCount == 0) {
                    lbDown = true
                    if (rbDown) {
                        lbComboFired = true
                        toggleCamera()
                    }
                } else if (up) {
                    if (!lbComboFired) post { it.bumper(false) }
                    lbDown = false
                    if (!rbDown) lbComboFired = false
                }
            }
            KeyEvent.KEYCODE_BUTTON_R1 -> {
                if (down && e.repeatCount == 0) {
                    rbDown = true
                    if (lbDown) {
                        lbComboFired = true
                        toggleCamera()
                    }
                } else if (up) {
                    if (!lbComboFired) post { it.bumper(true) }
                    rbDown = false
                    if (!lbDown) lbComboFired = false
                }
            }
            KeyEvent.KEYCODE_BUTTON_L2 -> if (down && e.repeatCount == 0) post { it.triggerResize(false) }
            KeyEvent.KEYCODE_BUTTON_R2 -> if (down && e.repeatCount == 0) post { it.triggerResize(true) }
            KeyEvent.KEYCODE_DPAD_UP -> if (down) post { it.onScroll(0f, 1.5f) }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) post { it.onScroll(0f, -1.5f) }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) post { it.onScroll(-1.5f, 0f) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) post { it.onScroll(1.5f, 0f) }
            KeyEvent.KEYCODE_BACK -> return super.dispatchKeyEvent(e)
            else -> {
                if (gamepad || e.isSystem) return super.dispatchKeyEvent(e)
                val action = e.action; val code = e.keyCode; val meta = e.metaState
                post { it.onKey(action, code, meta) }
            }
        }
        return true
    }

    private fun deadzone(v: Float): Float = if (abs(v) < 0.16f) 0f else (v - 0.16f * kotlin.math.sign(v)) / 0.84f

    // ---------------------------------------------------------------- rendering

    private var width = 1
    private var height = 1
    private var lastFrame = 0L
    private lateinit var lens: LensGeometry
    private lateinit var lensProgram: Program
    private var lensMesh = 0
    private var eyes: Target? = null
    private val headM = FloatArray(16)
    private val view4 = FloatArray(16)
    private val proj = FloatArray(16)
    private val viewProj = FloatArray(16)
    private val tans = FloatArray(4)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (scene != null) {
            exit()
            return
        }
        lensProgram = Program(Shaders.LENS_V, Shaders.LENS_F)
        scene = Scene(this, prefs, shell, thermal, this).also { if (apps.isNotEmpty()) it.setApps(apps) }
        runOnUiThread(::applyCamera)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        lensDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        val s = scene ?: return
        val now = System.nanoTime()
        val dt = ((now - lastFrame) * 1e-9f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        statFrames++
        statWorst = max(statWorst, dt)
        if (now - statSince > 2_000_000_000L) {
            Log.i("Vision", "frame: ${statFrames * 1_000_000_000L / (now - statSince)}/s worst=${(statWorst * 1000).toInt()}ms heat=$level")
            statFrames = 0
            statWorst = 0f
            statSince = now
        }

        if (prefs.environment == Environment.CAMERA) {
            synchronized(camera.lock) { camera.frame?.let(s.environment::uploadCamera) }
        }
        if (stereo) head.read(headM, rotation)
        else {
            Matrix.setRotateM(headM, 0, lookYaw, 0f, 1f, 0f)
            Matrix.rotateM(headM, 0, lookPitch, 1f, 0f, 0f)
        }
        s.setHeadMatrix(headM)

        // Analog left stick steers cursor smoothly around head gaze
        val speed = 42f * (prefs.stickSpeed / 100f)
        if (leftStickX != 0f || leftStickY != 0f) {
            cursorYaw = (cursorYaw + leftStickX * speed * dt).coerceIn(-38f, 38f)
            cursorPitch = (cursorPitch - leftStickY * speed * dt).coerceIn(-30f, 30f)
        }
        // Analog right stick scrolls focused app
        val nowMs = SystemClock.uptimeMillis()
        if ((rightStickX != 0f || rightStickY != 0f) && nowMs - lastScrollAt > 55L) {
            lastScrollAt = nowMs
            s.onScroll(rightStickX * 1.4f, -rightStickY * 1.4f)
        }

        if (stereo) {
            val cy = Math.toRadians(cursorYaw.toDouble())
            val cp = Math.toRadians(cursorPitch.toDouble())
            val lx = (sin(cy) * cos(cp)).toFloat()
            val ly = sin(cp).toFloat()
            val lz = (-cos(cy) * cos(cp)).toFloat()
            val wx = headM[0] * lx + headM[4] * ly + headM[8] * lz
            val wy = headM[1] * lx + headM[5] * ly + headM[9] * lz
            val wz = headM[2] * lx + headM[6] * ly + headM[10] * lz
            s.setRay(wx, wy, wz, true)
        } else {
            aim(s)
        }

        s.update(dt)
        if (stereo) drawStereo(s) else drawMono(s)
        recordDemo(s, dt)
    }

    private fun aim(s: Scene) {
        val t = tan(MONO_FOV / 2 * PI / 180).toFloat()
        val x = if (touching) (touchX / width * 2 - 1) * t * width / height else tan(Math.toRadians(cursorYaw.toDouble())).toFloat()
        val y = if (touching) (1 - touchY / height * 2) * t else tan(Math.toRadians(cursorPitch.toDouble())).toFloat()
        val n = hypot(hypot(x, y), 1f)
        fun axis(i: Int) = (headM[i] * x + headM[4 + i] * y - headM[8 + i]) / n
        s.setRay(axis(0), axis(1), axis(2), touching || cursorYaw != 0f || cursorPitch != 0f)
    }

    private fun drawMono(s: Scene) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        val t = tan(MONO_FOV / 2 * PI / 180).toFloat()
        val a = t * width / height
        drawEye(s, -a, -t, a, t, 0f)
    }

    private fun drawStereo(s: Scene) {
        if (lensDirty) rebuildLens()
        val target = eyes ?: return
        val half = prefs.ipdMm / 2000f
        target.bind()
        val w = target.width / 2
        for (eye in 0..1) {
            glViewport(eye * w, 0, w, target.height)
            if (eye == 0) drawEye(s, -lens.outer, -lens.vertical, lens.inner, lens.vertical, -half)
            else drawEye(s, -lens.inner, -lens.vertical, lens.outer, lens.vertical, half)
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        glDisable(GL_BLEND)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        lensProgram.use()
        Gl.bind(0, target.tex)
        glUniform1i(lensProgram["uTex"], 0)
        glBindBuffer(GL_ARRAY_BUFFER, lensMesh)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 20, 0)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, 20, 8)
        glDrawArrays(GL_TRIANGLES, 0, MESH * MESH * 6 * 2)
        glDisableVertexAttribArray(1)
    }

    private fun drawEye(s: Scene, l: Float, b: Float, r: Float, t: Float, eyeX: Float, head: FloatArray = headM) {
        tans[0] = l; tans[1] = b; tans[2] = r; tans[3] = t
        Matrix.frustumM(proj, 0, l * NEAR, r * NEAR, b * NEAR, t * NEAR, NEAR, 50f)
        Matrix.transposeM(view4, 0, head, 0)
        val shift = FloatArray(16)
        Matrix.setIdentityM(shift, 0)
        shift[12] = -eyeX
        val eyeView = FloatArray(16)
        Matrix.multiplyMM(eyeView, 0, shift, 0, view4, 0)
        Matrix.multiplyMM(viewProj, 0, proj, 0, eyeView, 0)
        s.draw(head, viewProj, tans)
    }

    // ---------------------------------------------------------------- demo video

    private var recorder: DemoRecorder? = null
    private var demoFailed = false
    private var demoLast = 0L
    private var demoHeadReady = false
    private val demoHead = FloatArray(16)

    private fun recordDemo(s: Scene, dt: Float) {
        if (!prefs.demo || !started) return stopDemo()
        if (recorder == null && !demoFailed) {
            recorder = DemoRecorder.start(this)
            if (recorder == null) {
                demoFailed = true
                s.toast("Demo recording couldn't start on this phone")
            }
            demoHeadReady = false
        }
        val r = recorder ?: return
        smoothDemoHead(dt)
        val now = System.nanoTime()
        if (now - demoLast < 1_000_000_000L / DemoRecorder.FPS - 3_000_000L) return
        demoLast = now
        val ok = r.frame(now) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glViewport(0, 0, DemoRecorder.WIDTH, DemoRecorder.HEIGHT)
            drawEye(s, -DEMO_TAN_X, -DEMO_TAN_Y, DEMO_TAN_X, DEMO_TAN_Y, 0f, demoHead)
        }
        if (!ok) {
            Log.w("Vision", "could not render demo frame")
            stopDemo()
            demoFailed = true
        }
    }

    private fun stopDemo() {
        val r = recorder ?: return
        recorder = null
        r.stop()
    }

    private fun smoothDemoHead(dt: Float) {
        if (!demoHeadReady) {
            headM.copyInto(demoHead)
            demoHeadReady = true
            return
        }
        val k = 1f - exp(-dt * 7f)
        for (i in 4..6) demoHead[i] += (headM[i] - demoHead[i]) * k
        for (i in 8..10) demoHead[i] += (headM[i] - demoHead[i]) * k
        fun norm(o: Int) {
            val n = sqrt(demoHead[o] * demoHead[o] + demoHead[o + 1] * demoHead[o + 1] + demoHead[o + 2] * demoHead[o + 2]).coerceAtLeast(1e-6f)
            for (i in o..o + 2) demoHead[i] /= n
        }
        norm(8)
        val y0 = demoHead[4]; val y1 = demoHead[5]; val y2 = demoHead[6]
        val z0 = demoHead[8]; val z1 = demoHead[9]; val z2 = demoHead[10]
        demoHead[0] = y1 * z2 - y2 * z1; demoHead[1] = y2 * z0 - y0 * z2; demoHead[2] = y0 * z1 - y1 * z0
        norm(0)
        demoHead[4] = z1 * demoHead[2] - z2 * demoHead[1]
        demoHead[5] = z2 * demoHead[0] - z0 * demoHead[2]
        demoHead[6] = z0 * demoHead[1] - z1 * demoHead[0]
        demoHead[3] = 0f; demoHead[7] = 0f; demoHead[11] = 0f
        demoHead[12] = 0f; demoHead[13] = 0f; demoHead[14] = 0f; demoHead[15] = 1f
    }

    private fun rebuildLens() {
        lensDirty = false
        val metrics = resources.displayMetrics
        val rawW = if (metrics.xdpi > 100f) width / metrics.xdpi * 0.0254f else LensGeometry.MATE10_WIDTH_M
        val rawH = if (metrics.ydpi > 100f) height / metrics.ydpi * 0.0254f else LensGeometry.MATE10_HEIGHT_M
        val w = if (rawW in 0.09f..0.20f) rawW else LensGeometry.MATE10_WIDTH_M
        val h = if (rawH in 0.05f..0.12f) rawH else LensGeometry.MATE10_HEIGHT_M

        lens = LensGeometry(
            screenWidth = w,
            screenHeight = h,
            ipd = prefs.ipdMm / 1000f,
            screenToLens = prefs.lensMm / 1000f,
            k1 = prefs.k1Pct / 100f,
            k2 = prefs.k2Pct / 100f,
            viewportScale = prefs.viewportScale / 100f,
            verticalOffset = prefs.verticalOffsetMm / 1000f,
        )

        val data = FloatArray(MESH * MESH * 6 * 2 * 5)
        val uv = FloatArray(2)
        var n = 0
        for (eye in 0..1) for (j in 0 until MESH) for (i in 0 until MESH)
            for ((di, dj) in CORNERS) {
                val u = (i + di) / MESH.toFloat()
                val v = (j + dj) / MESH.toFloat()
                lens.leftEyeUv(u, v, uv)
                data[n++] = if (eye == 0) u - 1f else 1f - u
                data[n++] = v * 2f - 1f
                data[n++] = if (eye == 0) uv[0] else 1f - uv[0]
                data[n++] = uv[1]
                data[n++] = eye.toFloat()
            }
        if (lensMesh != 0) glDeleteBuffers(1, intArrayOf(lensMesh), 0)
        lensMesh = Gl.buffer(data)

        // Kirin 970 / Mali-G72 MP12 optimization: render at 1.0x native density (Mate 10 1440p is already sharp).
        val density = (prefs.lensMm / 1000f) * (width / w) * RENDER_SCALE
        val ew = ((lens.outer + lens.inner) * density).toInt().coerceIn(256, 1280)
        val eh = (lens.vertical * 2 * density).toInt().coerceIn(256, 1440)
        if (eyes?.width != ew * 2 || eyes?.height != eh) {
            eyes?.release()
            eyes = Target(ew * 2, eh)
        }
    }

    private companion object {
        const val MONO_FOV = 66f
        const val NEAR = 0.05f
        const val MESH = 28
        const val DEMO_TAN_X = 0.7002f
        const val DEMO_TAN_Y = 0.3939f
        const val RENDER_SCALE = 1.0f
        val CORNERS = listOf(0 to 0, 1 to 0, 0 to 1, 0 to 1, 1 to 0, 1 to 1)
    }
}

/** RGBA8888, no depth, GLES3; EGL_RECORDABLE_ANDROID when possible (can render into a video encoder). */
private object RecordableConfigChooser : GLSurfaceView.EGLConfigChooser {
    private const val RECORDABLE = 0x3142
    private const val ES3 = 0x40

    override fun chooseConfig(egl: javax.microedition.khronos.egl.EGL10, display: javax.microedition.khronos.egl.EGLDisplay): EGLConfig {
        fun pick(recordable: Boolean): EGLConfig? {
            val attrs = mutableListOf(
                javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_GREEN_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_BLUE_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, 0,
                javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE, ES3,
            )
            if (recordable) attrs += listOf(RECORDABLE, 1)
            attrs += javax.microedition.khronos.egl.EGL10.EGL_NONE
            val configs = arrayOfNulls<EGLConfig>(16)
            val count = IntArray(1)
            if (!egl.eglChooseConfig(display, attrs.toIntArray(), configs, configs.size, count) || count[0] == 0) return null
            val value = IntArray(1)
            fun size(c: EGLConfig, a: Int) = if (egl.eglGetConfigAttrib(display, c, a, value)) value[0] else -1
            return configs.take(count[0]).filterNotNull().firstOrNull { c ->
                size(c, javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE) == 8 &&
                    size(c, javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE) == 8 &&
                    size(c, javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE) == 0
            } ?: configs[0]
        }
        return pick(true) ?: pick(false) ?: error("no suitable EGL config")
    }
}
