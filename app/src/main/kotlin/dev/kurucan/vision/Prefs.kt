package dev.kurucan.vision

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** The app's own preferences; system settings are never touched. */
class Prefs(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("vision", Context.MODE_PRIVATE)

    var stereo by bool("stereo", true)
    var dwell by bool("dwell", false)
    /** Rear camera passthrough enabled by default on Mate 10 + Gear VR SM-R323. */
    var environment by int("environment", Environment.CAMERA, 0..3)
    /** Last non-camera virtual environment to fade into when passthrough is toggled OFF (0 Lake, 1 Moon, 2 Dunes). */
    var lastVirtualEnv by int("lastVirtualEnv", 0, 0..2)
    /** Virtual environment blended into the real world (0 Lake, 1 Moon, 2 Dunes). */
    var blendKind by int("blendKind", 0, 0..2)
    /** When on, a flat (undistorted) demo video is recorded during the VR session. */
    var demo by bool("demo", false)
    /** Default 2 windows for Kirin 970 / 4 GB RAM smoothness; user can set 1–3. */
    var maxWindows by int("maxWindows", 2, 1..3)
    /** Bluetooth controller analog cursor sensitivity (%). */
    var stickSpeed by int("stickSpeed", 100, 50..200)

    /** Optics preset: 0 = Gear VR SM-R323 (default), 1 = Cardboard v2, 2 = Flat / No distortion. */
    var lensPreset by int("lensPreset", PRESET_GEAR_VR_R323, 0..2)
    var ipdMm by int("ipd", 63, 54..74)
    /** Screen-to-lens distance in mm; smaller value = wider FOV. SM-R323 ~38 mm (~101° FOV). */
    var lensMm by int("lens", 38, 28..60)
    /** Barrel distortion coefficient k1 * 100. SM-R323 default: 0.28. */
    var k1Pct by int("k1Pct", 28, 0..80)
    /** Barrel distortion coefficient k2 * 100. SM-R323 default: 0.24. */
    var k2Pct by int("k2Pct", 24, 0..80)
    /** Viewport scale (%) to trim edges or zoom slightly inside the SM-R323. */
    var viewportScale by int("viewportScale", 100, 75..125)
    /** Vertical optical center offset (mm) for aligning the Mate 10 inside the passive holder. */
    var verticalOffsetMm by int("verticalOffsetMm", 0, -12..12)

    /** Built-in WebView browser start URL (empty or "home" shows the VR bookmark grid). */
    var browserStartUrl: String
        get() = store.getString("browserStartUrl", "") ?: ""
        set(value) { store.edit().putString("browserStartUrl", value.trim()).apply() }

    fun applyLensPreset(preset: Int) {
        lensPreset = preset
        when (preset) {
            PRESET_GEAR_VR_R323 -> {
                lensMm = 38
                k1Pct = 28
                k2Pct = 24
                viewportScale = 100
                verticalOffsetMm = 0
            }
            PRESET_CARDBOARD_V2 -> {
                lensMm = 42
                k1Pct = 44
                k2Pct = 16
                viewportScale = 100
                verticalOffsetMm = 0
            }
            PRESET_FLAT -> {
                lensMm = 45
                k1Pct = 0
                k2Pct = 0
                viewportScale = 100
                verticalOffsetMm = 0
            }
        }
    }

    private fun bool(key: String, default: Boolean) = object : ReadWriteProperty<Prefs, Boolean> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getBoolean(key, default)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Boolean) =
            store.edit().putBoolean(key, value).apply()
    }

    private fun int(key: String, default: Int, range: IntRange) = object : ReadWriteProperty<Prefs, Int> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getInt(key, default).coerceIn(range)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Int) =
            store.edit().putInt(key, value.coerceIn(range)).apply()
    }

    companion object {
        const val PRESET_GEAR_VR_R323 = 0
        const val PRESET_CARDBOARD_V2 = 1
        const val PRESET_FLAT = 2

        fun presetName(preset: Int) = when (preset) {
            PRESET_GEAR_VR_R323 -> "Gear VR R323"
            PRESET_CARDBOARD_V2 -> "Cardboard v2"
            else -> "Flat"
        }
    }
}
