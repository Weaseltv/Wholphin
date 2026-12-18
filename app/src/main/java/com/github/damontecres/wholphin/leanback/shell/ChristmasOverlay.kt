package com.github.damontecres.wholphin.leanback.shell

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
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
import com.github.damontecres.wholphin.util.WholphinDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Fixed to the viewport, under the clock, notifications and tour. No focus, input or scrolling of its own. */
@SuppressLint("ViewConstructor")
internal class ChristmasOverlay(
    context: Context,
) : View(context),
    DefaultLifecycleObserver {
    private var lightsTile: Bitmap? = null
    private var lightsJob: Job? = null
    private var snow: Snowfall? = null
    private var snowJob: Job? = null
    private var snowWidth = 0
    private var snowHeight = 0
    private var renderScope: CoroutineScope? = null
    private var snowReadyAt = 0L
    private var resumed = false
    private var motion = false
    private val invalidateRunnable = Runnable { invalidate() }
    private val motionObserver =
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                motion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
                if (motion) prepareBitmapsAsync()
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
        val next =
            when (page) {
                null, is Destination.Playback, is Destination.PlaybackList, is Destination.Slideshow -> Mode.HIDDEN
                else -> Mode.BROWSING
            }
        val enteringVisible = mode == Mode.HIDDEN && next != Mode.HIDDEN
        mode = next
        if (enteringVisible) {
            snowReadyAt = SystemClock.uptimeMillis() + SNOW_START_DELAY_MS
        }
        refresh()
    }

    fun showSetup() {
        val enteringVisible = mode == Mode.HIDDEN
        mode = Mode.SETUP
        if (enteringVisible) {
            snowReadyAt = SystemClock.uptimeMillis() + SNOW_START_DELAY_MS
        }
        refresh()
    }

    private fun refresh() {
        val active = Christmas.active && mode != Mode.HIDDEN
        visibility = if (active) VISIBLE else GONE
        removeCallbacks(invalidateRunnable)
        if (active) {
            prepareBitmapsAsync()
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (renderScope == null) {
            renderScope = CoroutineScope(SupervisorJob() + WholphinDispatchers.Default)
        }
        if (snowReadyAt == 0L) {
            snowReadyAt = SystemClock.uptimeMillis() + SNOW_START_DELAY_MS
        }
        if (Christmas.active && mode != Mode.HIDDEN) {
            prepareBitmapsAsync()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(invalidateRunnable)
        lightsJob?.cancel()
        lightsJob = null
        snowJob?.cancel()
        snowJob = null
        renderScope?.cancel()
        renderScope = null
        super.onDetachedFromWindow()
    }

    private fun prepareBitmapsAsync() {
        val scope = renderScope ?: return
        if (!Christmas.active || mode == Mode.HIDDEN) return
        val density = resources.displayMetrics.density
        if (mode == Mode.BROWSING && lightsTile == null && lightsJob?.isActive != true) {
            lightsJob =
                scope.launch {
                    val tile = christmasLights(density)
                    withContext(WholphinDispatchers.Main) {
                        lightsTile = tile
                        invalidate()
                    }
                }
        }
        val w = width
        val h = height
        if (motion && w > 0 && h > 0 && (snow == null || snowWidth != w || snowHeight != h) && snowJob?.isActive != true) {
            snowJob =
                scope.launch {
                    val built = Snowfall.create(w, h, density)
                    withContext(WholphinDispatchers.Main) {
                        if (width == w && height == h) {
                            snow = built
                            snowWidth = w
                            snowHeight = h
                            invalidate()
                        }
                    }
                }
        }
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
        removeCallbacks(invalidateRunnable)
        context.contentResolver.unregisterContentObserver(motionObserver)
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) removeCallbacks(invalidateRunnable)
        invalidate()
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        if (w != snowWidth || h != snowHeight) {
            snowJob?.cancel()
            snowJob = null
            snow = null
            snowWidth = 0
            snowHeight = 0
            if (Christmas.active && mode != Mode.HIDDEN && w > 0 && h > 0) {
                prepareBitmapsAsync()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (mode == Mode.BROWSING) {
            val tile = lightsTile
            if (tile != null) {
                for (x in 0 until width step tile.width) {
                    canvas.drawBitmap(tile, x.toFloat(), 0f, null)
                }
            } else {
                prepareBitmapsAsync()
            }
        }
        if (!motion || !resumed || !hasWindowFocus() || height == 0) return
        val now = SystemClock.uptimeMillis()
        if (now < snowReadyAt) {
            removeCallbacks(invalidateRunnable)
            postDelayed(invalidateRunnable, snowReadyAt - now)
            return
        }
        val snowfall = snow?.takeIf { snowWidth == width && snowHeight == height }
        if (snowfall == null) {
            prepareBitmapsAsync()
            return
        }
        snowfall.draw(canvas, now / 1000.0)
        removeCallbacks(invalidateRunnable)
        postDelayed(invalidateRunnable, FRAME_DELAY_MS)
    }

    private companion object {
        const val SNOW_START_DELAY_MS = 300L
        const val FRAME_DELAY_MS = 32L
    }
}
