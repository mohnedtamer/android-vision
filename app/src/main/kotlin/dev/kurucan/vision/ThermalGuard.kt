package dev.kurucan.vision

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File

/**
 * Thermal protection tuned for API 29 / EMUI 12 (Huawei Mate 10 / Kirin 970).
 * Uses battery temperature as the primary reliable signal (since EMUI 12's thermal
 * status listener may stay at THERMAL_STATUS_NONE), plus PowerManager thermal status
 * when available, with a periodic 5s poll safety net.
 */
class ThermalGuard(private val context: Context, private val onChange: (Level) -> Unit) {
    enum class Level { COOL, WARM, HOT, CRITICAL }

    private val power = context.getSystemService(PowerManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var status = PowerManager.THERMAL_STATUS_NONE
    private var listenerRegistered = false
    private var started = false

    @Volatile var batteryTemp = 0f; private set
    @Volatile var batteryPercent = -1; private set
    var level = Level.COOL; private set

    private val listener = PowerManager.OnThermalStatusChangedListener {
        status = it
        evaluate()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent) = readBattery(i)
    }

    private val pollTask = object : Runnable {
        override fun run() {
            if (!started) return
            runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::readBattery)
            }
            main.postDelayed(this, POLL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        runCatching {
            power?.addThermalStatusListener(context.mainExecutor, listener)
            listenerRegistered = true
        }.onFailure { Log.w("Vision", "thermal listener unavailable", it) }

        runCatching {
            context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::readBattery)
        }
        main.postDelayed(pollTask, POLL_MS)
    }

    fun stop() {
        started = false
        main.removeCallbacks(pollTask)
        if (listenerRegistered) {
            runCatching { power?.removeThermalStatusListener(listener) }
            listenerRegistered = false
        }
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun readBattery(i: Intent) {
        val raw = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        batteryTemp = if (raw > 0f) raw else readSysfsTemp()
        batteryPercent = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 /
            i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        evaluate()
    }

    /** Optional sysfs fallback if battery temperature is unavailable; guarded for SELinux. */
    private fun readSysfsTemp(): Float {
        return runCatching {
            val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: return 0f
            var maxTemp = 0f
            for (z in zones) {
                val t = File(z, "temp").takeIf { it.canRead() }?.readText()?.trim()?.toFloatOrNull() ?: continue
                val c = if (t > 200f) t / 1000f else t
                if (c in 15f..110f && c > maxTemp) maxTemp = c
            }
            maxTemp
        }.getOrDefault(0f)
    }

    private fun evaluate() {
        val next = classify(status, batteryTemp, level)
        if (next != level) {
            level = next
            onChange(next)
        }
    }

    companion object {
        private const val POLL_MS = 5000L

        /** [current] is for hysteresis: a level doesn't drop until 1.5 degrees below its threshold. */
        fun classify(status: Int, temp: Float, current: Level): Level {
            fun over(limit: Float, l: Level) = temp >= if (current >= l) limit - 1.5f else limit
            return when {
                status >= PowerManager.THERMAL_STATUS_CRITICAL || over(47f, Level.CRITICAL) -> Level.CRITICAL
                status >= PowerManager.THERMAL_STATUS_SEVERE || over(43f, Level.HOT) -> Level.HOT
                status >= PowerManager.THERMAL_STATUS_MODERATE || over(39f, Level.WARM) -> Level.WARM
                else -> Level.COOL
            }
        }
    }
}
