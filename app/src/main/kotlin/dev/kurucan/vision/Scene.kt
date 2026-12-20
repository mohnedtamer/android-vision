package dev.kurucan.vision

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.Matrix
import android.os.SystemClock
import android.view.KeyEvent
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow

/** The whole 3DoF VR UI: home view, app windows, gaze/stick pointer. Runs only on the GL thread. */
class Scene(
    context: Context,
    private val prefs: Prefs,
    private val shell: ShellClient,
    private val thermal: ThermalGuard,
    private val host: Host,
) {
    interface Host {
        fun openWindow(window: AppWindow)
        fun closeWindow(window: AppWindow)
        fun launchOnPhone(component: String)
        fun settingsChanged()
        fun toggleCamera()
        fun recenter()
        fun reconnect()
        fun volume(step: Int): String
        fun exit()
    }

    private enum class Tab { APPS, ENVIRONMENTS, SETTINGS }

    private val quad = Program(Shaders.QUAD_V, Shaders.quadF(false))
    private val quadExternal = Program(Shaders.QUAD_V, Shaders.quadF(true))
    private val unit = Gl.buffer(floatArrayOf(-.5f, -.5f, .5f, -.5f, -.5f, .5f, .5f, .5f))
    val environment = Environment(::drawUnit)
    private val text = TextPainter(context)

    private val home = Panel(dist = 2f)
    private val tabs = Panel(yaw = 29f, dist = 2f)
    private val status = Panel(pitch = 19.5f, dist = 2f)
    private val toast = Panel(pitch = -17f, dist = 1.5f)
    /** Window in cinema mode and its previous placement. */
    private var cinema: AppWindow? = null
    private var cinemaBack = FloatArray(8)
    /** Share of the real world turned into the virtual environment (percent). */
    private var immersion = 0
    private var toastText = ""
    private var toastUntil = 0L
    // Always show the built-in Browser (No Shizuku) tile immediately on the very first frame.
    private var apps: List<AppEntry> = listOf(AppRepository.builtInBrowser())
    private var tab = Tab.APPS
    private var settingsPage = 0 // 0 = General, 1 = SM-R323 Optics
    private var page = 0
    private var pageAnim = 0f
    private var pageCount = 1
    private var statusText = ""
    private val thumbnails = IntArray(3)

    private val windows = ArrayList<AppWindow>()
    private var focused: AppWindow? = null
    private var homeVisible = true
    private var waiting: AppEntry? = null

    // Pointer
    private class Hit(val panel: Panel, val element: Element?, val x: Float, val y: Float, val t: Float)

    private val ray = floatArrayOf(0f, 0f, -1f)
    private var pointerActive = true
    private var hit: Hit? = null
    private var pressed: Hit? = null
    private var isDown = false
    private var downAt = 0L
    private var longFired = false
    private var swiped = false
    private var grabYaw = 0f
    private var grabPitch = 0f
    private var grabDistance = 2f
    private val eye = FloatArray(3) // 3DoF: head stays at origin
    private val headNow = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var dwell = 0f
    private var dwellElement: Element? = null
    private val dwellRay = FloatArray(3)
    private var dwellSpent = false

    private val tmp = FloatArray(3)
    private val model = FloatArray(16)
    private val headInv = FloatArray(16)

    init {
        for (i in thumbnails.indices) thumbnails[i] = environment.thumbnail(i)
        environment.select(prefs.environment)
        buildTabs()
        buildHome()
    }

    // ---------------------------------------------------------------- UI construction

    fun setApps(list: List<AppEntry>) {
        val hasBrowser = list.any { it.isBuiltInBrowser }
        apps = if (hasBrowser) list else listOf(AppRepository.builtInBrowser()) + list
        buildHome()
    }

    fun syncEnvironment() {
        environment.select(prefs.environment)
        if (prefs.environment != Environment.CAMERA) {
            immersion = 0
            environment.immersion = 0f
        }
        statusText = ""
        if (tab == Tab.ENVIRONMENTS || tab == Tab.SETTINGS) buildHome()
    }

    private fun label(
        panel: Panel, value: String, x: Float, y: Float, em: Float,
        weight: Int = 500, maxEm: Float = 40f, align: Float = 0f, alpha: Float = 1f,
    ): Element {
        val t = text.text(value, weight, maxEm)
        val h = em * t.height / TextPainter.PX
        val w = h * t.width / t.height
        return panel.add(Element(x - align * w / 2f, y, w, h, Shaders.IMAGE).apply {
            tex = t.id
            color = floatArrayOf(1f, 1f, 1f, alpha)
        })
    }

    private fun button(
        panel: Panel, glyph: Glyph, x: Float, y: Float, size: Float,
        selected: Boolean = false, glass: Boolean = false, action: () -> Unit,
    ) {
        val base = if (glass) Element(x, y, size, size, Shaders.GLASS).apply { color = floatArrayOf(0f, 0f, 0f, 0f) }
        else Element(x, y, size, size, Shaders.SOLID).apply { color = floatArrayOf(1f, 1f, 1f, if (selected) 0.28f else 0f) }
        base.radius = size / 2
        base.onClick = action
        panel.add(base)
        panel.add(Element(x, y, size * 0.5f, size * 0.5f, Shaders.IMAGE).apply { tex = text.glyph(glyph).id; z = 0.008f })
    }

    private fun buildTabs(): Unit = tabs.rebuild {
        tabs.add(Element(0f, 0f, 0.19f, 0.72f, Shaders.GLASS).apply { radius = 0.095f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        button(tabs, Glyph.APPS, 0f, 0.255f, 0.15f, tab == Tab.APPS) { show(Tab.APPS) }
        button(tabs, Glyph.ENVIRONMENT, 0f, 0.085f, 0.15f, tab == Tab.ENVIRONMENTS) { show(Tab.ENVIRONMENTS) }
        button(tabs, Glyph.SETTINGS, 0f, -0.085f, 0.15f, tab == Tab.SETTINGS) { show(Tab.SETTINGS) }
        button(tabs, Glyph.EXIT, 0f, -0.255f, 0.15f) { host.exit() }
    }

    private fun show(next: Tab) {
        tab = next
        buildTabs()
        home.elements.clear()
        home.alpha = 0f
        buildHome()
    }

    private fun buildHome(): Unit = home.rebuild {
        when (tab) {
            Tab.APPS -> buildApps()
            Tab.ENVIRONMENTS -> buildEnvironments()
            Tab.SETTINGS -> buildSettings()
        }
    }

    private fun buildApps() {
        if (apps.isEmpty()) {
            label(home, "Loading apps…", 0f, 0f, 0.05f)
            return
        }
        val pages = apps.chunked(PER_PAGE)
        pageCount = pages.size
        page = page.coerceIn(0, pageCount - 1)
        pages.forEachIndexed { p, list ->
            list.forEachIndexed { i, app ->
                val (gx, gy) = slot(i)
                if (app.backTex == 0) {
                    app.backTex = Gl.texture(app.back)
                    app.frontTex = Gl.texture(app.front)
                }
                home.add(Element(gx, gy + 0.03f, 0.205f, 0.205f, Shaders.IMAGE).apply {
                    radius = 0.1025f
                    tex = app.backTex
                    front = app.frontTex
                    lift = 0.07f
                    hitPad = 0.03f
                    page = p
                    onClick = { open(app) }
                    onLong = { host.launchOnPhone(app.component) }
                })
                label(home, app.label, gx, gy - 0.115f, 0.037f, 550, 7.6f).page = p
            }
        }
        if (pageCount > 1) {
            val step = minOf(0.105f, 1.5f / pageCount)
            home.add(Element(0f, -0.60f, step * pageCount + 0.05f, 0.105f, Shaders.GLASS).apply { radius = 0.0525f; color = floatArrayOf(0f, 0f, 0f, 0f) })
            pages.forEachIndexed { p, list ->
                val x = (p - (pageCount - 1) / 2f) * step
                home.add(Element(x, -0.60f, step * 0.92f, 0.085f, Shaders.SOLID).apply {
                    radius = 0.0425f
                    color = floatArrayOf(1f, 1f, 1f, if (p == page) 0.3f else 0f)
                    onClick = { goTo(p) }
                })
                label(home, list.first().label.take(1).uppercase(Locale.getDefault()), x, -0.60f, 0.042f, 600).z = 0.005f
            }
        }
    }

    private fun goTo(target: Int) {
        if (pageCount <= 1) return
        val next = ((target % pageCount) + pageCount) % pageCount
        if (next == page) return
        if (target < 0) pageAnim = next + 1f
        else if (target >= pageCount) pageAnim = next - 1f
        page = next
        buildHome()
    }

    private fun buildEnvironments() {
        val names = listOf("Lake", "Moon", "Dunes", "Camera")
        for (i in 0..3) {
            val x = if (i % 2 == 0) -0.33f else 0.33f
            val y = if (i < 2) 0.27f else -0.22f
            val card = if (i < 3) Element(x, y, 0.6f, 0.375f, Shaders.IMAGE).apply { tex = thumbnails[i] }
            else Element(x, y, 0.6f, 0.375f, Shaders.GLASS).apply { color = floatArrayOf(0f, 0f, 0f, 0f) }
            card.radius = 0.06f
            card.lift = 0.05f
            card.onClick = {
                prefs.environment = i
                if (i != Environment.CAMERA) {
                    prefs.lastVirtualEnv = i
                    immersion = 0
                    environment.immersion = 0f
                }
                environment.select(i)
                statusText = ""
                host.settingsChanged()
                buildHome()
            }
            home.add(card)
            val selected = prefs.environment == i
            label(home, if (selected) "● ${names[i]}" else names[i], x, y - 0.125f, 0.045f, 650).apply { z = 0.01f; lift = 0.05f }
        }
        if (prefs.environment != Environment.CAMERA) return
        val y = -0.56f
        home.add(Element(0f, y, 1.26f, 0.14f, Shaders.GLASS).apply { radius = 0.07f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        label(home, "Blend", -0.57f, y, 0.042f, 600, align = -1f).z = 0.005f
        for ((k, name) in listOf("Lake", "Moon", "Dunes").withIndex()) {
            val x = -0.2f + k * 0.17f
            home.add(Element(x, y, 0.15f, 0.085f, Shaders.SOLID).apply {
                radius = 0.0425f
                color = floatArrayOf(1f, 1f, 1f, if (prefs.blendKind == k) 0.32f else 0.1f)
                hitPad = 0.01f
                onClick = {
                    prefs.blendKind = k
                    environment.immersionKind = k
                    if (immersion == 0) setImmersion(50)
                    buildHome()
                }
            })
            label(home, name, x, y, 0.036f, 600).z = 0.008f
        }
        for ((glyph, x, d) in listOf(Triple(Glyph.MINUS, 0.3f, -25), Triple(Glyph.PLUS, 0.55f, 25))) {
            home.add(Element(x, y, 0.095f, 0.095f, Shaders.SOLID).apply {
                radius = 0.0475f
                color = floatArrayOf(1f, 1f, 1f, 0.14f)
                hitPad = 0.012f
                onClick = { setImmersion(immersion + d); buildHome() }
            })
            home.add(Element(x, y, 0.048f, 0.048f, Shaders.IMAGE).apply { tex = text.glyph(glyph).id; z = 0.008f })
        }
        label(home, "$immersion%", 0.425f, y, 0.04f, 650).z = 0.005f
    }

    private fun setImmersion(percent: Int) {
        val next = percent.coerceIn(0, 100)
        if (prefs.environment != Environment.CAMERA) return
        if (immersion == 0 && next > 0) environment.immersionToward(deg(atan2(headNow[8], headNow[10])))
        immersion = next
        environment.immersionKind = prefs.blendKind
        environment.immersion = next / 100f
    }

    private fun buildSettings() {
        val w = 1.44f
        val rowH = 0.122f
        val rows = 9
        home.add(Element(0f, 0f, w, rows * rowH + 0.10f, Shaders.GLASS).apply { radius = 0.09f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        var index = 0
        fun rowY() = ((rows - 1) / 2f - index++) * rowH
        fun changed() {
            host.settingsChanged()
            buildHome()
        }
        fun toggle(title: String, value: Boolean, set: (Boolean) -> Unit) {
            val y = rowY()
            label(home, title, -w / 2 + 0.09f, y, 0.046f, align = -1f).z = 0.005f
            home.add(Element(w / 2 - 0.15f, y, 0.15f, 0.085f, Shaders.SOLID).apply {
                radius = 0.0425f
                color = if (value) floatArrayOf(0.2f, 0.78f, 0.35f, 1f) else floatArrayOf(1f, 1f, 1f, 0.18f)
                hitPad = 0.02f
                onClick = { set(!value); changed() }
            })
            home.add(Element(w / 2 - 0.15f + if (value) 0.0325f else -0.0325f, y, 0.07f, 0.07f, Shaders.SOLID).apply { radius = 0.035f; z = 0.01f })
        }
        fun stepper(title: String, value: String, change: (Int) -> Unit) {
            val y = rowY()
            label(home, title, -w / 2 + 0.09f, y, 0.046f, align = -1f).z = 0.005f
            for ((glyph, x, d) in listOf(Triple(Glyph.MINUS, w / 2 - 0.44f, -1), Triple(Glyph.PLUS, w / 2 - 0.12f, 1))) {
                home.add(Element(x, y, 0.1f, 0.1f, Shaders.SOLID).apply {
                    radius = 0.05f
                    color = floatArrayOf(1f, 1f, 1f, 0.14f)
                    hitPad = 0.012f
                    onClick = { change(d); changed() }
                })
                home.add(Element(x, y, 0.05f, 0.05f, Shaders.IMAGE).apply { tex = text.glyph(glyph).id; z = 0.008f })
            }
            label(home, value, w / 2 - 0.28f, y, 0.042f, 600).z = 0.005f
        }

        // Top sub-page selector: General | SM-R323 Optics
        val py = rowY()
        for ((p, name) in listOf("General", "Gear VR R323 Optics").withIndex()) {
            val x = if (p == 0) -0.34f else 0.34f
            home.add(Element(x, py, 0.60f, 0.09f, Shaders.SOLID).apply {
                radius = 0.045f
                color = floatArrayOf(1f, 1f, 1f, if (settingsPage == p) 0.30f else 0.10f)
                onClick = { settingsPage = p; buildHome() }
            })
            label(home, name, x, py, 0.042f, 650).z = 0.008f
        }

        if (settingsPage == 0) {
            toggle("Camera passthrough (X / LB+RB)", prefs.environment == Environment.CAMERA) { host.toggleCamera() }
            toggle("Gaze to select (dwell)", prefs.dwell) { prefs.dwell = it }
            toggle("VR headset view (stereo)", prefs.stereo) { prefs.stereo = it }
            toggle("Record demo video (1080p)", prefs.demo) { prefs.demo = it }
            stepper("Max windows", "${prefs.maxWindows}") {
                prefs.maxWindows += it
                if (prefs.maxWindows == 3) toast("3 windows may warm up the Kirin 970")
            }
            stepper("Stick speed", "${prefs.stickSpeed}%") { prefs.stickSpeed += it * 15 }
            stepper("Volume", host.volume(0)) { host.volume(it) }
            val by = rowY()
            home.add(Element(0f, by, 0.56f, 0.098f, Shaders.SOLID).apply {
                radius = 0.049f
                color = floatArrayOf(1f, 1f, 1f, 0.18f)
                onClick = { host.recenter() }
            })
            label(home, "Recenter view (Select)", 0f, by, 0.043f, 600).z = 0.008f
        } else {
            // Preset selector row
            val ry = rowY()
            for (p in 0..2) {
                val x = (p - 1) * 0.42f
                home.add(Element(x, ry, 0.39f, 0.088f, Shaders.SOLID).apply {
                    radius = 0.044f
                    color = floatArrayOf(1f, 1f, 1f, if (prefs.lensPreset == p) 0.32f else 0.10f)
                    onClick = {
                        prefs.applyLensPreset(p)
                        toast("Preset: ${Prefs.presetName(p)}")
                        changed()
                    }
                })
                label(home, Prefs.presetName(p), x, ry, 0.036f, 600).z = 0.008f
            }
            stepper("IPD (eye distance)", "${prefs.ipdMm} mm") { prefs.ipdMm += it }
            stepper("Screen–lens distance", "${prefs.lensMm} mm") { prefs.lensMm += it }
            stepper("Barrel k1", String.format(Locale.US, "%.2f", prefs.k1Pct / 100f)) { prefs.k1Pct += it * 2 }
            stepper("Barrel k2", String.format(Locale.US, "%.2f", prefs.k2Pct / 100f)) { prefs.k2Pct += it * 2 }
            stepper("Viewport scale", "${prefs.viewportScale}%") { prefs.viewportScale += it * 2 }
            stepper("Vertical offset", "${prefs.verticalOffsetMm} mm") { prefs.verticalOffsetMm += it }
            val by = rowY()
            home.add(Element(0f, by, 0.62f, 0.095f, Shaders.SOLID).apply {
                radius = 0.0475f
                color = floatArrayOf(1f, 1f, 1f, 0.18f)
                onClick = {
                    prefs.applyLensPreset(Prefs.PRESET_GEAR_VR_R323)
                    toast("Reset to Gear VR SM-R323")
                    changed()
                }
            })
            label(home, "Reset SM-R323 defaults", 0f, by, 0.042f, 600).z = 0.008f
        }
    }

    private fun refreshStatus() {
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        val camOn = prefs.environment == Environment.CAMERA
        val value = "$time  ·  ${thermal.batteryPercent}%  ·  ${thermal.batteryTemp.toInt()}°C  ·  ${if (camOn) "CAM ON" else "CAM OFF"}" +
            if (windows.isNotEmpty()) "|w" else ""
        if (value == statusText) return
        statusText = value
        status.rebuild {
            val hasWindows = windows.isNotEmpty()
            val yTop = if (hasWindows) 0.06f else 0f
            status.add(Element(-0.18f, yTop, 0.80f, 0.09f, Shaders.GLASS).apply {
                radius = 0.045f; color = floatArrayOf(0f, 0f, 0f, 0f); blocks = false
            })
            label(status, value.removeSuffix("|w"), -0.18f, yTop, 0.039f, 600).z = 0.005f

            // Quick camera passthrough toggle pill
            status.add(Element(0.42f, yTop, 0.34f, 0.09f, Shaders.SOLID).apply {
                radius = 0.045f
                color = if (camOn) floatArrayOf(0.20f, 0.78f, 0.35f, 0.85f) else floatArrayOf(1f, 1f, 1f, 0.22f)
                hitPad = 0.015f
                onClick = { host.toggleCamera() }
            })
            label(status, if (camOn) "Cam: ON" else "Cam: OFF", 0.42f, yTop, 0.038f, 650).z = 0.006f

            if (hasWindows) {
                status.add(Element(-0.15f, -0.055f, 0.52f, 0.095f, Shaders.GLASS).apply {
                    radius = 0.0475f; color = floatArrayOf(0f, 0f, 0f, 0f)
                    onClick = { setHome(false) }
                })
                label(status, "Open windows (${windows.size})", -0.15f, -0.055f, 0.038f, 600).z = 0.006f
                status.add(Element(0.27f, -0.055f, 0.28f, 0.095f, Shaders.GLASS).apply {
                    radius = 0.0475f; color = floatArrayOf(0f, 0f, 0f, 0f)
                    onClick = { gather() }
                })
                label(status, "Gather", 0.27f, -0.055f, 0.038f, 600).z = 0.006f
            }
        }
    }

    fun toast(message: String) {
        toastText = message
        toast.rebuild {
            val t = text.text(message, 600, 34f)
            val h = 0.04f * t.height / TextPainter.PX
            val w = h * t.width / t.height
            toast.add(Element(0f, 0f, w + 0.12f, 0.11f, Shaders.GLASS).apply { radius = 0.055f; color = floatArrayOf(0f, 0f, 0f, 0.2f); blocks = false })
            label(toast, message, 0f, 0f, 0.04f, 600, 34f).z = 0.006f
        }
        toast.targetYaw = rayYaw()
        toast.yaw = toast.targetYaw
        toast.visible = true
        toastUntil = SystemClock.uptimeMillis() + 3500
    }

    // ---------------------------------------------------------------- windows

    private fun open(app: AppEntry) {
        windows.firstOrNull { it.app === app }?.let {
            windows.remove(it)
            windows.add(it)
            it.movedByUser = false
            arrange()
            setHome(false)
            return
        }
        if (!app.isBuiltInBrowser && shell.service == null) {
            if (ShellClient.isReady()) {
                waiting = app
                host.reconnect()
                toast("Connecting for ${app.label}; it will open when ready")
            } else toast("Shizuku is off. Use Browser (No Shizuku) or start Shizuku")
            return
        }
        val cap = prefs.maxWindows.coerceIn(1, MAX_WINDOWS)
        if (windows.size >= cap) {
            toast("Max $cap window${if (cap == 1) "" else "s"} open. Close one or raise limit in Settings")
            return
        }
        val window = AppWindow(app, app.landscape || app.isBuiltInBrowser, shell, isBrowser = app.isBuiltInBrowser)
        windows.add(window)
        buildWindow(window)
        arrange()
        window.panel.settle()
        setHome(false)
        host.openWindow(window)
    }

    fun onShellReady() {
        val app = waiting ?: return
        waiting = null
        if (homeVisible) open(app)
    }

    private fun arrange() {
        val center = home.yaw
        fun yawOf(w: AppWindow) = deg(atan2(-w.panel.targetPos[0], -w.panel.targetPos[2]))
        val taken = windows.filter { it.movedByUser }.map(::yawOf).toMutableList()
        for (w in windows.asReversed()) {
            if (w.movedByUser) continue
            val yaw = center + (floatArrayOf(0f, 45f, -45f, 90f, -90f).firstOrNull { o -> taken.none { abs(angle(it - center - o)) < 38f } } ?: 0f)
            taken += yaw
            place(w, yaw, 0f, 2f)
        }
        focused = windows.lastOrNull()
    }

    private fun buildWindow(win: AppWindow): Unit = win.panel.rebuild {
        val p = win.panel
        val w = win.width
        val h = win.height
        p.add(Element(0f, -0.02f, w, h, Shaders.SHADOW).apply { radius = 0.06f; z = -0.02f; color = floatArrayOf(0f, 0f, 0f, 0.45f) })
        p.add(Element(0f, 0f, w, h, Shaders.GLASS).apply { radius = 0.055f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        p.add(Element(0f, 0.04f, 0.22f, 0.22f, Shaders.IMAGE).apply { radius = 0.11f; tex = win.app.backTex; front = win.app.frontTex })
        label(p, win.app.label, 0f, -0.14f, 0.045f, 600, 12f)
        p.add(Element(0f, 0f, w, h, Shaders.IMAGE).apply { radius = 0.055f; tex = win.tex; window = win; alpha = 0f; z = 0.001f })

        // Compact floating top bar for built-in WebView browser (no Shizuku needed).
        if (win.isBrowser) {
            val ty = h / 2 + 0.135f
            val barW = maxOf(w, 1.48f)
            p.add(Element(0f, ty, barW, 0.135f, Shaders.GLASS).apply { radius = 0.0675f; color = floatArrayOf(0f, 0f, 0f, 0.18f) })
            val left = -barW / 2 + 0.09f
            button(p, Glyph.BACK, left, ty, 0.105f, glass = true) { win.browser?.goBack() }
            button(p, Glyph.FORWARD, left + 0.115f, ty, 0.105f, glass = true) { win.browser?.goForward() }
            button(p, Glyph.ROTATE, left + 0.23f, ty, 0.105f, glass = true) { win.browser?.reload() }
            button(p, Glyph.HOME, left + 0.345f, ty, 0.105f, glass = true) { win.browser?.loadHome() }

            // Current site / home pill
            val urlX = left + 0.62f
            p.add(Element(urlX, ty, 0.38f, 0.088f, Shaders.SOLID).apply {
                radius = 0.044f
                color = floatArrayOf(1f, 1f, 1f, 0.14f)
                onClick = { win.browser?.loadHome() }
            })
            label(p, win.browserLabel, urlX, ty, 0.036f, 600, maxEm = 9f).z = 0.006f

            // Quick bookmark pills
            val right = barW / 2 - 0.11f
            for ((idx, pair) in listOf(
                "Wiki" to "https://en.wikipedia.org",
                "YT" to "https://m.youtube.com",
                "Google" to "https://www.google.com",
            ).withIndex()) {
                val px = right - idx * 0.165f
                p.add(Element(px, ty, 0.145f, 0.086f, Shaders.SOLID).apply {
                    radius = 0.043f
                    color = floatArrayOf(0.24f, 0.56f, 0.96f, 0.30f)
                    hitPad = 0.01f
                    onClick = { win.browser?.loadUrl(pair.second) }
                })
                label(p, pair.first, px, ty, 0.033f, 650).z = 0.006f
            }
        }

        val y = -h / 2 - 0.15f
        button(p, Glyph.NEAR, 0.475f, y, 0.115f, glass = true) { push(win, 1 / 1.4f) }
        button(p, Glyph.FAR, 0.61f, y, 0.115f, glass = true) { push(win, 1.4f) }
        button(p, Glyph.CLOSE, -0.745f, y, 0.115f, glass = true) { close(win) }
        button(p, Glyph.BACK, -0.61f, y, 0.115f, glass = true) { back(win) }
        button(p, Glyph.APPS, -0.475f, y, 0.115f, glass = true) { setHome(true) }
        button(p, Glyph.CINEMA, -0.34f, y, 0.115f, selected = cinema === win, glass = cinema !== win) { toggleCinema(win) }
        p.add(Element(0f, y, 0.23f, 0.026f, Shaders.SOLID).apply { radius = 0.013f; color = floatArrayOf(1f, 1f, 1f, 0.75f); grab = true; hitPad = 0.04f })
        button(p, Glyph.ROTATE, -0.205f, y, 0.115f, glass = true) { if (win.flip(true)) buildWindow(win) }
        button(p, Glyph.MINUS, 0.205f, y, 0.115f, glass = true) { resize(win, -0.12f) }
        button(p, Glyph.PLUS, 0.34f, y, 0.115f, glass = true) { resize(win, 0.12f) }
        p.add(Element(w / 2 + 0.026f, -h / 2 - 0.027f, 0.1f, 0.1f, Shaders.IMAGE).apply {
            tex = text.glyph(Glyph.CORNER).id
            color = floatArrayOf(1f, 1f, 1f, 0.85f)
            corner = true
            hitPad = 0.015f
            z = 0.01f
        })
    }

    private fun place(win: AppWindow, yaw: Float, pitch: Float, distance: Float) {
        val p = win.panel
        val dir = FloatArray(3)
        Panel.direction(yaw, pitch, dir)
        val d = distance.coerceIn(0.6f, MAX_DISTANCE)
        p.targetYaw = yaw
        p.targetPitch = pitch
        for (i in 0..2) p.targetPos[i] = eye[i] + dir[i] * d
        win.distance = d
        p.targetScale = (d / 2f).pow(0.85f)
    }

    private fun toggleCinema(win: AppWindow) {
        if (cinema === win) {
            exitCinema(true)
            buildWindow(win)
            return
        }
        exitCinema(true)
        val p = win.panel
        cinemaBack = floatArrayOf(
            p.targetPos[0], p.targetPos[1], p.targetPos[2], p.targetYaw, p.targetPitch, p.targetScale, win.distance,
            if (win.movedByUser) 1f else 0f,
        )
        cinema = win
        focused = win
        place(win, deg(atan2(headNow[8], headNow[10])), 3f, 4.5f)
        p.targetScale = (1.4f * win.distance / win.width).coerceIn(1f, 9f)
        environment.dim = 1f
        buildWindow(win)
        toast("Cinema mode. Press the screen button to exit")
    }

    private fun exitCinema(restore: Boolean) {
        val win = cinema ?: return
        cinema = null
        environment.dim = 0f
        if (!restore || win.closed) return
        val p = win.panel
        val s = cinemaBack
        for (i in 0..2) p.targetPos[i] = s[i]
        p.targetYaw = s[3]
        p.targetPitch = s[4]
        p.targetScale = s[5]
        win.distance = s[6]
        win.movedByUser = s[7] > 0f
        buildWindow(win)
    }

    private fun gather() {
        exitCinema(false)
        if (windows.isEmpty()) return
        val yaw = deg(atan2(headNow[8], headNow[10]))
        for (p in listOf(home, status)) { p.yaw = yaw; p.targetYaw = yaw }
        tabs.yaw = yaw + 29f; tabs.targetYaw = tabs.yaw
        windows.forEach { it.movedByUser = false }
        arrange()
        setHome(false)
        toast("Windows gathered in front of you")
    }

    private fun push(win: AppWindow, factor: Float) {
        val p = win.panel
        val to = FloatArray(3) { p.targetPos[it] - eye[it] }
        val d = hypot(hypot(to[0], to[1]), to[2]).coerceAtLeast(0.1f)
        win.movedByUser = true
        place(win, deg(atan2(-to[0], -to[2])), deg(asin((to[1] / d).coerceIn(-1f, 1f))), d * factor)
        showDistance(win)
    }

    private fun showDistance(win: AppWindow) {
        val text = String.format(Locale.getDefault(), "%.1f m", win.distance)
        if (text != toastText || !toast.visible) toast(text)
        toastUntil = SystemClock.uptimeMillis() + 1200
    }

    private fun resize(win: AppWindow, delta: Float) {
        win.size = (win.size + delta).coerceIn(0.5f, 2.5f)
        buildWindow(win)
    }

    /** Controller shortcut: LB/RB pull/push focused window (or flip launcher pages when on Home). */
    fun bumper(right: Boolean) {
        if (homeVisible) {
            if (tab == Tab.APPS) goTo(page + if (right) 1 else -1)
            return
        }
        val win = focused ?: return
        push(win, if (right) 1.25f else 1f / 1.25f)
    }

    /** Controller shortcut: LT/RT resize focused window smaller/larger. */
    fun triggerResize(larger: Boolean) {
        if (homeVisible) return
        val win = focused ?: return
        resize(win, if (larger) 0.12f else -0.12f)
    }

    /** Controller D-pad/right stick: scroll active app window or switch launcher pages. */
    fun onScroll(h: Float, v: Float) {
        val target = hit
        val win = target?.element?.window ?: if (!homeVisible) focused else null
        if (win != null && !homeVisible) {
            val u = if (target?.element?.window === win) target.x / win.width + 0.5f else 0.5f
            val vv = if (target?.element?.window === win) 0.5f - target.y / win.height else 0.5f
            win.scroll(u, vv, h, v)
        } else if (homeVisible && tab == Tab.APPS) {
            if (v < -0.1f || h > 0.1f) goTo(page + 1)
            else if (v > 0.1f || h < -0.1f) goTo(page - 1)
        }
    }

    fun close(win: AppWindow) {
        if (!windows.remove(win)) return
        if (cinema === win) exitCinema(false)
        if (pressed?.element?.window === win) pressed = null
        hit = null
        win.closed = true
        host.closeWindow(win)
        win.releaseTexture()
        arrange()
        if (windows.isEmpty()) setHome(true)
    }

    fun closeAll() {
        windows.toList().forEach(::close)
    }

    fun openWindows(): List<AppWindow> = windows.toList()

    fun onDisplayRotated(displayId: Int) {
        val win = windows.firstOrNull { it.displayId == displayId } ?: return
        if (win.flip(false)) buildWindow(win)
    }

    fun updateBrowserLabel(win: AppWindow, label: String) {
        if (win.closed || win.browserLabel == label) return
        win.browserLabel = label
        buildWindow(win)
    }

    private fun back(win: AppWindow) {
        if (win.isBrowser) {
            win.browser?.goBack()
            return
        }
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            shell.call { it.key(win.displayId, action, KeyEvent.KEYCODE_BACK, 0) }
    }

    private fun setHome(visible: Boolean) {
        homeVisible = visible || windows.isEmpty()
        if (homeVisible) {
            exitCinema(true)
            val yaw = rayYaw()
            if (abs(angle(yaw - home.yaw)) > 25f) {
                home.yaw = yaw; home.targetYaw = yaw
                tabs.yaw = yaw + 29f; tabs.targetYaw = tabs.yaw
                status.yaw = yaw; status.targetYaw = yaw
            }
            if (tab != Tab.APPS) show(Tab.APPS)
        }
    }

    /** B button NEVER exits VR on a single press: goes back in browser/app, or dismisses Home menu. */
    fun onBack() {
        val win = focused
        if (!homeVisible && win != null) {
            if (win.isBrowser) {
                if (win.browser?.goBack() != true) setHome(true)
            } else {
                back(win)
            }
            return
        }
        if (windows.isNotEmpty()) {
            setHome(false)
        } else {
            toast("Select the Exit icon on the left to leave VR")
        }
    }

    fun onHome() {
        if (windows.isNotEmpty()) setHome(!homeVisible)
    }

    fun onKey(action: Int, code: Int, meta: Int): Boolean {
        val win = focused ?: return false
        if (homeVisible) return false
        win.key(action, code, meta)
        return true
    }

    fun recentered() {
        val yaw = 0f
        for (p in listOf(home, status)) { p.yaw = yaw; p.targetYaw = yaw }
        tabs.yaw = yaw + 29f; tabs.targetYaw = tabs.yaw
        windows.forEach { it.movedByUser = false }
        arrange()
    }

    // ---------------------------------------------------------------- pointer

    private fun rayYaw() = deg(atan2(-ray[0], -ray[2]))

    fun setHeadMatrix(head: FloatArray) {
        head.copyInto(headNow)
    }

    fun setRay(x: Float, y: Float, z: Float, active: Boolean) {
        pointerActive = active
        ray[0] = x; ray[1] = y; ray[2] = z
    }

    /** true if the press landed on something. */
    fun press(): Boolean {
        if (isDown) return true
        val h = pick()
        hit = h
        pressed = h
        isDown = true
        downAt = SystemClock.uptimeMillis()
        longFired = false
        swiped = false
        val e = h?.element
        if (e?.window != null) {
            focused = e.window
            e.window!!.touchDown(h.x / e.w + 0.5f, 0.5f - h.y / e.h, false)
        }
        grabYaw = rayYaw()
        grabPitch = deg(asin(ray[1].coerceIn(-1f, 1f)))
        if (e?.grab == true) {
            windows.firstOrNull { it.panel === h.panel }?.let { focused = it }
            val to = FloatArray(3) { h.panel.pos[it] - eye[it] }
            grabDistance = hypot(hypot(to[0], to[1]), to[2]).coerceAtLeast(0.3f)
            grabYaw = angle(deg(atan2(-to[0], -to[2])) - grabYaw)
            grabPitch = deg(asin((to[1] / grabDistance).coerceIn(-1f, 1f))) - grabPitch
        }
        return e != null
    }

    private fun drag() {
        val p = pressed ?: return
        val e = p.element
        val win = e?.window
        when {
            win != null -> if (p.panel.intersect(eye, ray, tmp)) win.touchMove(tmp[0] / e.w + 0.5f, 0.5f - tmp[1] / e.h)
            e?.corner == true -> {
                val w = windows.firstOrNull { it.panel === p.panel } ?: return
                if (!p.panel.intersect(eye, ray, tmp)) return
                val nw = w.clampMeters((tmp[0] - 0.026f) * 2)
                val nh = w.clampMeters((-tmp[1] - 0.027f) * 2)
                val old = w.preview
                if (old == null || abs(old[0] - nw) > 0.004f || abs(old[1] - nh) > 0.004f) {
                    w.preview = floatArrayOf(nw, nh)
                    buildWindow(w)
                }
            }
            e?.grab == true -> {
                val w = windows.firstOrNull { it.panel === p.panel } ?: return
                w.movedByUser = true
                val pitch = deg(asin(ray[1].coerceIn(-1f, 1f)))
                place(w, rayYaw() + grabYaw, (pitch + grabPitch).coerceIn(-60f, 60f), grabDistance)
                showDistance(w)
            }
            p.panel === home && tab == Tab.APPS -> {
                val moved = angle(rayYaw() - grabYaw)
                if (!swiped && !longFired && abs(moved) > 6f) {
                    swiped = true
                    goTo(page + if (moved > 0) 1 else -1)
                }
            }
        }
        if (e?.onLong != null && !longFired && !swiped && SystemClock.uptimeMillis() - downAt > 800 && hit?.element === e) {
            longFired = true
            e.onLong?.invoke()
        }
    }

    fun release() {
        if (!isDown) return
        isDown = false
        val p = pressed
        pressed = null
        val e = p?.element ?: return
        if (e.window != null) e.window!!.touchUp()
        else if (e.corner) windows.firstOrNull { it.panel === p.panel }?.let { w ->
            w.preview?.let { (pw, ph) -> w.preview = null; w.resizeTo(pw, ph) }
            buildWindow(w)
        }
        else if (!longFired && !swiped && hit?.element === e) e.onClick?.invoke()
    }

    private fun panels(): List<Panel> = buildList {
        if (toast.alpha > 0.01f) add(toast)
        if (status.alpha > 0.01f) add(status)
        if (tabs.alpha > 0.01f) add(tabs)
        if (home.alpha > 0.01f) add(home)
        windows.sortedBy { w -> hypot(hypot(w.panel.pos[0], w.panel.pos[1]), w.panel.pos[2]) - if (w === focused) 0.3f else 0f }
            .forEach { add(it.panel) }
    }

    private fun pick(): Hit? {
        if (!pointerActive) return null
        for (panel in panels()) {
            if (!panel.visible || panel.alpha < 0.4f || !panel.intersect(eye, ray, tmp)) continue
            val (x, y, t) = tmp
            var blocked = false
            for (i in panel.elements.indices.reversed()) {
                val e = panel.elements[i]
                if (e.alpha < 0.4f || !(e.interactive || e.blocks)) continue
                if (abs(x - e.x) <= e.w / 2 + e.hitPad && abs(y - e.y) <= e.h / 2 + e.hitPad) {
                    if (e.interactive) return Hit(panel, e, x - e.x, y - e.y, t)
                    blocked = true
                }
            }
            if (blocked) return Hit(panel, null, x, y, t)
        }
        if (homeVisible && home.intersect(eye, ray, tmp) && abs(tmp[0]) < 0.95f && abs(tmp[1]) < 0.75f)
            return Hit(home, null, tmp[0], tmp[1], tmp[2])
        return null
    }

    private fun updateDwell(dt: Float) {
        val e = hit?.element
        if (!prefs.dwell || isDown || e == null || e.grab) {
            dwell = 0f
            dwellElement = e
            return
        }
        val still = ray[0] * dwellRay[0] + ray[1] * dwellRay[1] + ray[2] * dwellRay[2] > DWELL_COS
        if (e !== dwellElement || (e.window != null && !still)) {
            dwellElement = e
            ray.copyInto(dwellRay)
            dwell = 0f
            dwellSpent = false
        }
        if (dwellSpent) return
        dwell += dt / if (e.window != null) 1.5f else 1.1f
        if (dwell >= 1f) {
            dwell = 0f
            dwellSpent = true
            press()
            release()
            hit = pick()
            dwellElement = hit?.element
        }
    }

    // ---------------------------------------------------------------- frame

    fun update(dt: Float) {
        val now = SystemClock.uptimeMillis()
        val ease = 1f - exp(-dt * 9f)
        environment.update(dt)
        refreshStatus()
        if (toast.visible && now > toastUntil) toast.visible = false
        home.visible = homeVisible
        tabs.visible = home.visible
        status.visible = home.visible
        pageAnim += (page - pageAnim) * ease
        for (p in listOf(home, tabs, status, toast)) p.update(ease, eye)
        for (w in windows) {
            w.panel.visible = !homeVisible && (cinema == null || cinema === w)
            w.panel.update(if (isDown && pressed?.panel === w.panel) 1f - exp(-dt * 16f) else ease, eye)
            w.updateTexture()
            w.panel.elements.firstOrNull { it.window != null }?.let {
                it.alpha += ((if (w.hasFrame && w.hadContent) 1f else 0f) - it.alpha) * ease
            }
        }
        if (tab == Tab.APPS) layoutPages()

        hit = pick()
        if (isDown) drag()
        updateDwell(dt)
        val over = hit?.element
        for (p in panels()) for (e in p.elements) {
            val target = if (e === over && (e.onClick != null || e.grab)) 1f else 0f
            e.hover += (target - e.hover) * ease
            e.press += ((if (isDown && pressed?.element === e) 1f else 0f) - e.press) * ease
        }
    }

    private fun layoutPages() {
        var index = 0
        val spread = 1f + (1f - home.alpha) * 0.35f
        var previous: Element? = null
        for (e in home.elements) {
            if (e.page < 0) continue
            val (gx, gy) = slot(index / 2 % PER_PAGE)
            val offset = e.page - pageAnim
            e.x = gx * spread + offset * 1.7f
            e.y = gy * spread + if (index % 2 == 0) 0.03f else -0.115f
            e.alpha = (1f - abs(offset) * 1.4f).coerceIn(0f, 1f)
            if (index % 2 == 1) previous?.let { e.z = it.hover * 0.02f }
            previous = e
            index++
        }
    }

    fun draw(head: FloatArray, viewProj: FloatArray, tan: FloatArray) {
        environment.draw(head, tan)
        Matrix.transposeM(headInv, 0, head, 0)
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        for (program in arrayOf(quad, quadExternal)) {
            program.use()
            glUniformMatrix4fv(program["uViewProj"], 1, false, viewProj, 0)
            glUniformMatrix4fv(program["uHeadInv"], 1, false, headInv, 0)
            glUniform3fv(program["uEye"], 1, eye, 0)
            glUniform1i(program["uTex"], 1)
            glUniform1i(program["uEnv"], 0)
            glUniform1i(program["uCamera"], if (environment.isCamera) 1 else 0)
            glUniform2f(program["uCamTan"], Environment.CAM_TAN_X, Environment.CAM_TAN_Y)
            glUniform1f(program["uFade"], environment.fade)
        }
        Gl.bind(0, environment.texture)
        for (panel in panels().asReversed()) for (e in panel.elements) drawElement(panel, e)
        drawPointer()
    }

    private fun drawElement(panel: Panel, e: Element) {
        val alpha = e.alpha * panel.alpha
        if (alpha < 0.01f) return
        val program = if (e.window != null) quadExternal else quad
        program.use()
        val scale = 1f - e.press * 0.05f
        place(panel.matrix, e.x, e.y, e.z + e.lift * e.hover * 0.6f, scale)
        glUniformMatrix4fv(program["uModel"], 1, false, model, 0)
        glUniform1i(program["uMode"], e.mode)
        glUniform2f(program["uSize"], e.w, e.h)
        glUniform1f(program["uPad"], if (e.mode == Shaders.SHADOW) 0.14f else 0.006f)
        glUniform1f(program["uRadius"], e.radius)
        glUniform1f(program["uAlpha"], alpha)
        glUniform1f(program["uHover"], e.hover)
        glUniform4fv(program["uColor"], 1, e.color, 0)
        val h = hit
        if (h != null && h.element === e) glUniform2f(program["uHit"], h.x, h.y)
        if (e.window != null) {
            glUniformMatrix4fv(program["uTexM"], 1, false, e.window!!.texMatrix, 0)
            Gl.bind(1, e.tex, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        } else if (e.tex != 0) {
            Gl.bind(1, e.tex)
        }
        drawUnit()
        if (e.front != 0) {
            place(panel.matrix, e.x, e.y, e.z + 0.004f + e.lift * e.hover, scale * (1f + 0.05f * e.hover))
            glUniformMatrix4fv(program["uModel"], 1, false, model, 0)
            glUniform1f(program["uHover"], 0f)
            Gl.bind(1, e.front)
            drawUnit()
        }
    }

    private fun drawPointer() {
        if (!pointerActive) return
        val t = (hit?.t ?: 2f) * 0.97f
        billboard(ray, t)
        quad.use()
        glUniformMatrix4fv(quad["uModel"], 1, false, model, 0)
        glUniform1f(quad["uPad"], 0.004f)
        glUniform1f(quad["uHover"], 0f)
        glUniform1f(quad["uAlpha"], 1f)
        glUniform4f(quad["uColor"], 1f, 1f, 1f, 0.9f)
        val size = t * if (isDown) 0.010f else 0.014f
        glUniform1i(quad["uMode"], Shaders.SOLID)
        glUniform2f(quad["uSize"], size, size)
        glUniform1f(quad["uRadius"], size / 2)
        drawUnit()
        if (dwell > 0.12f) {
            glUniform1i(quad["uMode"], Shaders.RING)
            glUniform2f(quad["uSize"], t * 0.042f, t * 0.042f)
            glUniform1f(quad["uParam"], dwell)
            drawUnit()
        }
    }

    private fun billboard(dir: FloatArray, t: Float) {
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, dir[0] * t, dir[1] * t, dir[2] * t)
        Matrix.rotateM(model, 0, deg(atan2(-dir[0], -dir[2])), 0f, 1f, 0f)
        Matrix.rotateM(model, 0, deg(asin(dir[1].coerceIn(-1f, 1f))), 1f, 0f, 0f)
    }

    private fun place(panel: FloatArray, x: Float, y: Float, z: Float, scale: Float) {
        Matrix.translateM(model, 0, panel, 0, x, y, z)
        if (scale != 1f) Matrix.scaleM(model, 0, scale, scale, 1f)
    }

    private fun drawUnit() {
        glBindBuffer(GL_ARRAY_BUFFER, unit)
        glEnableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    companion object {
        const val PER_PAGE = 13
        const val MAX_WINDOWS = 3
        const val MAX_DISTANCE = 12f
        private val DWELL_COS = cos(rad(1.3f))

        fun slot(i: Int): Pair<Float, Float> = when {
            i < 4 -> (i - 1.5f) * 0.32f to 0.345f
            i < 9 -> (i - 6f) * 0.32f to 0f
            else -> (i - 10.5f) * 0.32f to -0.345f
        }

        private fun deg(r: Float) = (r * 180.0 / PI).toFloat()
        private fun rad(d: Float) = (d * PI / 180.0).toFloat()
        private fun angle(d: Float) = ((d + 540f) % 360f + 360f) % 360f - 180f
    }
}
