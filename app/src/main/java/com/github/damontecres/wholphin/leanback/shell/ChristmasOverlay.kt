package com.github.damontecres.wholphin.leanback.shell

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.github.damontecres.wholphin.leanback.theme.Christmas
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.ui.nav.Destination
import kotlin.math.abs
import kotlin.math.roundToInt

/** Fixed to the viewport, under the clock, notifications and tour. No focus, input or scrolling of its own. */
@SuppressLint("ViewConstructor")
internal class ChristmasOverlay(
    context: Context,
) : View(context),
    DefaultLifecycleObserver {
    private val lights by lazy { Christmas.drawable(context, "lights") }
    private val flake = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var resumed = false
    private var motion = false
    private var density = 1f
    private var count = 0
    private var strands = 1
    private val motionObserver =
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                motion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
                invalidate()
            }
        }

    private enum class Mode { HIDDEN, SETUP, BROWSING }

    private var mode = Mode.HIDDEN

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        Christmas.observe(this) { refresh() }
    }

    fun showPage(page: Destination?) {
        mode =
            when (page) {
                null, is Destination.Playback, is Destination.PlaybackList, is Destination.Slideshow -> Mode.HIDDEN
                else -> Mode.BROWSING
            }
        refresh()
    }

    fun showSetup() {
        mode = Mode.SETUP
        refresh()
    }

    private fun refresh() {
        visibility = if (Christmas.active && mode != Mode.HIDDEN) VISIBLE else GONE
        invalidate()
    }

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            motionObserver,
        )
        motionObserver.onChange(false)
    }

    override fun onPause(owner: LifecycleOwner) {
        resumed = false
        context.contentResolver.unregisterContentObserver(motionObserver)
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        density = resources.displayMetrics.density
        // One flake per 9,600 square dp, split across the two mobile layers.
        count = (w / density * (h / density) / 19200f).roundToInt().coerceIn(11, 41)
        strands = (w / density / 360f).roundToInt().coerceAtLeast(1)
    }

    override fun onDraw(canvas: Canvas) {
        if (mode == Mode.BROWSING) {
            lights?.let { bulbs ->
                for (i in 0 until strands) {
                    bulbs.setBounds(i * width / strands, 0, (i + 1) * width / strands, context.dp(8))
                    bulbs.draw(canvas)
                }
            }
        }
        if (!motion || !resumed || !hasWindowFocus() || height == 0) return
        val seconds = SystemClock.uptimeMillis() / 1000.0
        drawSnow(canvas, seconds, 31, 1)
        drawSnow(canvas, seconds, 49, -1)
        postInvalidateDelayed(32L)
    }

    // Same two speeds, sizes and opacity as mobile. Wrap each layer at the bottom without allocating per frame.
    private fun drawSnow(canvas: Canvas, seconds: Double, speed: Int, direction: Int) {
        val phase = seconds * speed * density / height % 1.0
        // Mobile interpolates through 0, +10, 0, -10, 0 dp at quarter turns.
        val drift = (1f - abs(((phase + .25) % 1.0).toFloat() * 4f - 2f)) * direction * 10 * density
        val xOffset = if (direction > 0) 3 else 37
        val yOffset = if (direction > 0) .23 else .76
        for (i in 0 until count) {
            val x = ((i * 61.8034f + xOffset) % 100) * width / 100 + drift
            val y = (((i + yOffset) / count + phase) % 1.0 * height).toFloat()
            val radius = (1f + (i * 3 % 5) * .25f) * density
            flake.alpha = ((.58f + .08f * (i % 4)) * 255).roundToInt()
            canvas.drawCircle(x + radius, y + radius, radius, flake)
            if (y + 2 * radius > height) canvas.drawCircle(x + radius, y + radius - height, radius, flake)
        }
    }
}
