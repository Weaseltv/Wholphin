package com.github.damontecres.wholphin.leanback.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.leanback.theme.compositeOver
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.preferences.AppThemeColors

/**
 * The bar of a slider setting (the old `SliderBar` as the settings rows drew it): 6dp tall, 12dp while its row is
 * focused, with a white knob at the value (4dp beyond the bar's half height: 7dp, 10dp focused). The bar is inset by
 * the focused knob's radius so the knob is never cut off at either end (it was at 0 and at the maximum). On the WeaselTV theme it is a black pill outlined and filled in
 * ice white; other themes draw the theme's active and inactive tracks. The row handles the keys.
 *
 * In a section card ([card], the WeaselPlex settings look) it is the design's `.tv-slider`: a 6dp `#2A303B` track
 * with 3dp corners, the accent fill in a soft glow and a 15dp accent knob; on the focused (solid accent) row the track
 * darkens and the fill and knob turn dark. The track is inset by [CARD_INSET_DP] on each side for the knob and glow
 * (the row's layout lets the view reach that far into its padding), and it does not grow on focus.
 */
class SettingsSliderView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var percent = 0f
        private var focusedState = false
        private var barHeight = BAR_DP * density
        private var animator: ValueAnimator? = null

        /** The page accent (unused by the Neon recipe, which is ice white in settings) */
        var accent: Int = RailAccents.SETTINGS

        /** The section card look (see the class notes) */
        var card: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        fun setValue(
            value: Long,
            min: Long,
            max: Long,
        ) {
            percent = if (max > min) ((value - min).toFloat() / (max - min)).coerceIn(0f, 1f) else 0f
            invalidate()
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            val focused = drawableState.contains(android.R.attr.state_focused)
            if (focused != focusedState) {
                focusedState = focused
                animator?.cancel()
                if (card) {
                    invalidate()
                    return
                }
                animator =
                    ValueAnimator.ofFloat(barHeight, (if (focused) FOCUSED_BAR_DP else BAR_DP) * density).apply {
                        duration = NeonColors.FOCUS_MS
                        addUpdateListener {
                            barHeight = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (card) return drawCard(canvas)
            val inset = (FOCUSED_BAR_DP / 2f + KNOB_EXTRA_DP + 1f) * density
            val left = paddingLeft + inset
            val right = width - paddingRight - inset
            val width = (right - left).coerceAtLeast(0f)
            val cy = height / 2f
            val top = cy - barHeight / 2f
            val bottom = cy + barHeight / 2f
            val radius = barHeight / 2f
            val x = left + width * percent
            if (AppTheme.isNeon) {
                paint.style = Paint.Style.FILL
                paint.color = Color.BLACK
                rect.set(left, top, right, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)
                paint.color = NeonColors.ICE_WHITE
                rect.set(left, top, x, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = density
                rect.set(left + density / 2, top + density / 2, right - density / 2, bottom - density / 2)
                canvas.drawRoundRect(rect, radius, radius, paint)
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeWidth = barHeight
                paint.color = inactiveColor(focusedState)
                canvas.drawLine(left, cy, right, cy, paint)
                paint.color = activeColor(focusedState)
                canvas.drawLine(left, cy, x, cy, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(x, cy, (barHeight / 2f + KNOB_EXTRA_DP * density).coerceAtMost(height / 2f), paint)
        }

        /** The section card's `.tv-slider` (see the class notes) */
        private fun drawCard(canvas: Canvas) {
            val inset = CARD_INSET_DP * density
            val left = paddingLeft + inset
            val right = (width - paddingRight - inset).coerceAtLeast(left)
            val cy = height / 2f
            val half = CARD_TRACK_DP * density / 2f
            val radius = half
            val x = left + (right - left) * percent
            val alpha = if (isEnabled) 1f else NeonColors.DISABLED_ALPHA
            paint.style = Paint.Style.FILL
            paint.color =
                if (focusedState) {
                    withAlpha(NeonColors.ON_ACCENT, CARD_FOCUSED_TRACK_ALPHA * alpha)
                } else {
                    withAlpha(NeonColors.LINE2, alpha)
                }
            rect.set(left, cy - half, right, cy + half)
            canvas.drawRoundRect(rect, radius, radius, paint)
            if (x > left) {
                if (!focusedState) {
                    // The fill's soft glow (`box-shadow: 0 0 8px` at 60 %): rings fading out around it
                    val spread = CARD_GLOW_DP * density
                    val steps = (CARD_GLOW_DP * 2).toInt()
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = spread / steps + .5f
                    for (i in 0 until steps) {
                        val distance = spread * (i + .5f) / steps
                        val strength = 1f - distance / spread
                        paint.color = withAlpha(accent, CARD_GLOW_ALPHA * strength * strength * alpha)
                        rect.set(left - distance, cy - half - distance, x + distance, cy + half + distance)
                        canvas.drawRoundRect(rect, radius + distance, radius + distance, paint)
                    }
                    paint.style = Paint.Style.FILL
                }
                paint.color = withAlpha(if (focusedState) NeonColors.ON_ACCENT else accent, alpha)
                rect.set(left, cy - half, x, cy + half)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
            paint.color = withAlpha(if (focusedState) NeonColors.ON_ACCENT else accent, alpha)
            canvas.drawCircle(x, cy, CARD_KNOB_DP * density / 2f, paint)
        }

        /** `sliderActiveColor`: the filled side */
        private fun activeColor(focused: Boolean): Int {
            val palette = AppTheme.palette
            return when (AppTheme.theme) {
                AppThemeColors.OLED_BLACK -> if (focused) palette.primaryContainer else palette.border
                AppThemeColors.WEASELTV -> accent
                else -> palette.border
            }
        }

        /** `sliderInactiveColor`: the unfilled side */
        private fun inactiveColor(focused: Boolean): Int {
            val palette = AppTheme.palette
            return when (AppTheme.theme) {
                AppThemeColors.UNRECOGNIZED, AppThemeColors.PURPLE -> {
                    withAlpha(compositeOver(withAlpha(palette.border, .25f), palette.surfaceVariant), .66f)
                }

                AppThemeColors.OLED_BLACK -> {
                    if (focused) palette.tertiaryContainer else palette.primaryContainer
                }

                AppThemeColors.WEASELTV -> {
                    NeonColors.LINE2
                }

                else -> {
                    withAlpha(palette.secondaryContainer, .66f)
                }
            }
        }

        private companion object {
            const val BAR_DP = 6f
            const val FOCUSED_BAR_DP = 12f

            /** How far the knob reaches beyond the bar's half height */
            const val KNOB_EXTRA_DP = 4f

            /** The section card's track, knob, fill glow and the room kept at each end for the knob */
            const val CARD_TRACK_DP = 6f
            const val CARD_KNOB_DP = 15f
            const val CARD_GLOW_DP = 6f
            const val CARD_GLOW_ALPHA = .3f
            const val CARD_FOCUSED_TRACK_ALPHA = .25f
            const val CARD_INSET_DP = 8f
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            super.onDetachedFromWindow()
        }
    }
