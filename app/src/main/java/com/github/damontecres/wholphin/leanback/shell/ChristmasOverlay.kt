package com.github.damontecres.wholphin.leanback.shell

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.github.damontecres.wholphin.leanback.theme.Christmas
import com.github.damontecres.wholphin.ui.nav.Destination

/** Fixed to the viewport, under the clock, notifications and tour. No focus, input or scrolling of its own. */
@SuppressLint("ViewConstructor")
internal class ChristmasOverlay(
    context: Context,
) : View(context),
    DefaultLifecycleObserver {
    private val lights by lazy { christmasLights(resources.displayMetrics.density) }
    private var snow: Snowfall? = null
    private var resumed = false
    private var motion = false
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
        snow = null
    }

    override fun onDraw(canvas: Canvas) {
        if (mode == Mode.BROWSING) {
            val tile = lights
            for (x in 0 until width step tile.width) {
                canvas.drawBitmap(tile, x.toFloat(), 0f, null)
            }
        }
        if (!motion || !resumed || !hasWindowFocus() || height == 0) return
        val snowfall = snow ?: Snowfall(width, height, resources.displayMetrics.density).also { snow = it }
        snowfall.draw(canvas, SystemClock.uptimeMillis() / 1000.0)
        postInvalidateDelayed(32L)
    }
}
