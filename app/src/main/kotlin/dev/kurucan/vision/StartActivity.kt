package dev.kurucan.vision

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import rikka.shizuku.Shizuku

/** Setup screen tuned for Huawei Mate 10 (EMUI 12 / API 29) + Gear VR SM-R323. */
class StartActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout
    private var urlInput: EditText? = null

    private var pendingStereo = true
    private val camPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            prefs.environment = prefs.lastVirtualEnv
            Toast.makeText(this, "Camera passthrough disabled; starting in virtual environment", Toast.LENGTH_SHORT).show()
        }
        launch(pendingStereo)
    }

    private val binderReady = Shizuku.OnBinderReceivedListener { runOnUiThread(::render) }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread(::render) }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread(::render) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        prefs = Prefs(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(ScrollView(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF1F2B40.toInt(), 0xFF3E4560.toInt(), 0xFF6B5364.toInt()),
            )
            isFillViewport = true
            addView(list, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { _, insets ->
                val top: Int
                val bottom: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars())
                    top = bars.top
                    bottom = bars.bottom
                } else {
                    @Suppress("DEPRECATION")
                    top = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    bottom = insets.systemWindowInsetBottom
                }
                list.setPadding(dp(20), top + dp(28), dp(20), bottom + dp(20))
                insets
            }
        })
        Shizuku.addBinderReceivedListenerSticky(binderReady)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permission)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReady)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permission)
        super.onDestroy()
    }

    private fun render() {
        list.removeAllViews()
        list.addView(label("Vision · Mate 10", 34f, 700))
        list.addView(label("3DoF spatial apps for Gear VR SM-R323 (EMUI 12 / API 29).", 15f, 400, 0.78f).apply {
            setPadding(0, dp(6), 0, dp(20))
        })

        card {
            addView(label("Built-in Browser (No Shizuku)", 18f, 650))
            addView(label("Browse websites and watch YouTube right inside VR without Shizuku or ADB. Leave blank for the quick-bookmark grid.", 14f, 400, 0.8f).apply {
                setPadding(0, dp(6), 0, dp(8))
            })
            val urlBox = EditText(this@StartActivity).apply {
                hint = "Home grid (or e.g. youtube.com)"
                setText(prefs.browserStartUrl)
                setTextColor(Color.WHITE)
                setHintTextColor(0x99FFFFFF.toInt())
                textSize = 15f
                isSingleLine = true
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(0x22FFFFFF)
                    setStroke(dp(1), 0x33FFFFFF)
                }
                setOnFocusChangeListener { _, _ -> prefs.browserStartUrl = text.toString() }
            }
            urlInput = urlBox
            addView(urlBox, params(bottom = 8))
            val quickRow = LinearLayout(this@StartActivity).apply { orientation = LinearLayout.HORIZONTAL }
            for ((name, url) in listOf("Home" to "", "YouTube" to "https://m.youtube.com", "Google" to "https://www.google.com", "Wiki" to "https://en.wikipedia.org")) {
                val chip = label(name, 13f, 600).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(0x334DA3FF)
                    }
                    isClickable = true
                    setOnClickListener {
                        prefs.browserStartUrl = url
                        urlBox.setText(url)
                        Toast.makeText(this@StartActivity, "Start URL: $name", Toast.LENGTH_SHORT).show()
                    }
                }
                quickRow.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
            }
            addView(quickRow, params(top = 2))
        }

        card {
            val state = ShellClient.state(this@StartActivity)
            addView(label("Other Android apps (Shizuku — optional)", 18f, 650))
            val (message, action) = when (state) {
                ShellClient.State.NOT_INSTALLED -> "Opening apps inside VR requires Shizuku (no root needed)." to "Install Shizuku"
                ShellClient.State.NOT_RUNNING -> "Shizuku is installed but not running. On EMUI 12 / Android 10, start it via USB adb: adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh" to "Open Shizuku"
                ShellClient.State.NO_PERMISSION -> "Shizuku is running. Grant Vision permission to create virtual displays." to "Grant permission"
                ShellClient.State.READY -> "Ready. Apps will open as floating 3D windows (default max: ${prefs.maxWindows})." to null
            }
            addView(label(message, 14f, 400, 0.82f).apply { setPadding(0, dp(6), 0, 0) })
            if (action != null) addView(button(action, false) { resolve(state) }, params(top = 12))
        }

        card {
            addView(label("Camera & Performance", 18f, 650))
            addView(label("720p rear passthrough is ON by default. Toggle it OFF anytime in VR with X or LB+RB to fade to Lake and reduce heat.", 14f, 400, 0.8f).apply {
                setPadding(0, dp(6), 0, dp(6))
            })
            addView(toggle("Start with camera passthrough (720p)", prefs.environment == Environment.CAMERA) {
                prefs.environment = if (it) Environment.CAMERA else prefs.lastVirtualEnv
            })
            addView(toggle("Gaze dwell to select (optional)", prefs.dwell) { prefs.dwell = it })
            addView(toggle("Record demo video (1080p)", prefs.demo) { prefs.demo = it })
        }

        card {
            addView(label("Gear VR SM-R323 Optics", 18f, 650))
            addView(label(
                "Preset: ${Prefs.presetName(prefs.lensPreset)}  ·  IPD ${prefs.ipdMm} mm  ·  Lens ${prefs.lensMm} mm\n" +
                    "k1=${"%.2f".format(prefs.k1Pct / 100f)}  k2=${"%.2f".format(prefs.k2Pct / 100f)}  Scale ${prefs.viewportScale}%  Y-offset ${prefs.verticalOffsetMm} mm\n" +
                    "Fine-tune live inside VR: Settings → Gear VR R323 Optics.",
                14f, 400, 0.82f,
            ).apply { setPadding(0, dp(6), 0, dp(6)) })
            addView(button("Reset SM-R323 Defaults", false) {
                prefs.applyLensPreset(Prefs.PRESET_GEAR_VR_R323)
                render()
            }, params(top = 8))
        }

        card {
            addView(label("Bluetooth Controller Mapping", 18f, 650))
            addView(label(
                "• Left Stick / Head Gaze: Aim cursor\n" +
                    "• A / Vol Up / Left Click: Click & hold-drag\n" +
                    "• B: Back in browser/app or dismiss menu (never exits VR)\n" +
                    "• X or LB+RB: Quick-toggle Camera ON/OFF\n" +
                    "• Y / Start: Toggle Home / Apps\n" +
                    "• Select / L3 / R3: Recenter view\n" +
                    "• LB / RB: Pull/Push window (or page prev/next)\n" +
                    "• LT / RT: Resize window smaller / larger\n" +
                    "• Right Stick / D-Pad: Scroll app",
                13.5f, 400, 0.84f,
            ).apply { setPadding(0, dp(6), 0, 0) })
        }

        card {
            addView(label("EMUI 12 Tip", 18f, 650))
            addView(label("Set Vision & Shizuku to “Manage manually” in Battery → App launch so EMUI 12 doesn't kill virtual displays.", 14f, 400, 0.8f).apply {
                setPadding(0, dp(6), 0, 0)
            })
            addView(button("App Battery Settings", false) {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                    )
                }
            }, params(top = 10))
        }

        list.addView(button("Start VR (SM-R323)", true) { enter(true) }, params(top = 8))
        list.addView(button("Preview without headset", false) { enter(false) }, params(top = 10))
        list.addView(label("Mount Mate 10 passively in Gear VR SM-R323 (no USB plug needed).", 13f, 400, 0.7f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
    }

    private fun enter(stereo: Boolean) {
        urlInput?.let { prefs.browserStartUrl = it.text.toString() }
        if (prefs.environment == Environment.CAMERA && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingStereo = stereo
            camPermission.launch(Manifest.permission.CAMERA)
        } else {
            launch(stereo)
        }
    }

    private fun launch(stereo: Boolean) {
        prefs.stereo = stereo
        startActivity(Intent(this, VrActivity::class.java).putExtra("stereo", stereo))
    }

    private fun resolve(state: ShellClient.State) {
        val opened = runCatching {
            when (state) {
                ShellClient.State.NOT_INSTALLED ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases")))
                ShellClient.State.NOT_RUNNING ->
                    startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                ShellClient.State.NO_PERMISSION ->
                    if (Shizuku.shouldShowRequestPermissionRationale()) startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                    else Shizuku.requestPermission(1)
                ShellClient.State.READY -> Unit
            }
        }
        if (opened.isFailure) Toast.makeText(this, "Couldn't open Shizuku", Toast.LENGTH_SHORT).show()
    }

    private fun card(build: LinearLayout.() -> Unit) {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0x26FFFFFF)
                setStroke(dp(1), 0x33FFFFFF)
            }
            build()
        }
        list.addView(view, params(bottom = 12))
    }

    private fun label(value: String, size: Float, weight: Int, alpha: Float = 1f) = TextView(this).apply {
        text = value
        textSize = size
        typeface = resources.getFont(R.font.inter)
        fontVariationSettings = "'wght' $weight"
        setTextColor(Color.argb((alpha * 255).toInt(), 255, 255, 255))
        setLineSpacing(0f, 1.15f)
    }

    private fun button(value: String, primary: Boolean, action: () -> Unit): View = label(value, 16f, 600).apply {
        gravity = Gravity.CENTER
        minHeight = dp(50)
        if (primary) setTextColor(0xFF1C2433.toInt())
        val shape = GradientDrawable().apply {
            cornerRadius = dp(25).toFloat()
            setColor(if (primary) Color.WHITE else 0x33FFFFFF)
        }
        background = RippleDrawable(ColorStateList.valueOf(0x33000000), shape, null)
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private fun toggle(title: String, value: Boolean, change: (Boolean) -> Unit): View = Switch(this).apply {
        text = title
        textSize = 15f
        typeface = resources.getFont(R.font.inter)
        setTextColor(Color.WHITE)
        minHeight = dp(48)
        isChecked = value
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0xFF34C759.toInt(), 0x88FFFFFF.toInt()),
        )
        setOnCheckedChangeListener { _, checked -> change(checked) }
    }

    private fun params(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(top), 0, dp(bottom)) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
