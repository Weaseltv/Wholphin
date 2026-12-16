package com.github.damontecres.wholphin.leanback.widget.card

import android.graphics.Bitmap
import android.graphics.Color
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

/** Jellyfin's BlurHash, rendered once at preview size. No secondary network/image request. */
internal object PosterPreview {
    private const val BASE83 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#$%*+,-.:;=?@[]^_{|}~"
    private const val SIZE = 16
    private val cache = LruCache<String, Bitmap>(160)
    private val dispatcher = Dispatchers.Default.limitedParallelism(2)
    private val cosine = Array(9) { i -> FloatArray(SIZE) { x -> cos(PI * x * i / SIZE).toFloat() } }

    fun cached(hash: String): Bitmap? = cache.get(hash)

    suspend fun decode(hash: String): Bitmap? =
        withContext(dispatcher) {
            cached(hash) ?: render(hash)?.also { cache.put(hash, it) }
        }

    private fun render(hash: String): Bitmap? {
        if (hash.length !in 6..166 || hash.any { it !in BASE83 }) return null

        fun read(
            offset: Int,
            size: Int,
        ): Int {
            var result = 0
            for (i in offset until offset + size) result = result * 83 + BASE83.indexOf(hash[i])
            return result
        }
        val flag = read(0, 1)
        val nx = flag % 9 + 1
        val ny = flag / 9 + 1
        if (ny > 9 || hash.length != 4 + 2 * nx * ny) return null
        val scale = (read(1, 1) + 1) / 166f

        fun ac(value: Int): Float {
            val v = (value - 9) / 9f
            return v * abs(v) * scale
        }

        fun linear(value: Int): Float {
            val v = value / 255f
            return if (v <= .04045f) v / 12.92f else ((v + .055f) / 1.055f).pow(2.4f)
        }

        fun srgb(value: Float): Int {
            val v = value.coerceIn(0f, 1f)
            return ((if (v <= .0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - .055f) * 255f).roundToInt()
        }
        val dc = read(2, 4)
        val coefficients =
            Array(nx * ny) { i ->
                if (i == 0) {
                    floatArrayOf(linear(Color.red(dc)), linear(Color.green(dc)), linear(Color.blue(dc)))
                } else {
                    val value = read(4 + 2 * i, 2)
                    floatArrayOf(ac(value / 361), ac(value / 19 % 19), ac(value % 19))
                }
            }
        val pixels =
            IntArray(SIZE * SIZE) { pos ->
                var r = 0f
                var g = 0f
                var b = 0f
                for (i in coefficients.indices) {
                    val basis = cosine[i % nx][pos % SIZE] * cosine[i / nx][pos / SIZE]
                    val rgb = coefficients[i]
                    r += rgb[0] * basis
                    g += rgb[1] * basis
                    b += rgb[2] * basis
                }
                Color.rgb(srgb(r), srgb(g), srgb(b))
            }
        return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
    }
}
