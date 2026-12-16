package com.github.damontecres.wholphin.leanback.widget.control

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.resolveNeonScope
import com.github.damontecres.wholphin.leanback.theme.withAlpha

/**
 * The spinner (`CircularProgress`): an indeterminate circular progress indicator in the border colour (the page accent
 * on the Neon theme). Size it with layout params (the old modifier size; 48dp on loading pages).
 */
class CircularProgressView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : ProgressBar(context, attrs, android.R.attr.progressBarStyleLarge) {
        init {
            isIndeterminate = true
            isFocusable = false
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            val color = if (AppTheme.isNeon) resolveNeonScope().accentOrDefault else AppTheme.palette.border
            indeterminateTintList = ColorStateList.valueOf(color)
        }
    }

/** A temporary focus guard. No drawable is allocated or decoded while a destination is being created. */
class LoadingPageView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        val focusEnabled: Boolean = true,
        val delayMs: Long = 140L,
    ) : FrameLayout(context, attrs) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val reveal = Runnable { setWillNotDraw(false) }

        init {
            isFocusable = focusEnabled
            if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            postDelayed(reveal, delayMs)
            if (focusEnabled) requestFocus()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(reveal)
            setWillNotDraw(true)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val gap = context.dp(12).toFloat()
            val w = (width - gap * 7) / 6f
            val h = w * 1.5f
            if (w <= 0 || height < h) {
                paint.color = 0x44ffffff
                canvas.drawRoundRect(width * .45f, height * .5f, width * .55f, height * .5f + 3f, 2f, 2f, paint)
                return
            }
            val top = ((height - h) * .45f).coerceAtMost(h * .8f)
            for (col in 0..5) {
                val x = gap + col * (w + gap)
                paint.color = 0x12ffffff
                canvas.drawRoundRect(x, top, x + w, top + h, gap / 2, gap / 2, paint)
            }
        }
    }

/** The mascot with its volt radial glow (`NeonMascot(glow = true)`) */
class MascotView(
    context: Context,
    drawableRes: Int,
    private val glow: Boolean = true,
) : ImageView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setImageResource(drawableRes)
        scaleType = ScaleType.FIT_CENTER
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        if (glow) {
            val r = minOf(width, height) * .9f
            if (r > 0f) {
                paint.shader =
                    RadialGradient(width / 2f, height / 2f, r, withAlpha(NeonColors.VOLT, .45f), 0, Shader.TileMode.CLAMP)
                canvas.drawCircle(width / 2f, height / 2f, r, paint)
            }
        }
        super.onDraw(canvas)
    }
}
