package com.github.damontecres.wholphin.leanback.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import kotlin.math.roundToInt

private val lightsCacheLock = Any()

@Volatile
private var cachedLightsWidth = 0

@Volatile
private var cachedLightsTile: Bitmap? = null

/** One seamless length of cable, rasterized once at the TV's density (safe off the main thread). Clip the last repeat at the bezel. */
internal fun christmasLights(density: Float): Bitmap {
    val width = (216 * density).roundToInt().coerceAtLeast(1)
    cachedLightsTile?.takeIf { cachedLightsWidth == width }?.let { return it }
    synchronized(lightsCacheLock) {
        cachedLightsTile?.takeIf { cachedLightsWidth == width }?.let { return it }
        val tile = renderChristmasLights(width)
        cachedLightsWidth = width
        cachedLightsTile = tile
        return tile
    }
}

private fun renderChristmasLights(width: Int): Bitmap {
    val scale = width / 216f
    val tile = createBitmap(width, (22 * scale).roundToInt().coerceAtLeast(1)).apply { this.density = Bitmap.DENSITY_NONE }
    val canvas = Canvas(tile)
    canvas.scale(scale, scale)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val cable =
        Path().apply {
            moveTo(0f, 0.5f)
            quadTo(108f, 7.5f, 216f, 0.5f)
        }
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 1.4f
    paint.color = 0xFF102220.toInt()
    canvas.drawPath(cable, paint)
    paint.strokeWidth = .5f
    paint.color = 0xFF528075.toInt()
    canvas.drawPath(cable, paint)
    paint.style = Paint.Style.FILL

    val glass =
        Path().apply {
            moveTo(-1.35f, 1.6f)
            cubicTo(-4.4f, 4f, -2.1f, 9.4f, 0f, 9.4f)
            cubicTo(2.1f, 9.4f, 4.4f, 4f, 1.35f, 1.6f)
            close()
        }
    val colors = intArrayOf(0xFF2245, 0xFFAE18, 0x04EC87, 0x229EFF)
    val tilts = floatArrayOf(12f, -7f, 5f, -13f, 7f, -4f, 14f, -9f)
    for (i in tilts.indices) {
        val t = (i + .5f) / tilts.size
        val rgb = colors[i % colors.size]
        canvas.withSave {
            translate(216f * t, .5f + 14f * t * (1 - t))
            rotate(tilts[i])
            paint.shader =
                RadialGradient(
                    0f,
                    5f,
                    12f,
                    intArrayOf(0xD0000000.toInt() or rgb, 0x48000000 or rgb, rgb),
                    floatArrayOf(0f, .4f, 1f),
                    Shader.TileMode.CLAMP,
                )
            drawCircle(0f, 5f, 12f, paint)
            paint.shader =
                RadialGradient(
                    -.6f,
                    5.4f,
                    4.4f,
                    intArrayOf(0xFFFFFDE3.toInt(), 0xFF000000.toInt() or rgb, 0xFF000000.toInt() or ((rgb shr 1) and 0x7F7F7F)),
                    floatArrayOf(0f, .58f, 1f),
                    Shader.TileMode.CLAMP,
                )
            drawPath(glass, paint)
            paint.shader = null
            paint.color = 0xF0FFFFFF.toInt()
            drawOval(-1.8f, 3f, -.6f, 5.7f, paint)
            paint.color = 0xFF1C4038.toInt()
            drawRoundRect(-1.9f, -.6f, 1.9f, 2.2f, .6f, .6f, paint)
            paint.color = 0xFFBBA66C.toInt()
            drawRect(-1.6f, 1.2f, 1.6f, 2f, paint)
        }
    }
    return tile
}
