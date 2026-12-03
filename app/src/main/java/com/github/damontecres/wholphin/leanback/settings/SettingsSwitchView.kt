package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.widget.Checkable
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha

/**
 * The switch at the end of a settings row, drawn like the old tv-material3 `Switch` (no-Compose UI, 2026-11-22): a
 * 40 x 24dp pill track with, while off, a 1.5dp outline, and the round handle inside it, 12dp while off (centred in
 * the track's start end), 18dp while on (centred in its far end). Disabled, it is drawn at 38 % opacity.
 *
 * It is the row's `switchWidget`: SwitchPreferenceCompat drives it through [Checkable]; the row takes focus and
 * clicks. The colours per theme come from [styleSwitch].
 *
 * The WeaselPlex settings look draws the phone apps' switch instead ([phone], `.wtv-switch`): a 49 x 30dp pill with
 * no outline and a 25dp knob 2.5dp inside it, at the start while off and at the end while on.
 */
class SettingsSwitchView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs),
        Checkable {
        private var checkedState = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val outlineWidth = context.dpF(OUTLINE_DP)

        /** Handle and track colours on and off, and the outline colour off ([styleSwitch]) */
        var thumbOn: Int = 0
        var thumbOff: Int = 0
        var trackOn: Int = 0
        var trackOff: Int = 0
        var outlineOff: Int = 0

        /**
         * The on colours while the row behind is filled with the accent (the Settings bold look), or null to keep
         * [thumbOn] / [trackOn]. The switch is on a filled row while [onFilledRow] is set, or, when it duplicates the
         * row's state, while the row is focused or pressed.
         */
        var filledThumbOn: Int? = null
        var filledTrackOn: Int? = null

        /** The off colours on a filled row, or null to keep [thumbOff] / [trackOff] */
        var filledThumbOff: Int? = null
        var filledTrackOff: Int? = null

        /** The phone apps' switch (see the class notes) */
        var phone: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    requestLayout()
                    invalidate()
                }
            }

        var onFilledRow: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        private val filled: Boolean
            get() =
                onFilledRow ||
                    (
                        isDuplicateParentStateEnabled &&
                            (
                                drawableState.contains(android.R.attr.state_focused) ||
                                    drawableState.contains(android.R.attr.state_pressed)
                            )
                    )

        init {
            isFocusable = false
            isClickable = false
        }

        override fun setChecked(checked: Boolean) {
            if (checkedState == checked) return
            checkedState = checked
            invalidate()
        }

        override fun isChecked(): Boolean = checkedState

        override fun toggle() {
            setChecked(!checkedState)
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            if (filledTrackOn != null || filledTrackOff != null) invalidate()
        }

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            invalidate()
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            setMeasuredDimension(
                resolveSize(context.dp(if (phone) PHONE_TRACK_WIDTH_DP else TRACK_WIDTH_DP), widthMeasureSpec),
                resolveSize(context.dp(if (phone) PHONE_TRACK_HEIGHT_DP else TRACK_HEIGHT_DP), heightMeasureSpec),
            )
        }

        override fun onDraw(canvas: Canvas) {
            if (phone) return drawPhone(canvas)
            val alpha = if (isEnabled) 1f else DISABLED_ALPHA
            val trackWidth = context.dpF(TRACK_WIDTH_DP.toFloat()).coerceAtMost(width.toFloat())
            val trackHeight = context.dpF(TRACK_HEIGHT_DP.toFloat()).coerceAtMost(height.toFloat())
            val left = (width - trackWidth) / 2f
            val top = (height - trackHeight) / 2f
            rect.set(left, top, left + trackWidth, top + trackHeight)
            val radius = trackHeight / 2f
            paint.style = Paint.Style.FILL
            val onFill = filled
            val trackOnColor = filledTrackOn?.takeIf { onFill } ?: trackOn
            val thumbOnColor = filledThumbOn?.takeIf { onFill } ?: thumbOn
            paint.color = withAlpha(if (checkedState) trackOnColor else trackOff, alpha)
            canvas.drawRoundRect(rect, radius, radius, paint)
            if (!checkedState) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = outlineWidth
                paint.color = withAlpha(outlineOff, alpha)
                rect.inset(outlineWidth / 2f, outlineWidth / 2f)
                canvas.drawRoundRect(rect, radius - outlineWidth / 2f, radius - outlineWidth / 2f, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = withAlpha(if (checkedState) thumbOnColor else thumbOff, alpha)
            val handle = context.dpF(if (checkedState) HANDLE_ON_DP else HANDLE_OFF_DP)
            val centerX = if (checkedState) left + trackWidth - radius else left + radius
            canvas.drawCircle(centerX, top + radius, handle / 2f, paint)
        }

        /** The phone apps' switch (see the class notes) */
        private fun drawPhone(canvas: Canvas) {
            val alpha = if (isEnabled) 1f else NeonColors.DISABLED_ALPHA
            val trackWidth = context.dpF(PHONE_TRACK_WIDTH_DP.toFloat()).coerceAtMost(width.toFloat())
            val trackHeight = context.dpF(PHONE_TRACK_HEIGHT_DP.toFloat()).coerceAtMost(height.toFloat())
            val left = (width - trackWidth) / 2f
            val top = (height - trackHeight) / 2f
            rect.set(left, top, left + trackWidth, top + trackHeight)
            val radius = trackHeight / 2f
            val onFill = filled
            val track =
                if (checkedState) {
                    filledTrackOn?.takeIf { onFill } ?: trackOn
                } else {
                    filledTrackOff?.takeIf { onFill } ?: trackOff
                }
            val thumb =
                if (checkedState) {
                    filledThumbOn?.takeIf { onFill } ?: thumbOn
                } else {
                    filledThumbOff?.takeIf { onFill } ?: thumbOff
                }
            paint.style = Paint.Style.FILL
            // A translucent track keeps its own alpha (the dark off track on the focused row)
            paint.color = withAlpha(track, (track ushr 24) / 255f * alpha)
            canvas.drawRoundRect(rect, radius, radius, paint)
            val knob = context.dpF(PHONE_KNOB_DP) / 2f
            val inset = context.dpF(PHONE_KNOB_INSET_DP)
            val centerX = if (checkedState) left + trackWidth - inset - knob else left + inset + knob
            paint.color = withAlpha(thumb, alpha)
            canvas.drawCircle(centerX, top + radius, knob, paint)
        }

        private companion object {
            /** The tv-material3 SwitchTokens */
            const val TRACK_WIDTH_DP = 40
            const val TRACK_HEIGHT_DP = 24
            const val OUTLINE_DP = 1.5f
            const val HANDLE_ON_DP = 18f
            const val HANDLE_OFF_DP = 12f
            const val DISABLED_ALPHA = .38f

            /** The phone apps' switch (`.wtv-switch` at the TV's size) */
            const val PHONE_TRACK_WIDTH_DP = 49
            const val PHONE_TRACK_HEIGHT_DP = 30
            const val PHONE_KNOB_DP = 25f
            const val PHONE_KNOB_INSET_DP = 2.5f
        }
    }
