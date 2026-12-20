package dev.kurucan.vision

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import java.text.Collator
import java.util.Locale

class AppEntry(
    val label: String,
    val component: String,
    val landscape: Boolean,
    /** Two layers: the front layer lifts forward when gazed at. */
    val back: Bitmap,
    val front: Bitmap,
    val isBuiltInBrowser: Boolean = false,
) {
    var backTex = 0
    var frontTex = 0
}

object AppRepository {
    private const val SIZE = 168
    const val BROWSER_COMPONENT = "vision.internal/browser"
    private val LANDSCAPE = setOf(
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
    )

    fun builtInBrowser(): AppEntry {
        val back = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val bc = Canvas(back)
        val grad = android.graphics.LinearGradient(
            0f, 0f, SIZE.toFloat(), SIZE.toFloat(),
            0xFF2B6CB0.toInt(), 0xFF0F172A.toInt(), android.graphics.Shader.TileMode.CLAMP,
        )
        bc.drawRect(0f, 0f, SIZE.toFloat(), SIZE.toFloat(), android.graphics.Paint().apply { shader = grad })

        val front = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val fc = Canvas(front)
        val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 7f
        }
        val cx = SIZE / 2f
        val cy = SIZE / 2f
        val r = SIZE * 0.27f
        fc.drawCircle(cx, cy, r, stroke)
        fc.drawOval(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r, stroke)
        fc.drawLine(cx - r, cy, cx + r, cy, stroke)
        fc.drawLine(cx - r * 0.85f, cy - r * 0.45f, cx + r * 0.85f, cy - r * 0.45f, stroke)
        fc.drawLine(cx - r * 0.85f, cy + r * 0.45f, cx + r * 0.85f, cy + r * 0.45f, stroke)

        return AppEntry(
            label = "Browser (No Shizuku)",
            component = BROWSER_COMPONENT,
            landscape = true,
            back = back,
            front = front,
            isBuiltInBrowser = true,
        )
    }

    fun load(context: Context): List<AppEntry> {
        val browser = builtInBrowser()
        val installed = runCatching {
            val launcher = context.getSystemService(LauncherApps::class.java)
            val collator = Collator.getInstance(Locale.getDefault())
            launcher.getActivityList(null, Process.myUserHandle())
                .filter { it.componentName.packageName != context.packageName }
                .mapNotNull { info ->
                    runCatching {
                        val (back, front) = layers(info.getIcon(0) ?: context.packageManager.defaultActivityIcon)
                        AppEntry(
                            info.label?.toString() ?: info.componentName.packageName,
                            info.componentName.flattenToString(),
                            info.activityInfo.screenOrientation in LANDSCAPE,
                            back,
                            front,
                        )
                    }.getOrNull()
                }
                .sortedWith { a, b -> collator.compare(a.label, b.label) }
        }.getOrElse {
            android.util.Log.e("Vision", "Failed to load installed apps", it)
            emptyList()
        }
        return listOf(browser) + installed
    }

    private fun layers(icon: Drawable): Pair<Bitmap, Bitmap> {
        if (icon is AdaptiveIconDrawable) {
            // Adaptive icon layers are 108 units; the visible area is the central 72 units.
            val pad = SIZE / 4
            val back = render(icon.background ?: ColorDrawable(Color.WHITE), -pad, SIZE + pad)
            return back to render(icon.foreground, -pad, SIZE + pad)
        }
        val inset = SIZE / 6
        return render(ColorDrawable(0xFFF2F3F6.toInt()), 0, SIZE) to render(icon, inset, SIZE - inset)
    }

    private fun render(drawable: Drawable?, from: Int, to: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        drawable?.setBounds(from, from, to, to)
        drawable?.draw(Canvas(bitmap))
        return bitmap
    }
}
