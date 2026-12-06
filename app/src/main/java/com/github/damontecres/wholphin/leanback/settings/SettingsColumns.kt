package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.leanback.widget.VerticalGridView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import kotlin.math.abs

/** The measures of a full settings page (Option B, 2026-12-03; the 1280px boards are the TV's 960dp) */
internal object SettingsPageMetrics {
    /** The TV safe area at the sides of the page */
    const val PAGE_MARGIN_DP = 48

    /** From the top of the page to the heading */
    const val PAGE_TOP_DP = 24

    /** Between the two columns' cards */
    const val COLUMN_GAP_DP = 32

    /**
     * The side padding of a column's list: room for the focused row's glow. The lists reach this far past the
     * heading's edges, so the cards line up with the heading's rule.
     */
    const val COLUMN_EDGE_DP = 16

    /** A level of one group: one column this wide, centred */
    const val SINGLE_COLUMN_DP = 560

    /** The page colour and the accent wash fading out over the top of the page */
    const val PAGE_COLOR = 0xFF090B0B.toInt()
    const val WASH_ALPHA = .055f
    const val WASH_HEIGHT_DP = 225f
}

/**
 * The background of a full settings page: #090B0B with a 5.5 % wash of the accent at the top, fading out over the
 * first 225dp (the phone design's `.wtv-settings`).
 */
internal class SettingsPageWash(
    context: Context,
    private val accent: Int,
) : Drawable() {
    private val page = Paint().apply { color = SettingsPageMetrics.PAGE_COLOR }
    private val wash = Paint()
    private val washHeight = context.dpF(SettingsPageMetrics.WASH_HEIGHT_DP)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val top = bounds.top.toFloat()
        wash.shader =
            LinearGradient(
                0f,
                top,
                0f,
                top + washHeight,
                withAlpha(accent, SettingsPageMetrics.WASH_ALPHA),
                withAlpha(accent, 0f),
                Shader.TileMode.CLAMP,
            )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawRect(b, page)
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + washHeight, wash)
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/**
 * The two columns of a full settings page level: the containers of its start and end lists, side by side and each
 * as tall as the page below the heading, so each scrolls by itself. A level of one group shows only the start column,
 * [SettingsPageMetrics.SINGLE_COLUMN_DP] wide and centred.
 *
 * D-pad LEFT and RIGHT that no row used (a slider uses them) move to the other column, to its row nearest the focused
 * one vertically; UP and DOWN stay in the column (Leanback's lists keep the focus at their ends). LEFT from the start
 * column is left to the page, so the side menu still opens.
 */
internal class SettingsColumnsLayout(
    context: Context,
    /** The list of column 0 (start) or 1 (end), if it shows */
    private val grid: (column: Int) -> VerticalGridView?,
) : ViewGroup(context) {
    val start: FrameLayout =
        FrameLayout(context).apply {
            id = R.id.lb_settings_column_start
            clipChildren = false
            clipToPadding = false
        }
    val end: FrameLayout =
        FrameLayout(context).apply {
            id = R.id.lb_settings_column_end
            clipChildren = false
            clipToPadding = false
        }

    private val gap = context.dp(SettingsPageMetrics.COLUMN_GAP_DP - 2 * SettingsPageMetrics.COLUMN_EDGE_DP).coerceAtLeast(0)
    private val singleWidth = context.dp(SettingsPageMetrics.SINGLE_COLUMN_DP + 2 * SettingsPageMetrics.COLUMN_EDGE_DP)

    /** Both columns show (false: only the start column, centred) */
    var twoColumns: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            end.visibility = if (value) VISIBLE else GONE
            requestLayout()
        }

    init {
        clipChildren = false
        clipToPadding = false
        addView(start)
        addView(end)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val heightSpec = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        if (twoColumns) {
            val column = ((width - gap) / 2).coerceAtLeast(0)
            start.measure(MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY), heightSpec)
            end.measure(MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY), heightSpec)
        } else {
            start.measure(MeasureSpec.makeMeasureSpec(singleWidth.coerceAtMost(width), MeasureSpec.EXACTLY), heightSpec)
            end.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.EXACTLY), heightSpec)
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(
        changed: Boolean,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
    ) {
        val width = r - l
        val height = b - t
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        if (twoColumns) {
            val column = start.measuredWidth
            val (startLeft, endLeft) = if (rtl) (width - column) to 0 else 0 to (width - column)
            start.layout(startLeft, 0, startLeft + column, height)
            end.layout(endLeft, 0, endLeft + end.measuredWidth, height)
        } else {
            val left = (width - start.measuredWidth) / 2
            start.layout(left, 0, left + start.measuredWidth, height)
            end.layout(0, 0, 0, height)
        }
    }

    /** The column (0 start, 1 end) that holds [view], if any */
    fun columnOf(view: View?): Int? {
        var current: View? = view
        while (current != null && current !== this) {
            if (current === start) return 0
            if (current === end) return 1
            current = current.parent as? View
        }
        return null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (super.dispatchKeyEvent(event)) return true
        if (!twoColumns || event.action != KeyEvent.ACTION_DOWN) return false
        val direction =
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> return false
            }
        val focused = findFocus() ?: return false
        val from = columnOf(focused) ?: return false
        val visual = if (layoutDirection == LAYOUT_DIRECTION_RTL) -direction else direction
        val to = from + visual
        if (to !in 0..1) return false
        moveAcross(focused, to)
        // Kept in the level even when the other column has no row to take it (eg About's release notes)
        return true
    }

    /** Focuses the row of column [to] nearest [focused] vertically */
    private fun moveAcross(
        focused: View,
        to: Int,
    ) {
        val target = grid(to) ?: return
        val rect = Rect()
        focused.getDrawingRect(rect)
        offsetDescendantRectToMyCoords(focused, rect)
        val y = rect.exactCenterY()
        var best: View? = null
        var bestDistance = Float.MAX_VALUE
        for (i in 0 until target.childCount) {
            val child = target.getChildAt(i)
            if (!child.isFocusable || child.visibility != VISIBLE) continue
            child.getDrawingRect(rect)
            offsetDescendantRectToMyCoords(child, rect)
            // Only rows that are on screen in the column
            if (rect.bottom <= 0 || rect.top >= height) continue
            val distance = abs(rect.exactCenterY() - y)
            if (distance < bestDistance) {
                bestDistance = distance
                best = child
            }
        }
        // A column without rows (only a card) keeps the focus where it is
        best?.let { if (!it.requestFocus()) target.requestFocus() }
    }
}
