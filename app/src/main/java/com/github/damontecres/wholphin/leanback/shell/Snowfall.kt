package com.github.damontecres.wholphin.leanback.shell

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Small drifting clumps in the distance, tumbling branched crystals close to the viewer. */
internal class Snowfall(
    private val width: Int,
    private val height: Int,
    private val density: Float,
    textures: Textures = warmTextures(),
) {
    internal class Textures(
        val clumps: Array<Bitmap>,
        val crystals: Array<Bitmap>,
    )

    private class Flake(
        val image: Bitmap,
        val x: Float,
        val startY: Float,
        val size: Float,
        val speed: Float,
        val sway: Float,
        val frequency: Float,
        val phase: Double,
        val spin: Float,
        val opacity: Float,
    )

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val flakes: Array<Flake>

    init {
        val random = Random(1225)
        val count = (width / density * (height / density) / 6200f).roundToInt().coerceIn(24, 108)
        flakes =
            Array(count) { i ->
                // Bias toward small flakes. Stratify the starting heights so there are no empty bands.
                val depth = random.nextFloat().let { it * it }
                val crystal = depth > .48f
                val images = if (crystal) textures.crystals else textures.clumps
                Flake(
                    image = images.random(random),
                    x = random.nextFloat() * width,
                    startY = (i + random.nextFloat()) / count,
                    size = (2.2f + 8.5f * depth + random.nextFloat()) * density,
                    speed = (17f + 35f * depth + 10f * random.nextFloat()) * density,
                    sway = (4f + 12f * depth + 6f * random.nextFloat()) * density,
                    frequency = .55f + random.nextFloat() * .85f,
                    phase = random.nextDouble() * 2 * PI,
                    spin = random.nextFloat() * 52f - 26f,
                    opacity = 95f + 105f * depth + 35f * random.nextFloat(),
                )
            }
    }

    fun draw(
        canvas: Canvas,
        seconds: Double,
    ) {
        val breeze = (sin(seconds * .38) * 16 + sin(seconds * .17) * 23).toFloat() * density
        for (flake in flakes) {
            val phase = seconds * flake.frequency + flake.phase
            val drift = sin(phase).toFloat()
            val flutter = sin(phase * 1.7).toFloat()
            val x = flake.x + breeze + flake.sway * drift
            // Wrap beyond the screen edge, including enough clearance for the vertical flutter.
            val travel = height + 2 * flake.size
            val y =
                ((flake.startY + seconds * flake.speed / travel) % 1.0 * travel).toFloat() -
                    flake.size + flutter * flake.size * .25f
            val scale = flake.size / flake.image.width
            paint.alpha = (flake.opacity * (.88f + .12f * flutter)).roundToInt()
            canvas.withSave {
                translate(x, y)
                rotate(((seconds * flake.spin + flake.phase * 57.3) % 360).toFloat() + drift * 20f)
                scale(scale * (.82f + .18f * flutter), scale)
                drawBitmap(flake.image, -flake.image.width / 2f, -flake.image.height / 2f, paint)
            }
        }
    }

    internal companion object {
        private val textureLock = Any()

        @Volatile
        private var cachedTextures: Textures? = null

        /** Synthesize and cache the reusable flake textures off the main thread. */
        fun warmTextures(): Textures {
            cachedTextures?.let { return it }
            synchronized(textureLock) {
                cachedTextures?.let { return it }
                val built =
                    Textures(
                        clumps = Array(3) { texture(it, false) },
                        crystals = Array(3) { texture(it, true) },
                    )
                cachedTextures = built
                return built
            }
        }

        /** Build a [Snowfall] instance (including flake textures) off the main thread. */
        fun create(
            width: Int,
            height: Int,
            density: Float,
        ): Snowfall = Snowfall(width, height, density, warmTextures())

        private fun texture(
            variant: Int,
            crystal: Boolean,
        ): Bitmap {
            val bitmap = createBitmap(48, 48).apply { density = Bitmap.DENSITY_NONE }
            val canvas = Canvas(bitmap)
            canvas.translate(24f, 24f)
            val stroke =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFF1FAFF.toInt()
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeWidth = if (crystal) 3.2f else 9f
                    maskFilter = BlurMaskFilter(if (crystal) .65f else 3.5f, BlurMaskFilter.Blur.NORMAL)
                }
            val random = Random(variant)
            repeat(6) {
                val length = if (crystal) 18f + random.nextFloat() * 3f else 5f + random.nextFloat() * 11f
                val arm =
                    Path().apply {
                        moveTo(0f, 0f)
                        lineTo(0f, -length)
                        if (crystal) {
                            val fork = 9f + variant * 1.5f
                            moveTo(-5f, -fork - 5f)
                            lineTo(0f, -fork)
                            lineTo(5f, -fork - 5f)
                            if (variant == 2) {
                                moveTo(-3f, -8f)
                                lineTo(0f, -5f)
                                lineTo(3f, -8f)
                            }
                        }
                    }
                canvas.drawPath(arm, stroke)
                canvas.rotate(60f)
            }
            return bitmap
        }
    }
}
