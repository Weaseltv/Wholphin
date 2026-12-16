package com.github.damontecres.wholphin.leanback.widget.card

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.LinearLayout
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.HomeRowViewOptions
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.compositeOver
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.ui.AspectRatios
import kotlin.math.roundToInt

/** A known row heading and one static strip until the server returns the items. */
internal class PendingPosterRowView(
    context: Context,
) : LinearLayout(context) {
    val titleView = RowTitleView(context)
    private val strip = PosterStrip(context)

    init {
        orientation = VERTICAL
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        // Announce the heading and loading state once. The slots have no item identities.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        titleView.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        strip.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, 0))
    }

    fun bind(
        title: String,
        kicker: String?,
        accent: Int,
        pageStyle: PageStyle,
        options: HomeRowViewOptions,
        insetStartPx: Int,
        insetEndPx: Int,
        episode: Boolean = false,
        wideTile: Boolean = false,
    ) {
        val style = CardRowStyle.forHomeRow(options, insetStartPx, insetEndPx)
        val padding = style.resolvedPadding()
        titleView.bind(
            title,
            accent,
            style.title,
            kicker = kicker,
            insetStartPx = insetStartPx,
            insetEndPx = insetEndPx,
            titleStartPaddingDp = padding.startDp,
        )
        contentDescription = listOfNotNull(kicker, title, context.getString(R.string.loading)).joinToString(", ")

        // Banner cards round the dp size, genre and studio tiles derive a 16:9 width from their pixel height.
        val heightDp = options.heightDp.toFloat()
        val height = (if (wideTile) context.dp(heightDp) else context.dpRound(heightDp)).coerceAtLeast(1)
        val ratio = if (episode) options.episodeAspectRatio else options.aspectRatio
        val width = if (wideTile) (height * AspectRatios.WIDE).roundToInt() else context.dpRound(heightDp * ratio.ratio)
        val corners = if (wideTile || !AppTheme.isNeon) 8 else options.cardAppearance.cornerRadiusDp
        // Caption wrapping is unknown until titles arrive. Reserve the normal two lines and subtitle.
        val caption =
            if (options.showTitles && !wideTile) {
                context.dp(CardDimens.CAPTION_GAP_DP) + PosterCaptionView.heightPx(context, titleLines = 2)
            } else {
                0
            }
        val clearance = if (AppTheme.isNeon) context.cardRowClearancePx(height + caption, pageStyle.homeCardAppearance) else 0
        strip.layoutParams =
            LayoutParams(LayoutParams.MATCH_PARENT, height).apply {
                marginStart = insetStartPx + context.dp(padding.startDp)
                marginEnd = insetEndPx
                topMargin = context.dp(style.dividerGapDp) + maxOf(context.dp(padding.topDp), clearance)
                bottomMargin = caption + maxOf(context.dp(padding.bottomDp), clearance)
            }
        strip.bind(width, context.dp(style.spacingDp), context.dpF(corners.toFloat()), accent)
    }

    private class PosterStrip(
        context: Context,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var posterWidth = 1
        private var stride = 1
        private var radius = 0f

        fun bind(
            widthPx: Int,
            spacingPx: Int,
            cornerPx: Float,
            accent: Int,
        ) {
            posterWidth = widthPx.coerceAtLeast(1)
            stride = (posterWidth + spacingPx).coerceAtLeast(1)
            radius = cornerPx
            // One soft, diagonal wash across the entire strip. No image requests or per-slot allocations.
            val palette = AppTheme.palette
            val base = palette.surfaceVariant
            paint.shader =
                LinearGradient(
                    0f,
                    0f,
                    posterWidth * 1.8f,
                    posterWidth.toFloat(),
                    intArrayOf(
                        compositeOver(withAlpha(accent, .14f), base),
                        compositeOver(withAlpha(palette.onSurface, .09f), base),
                        base,
                        compositeOver(withAlpha(palette.tertiary, .14f), base),
                    ),
                    null,
                    Shader.TileMode.MIRROR,
                )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
            var offset = 0
            while (offset < width) {
                val x = if (rtl) width - offset - posterWidth else offset
                canvas.drawRoundRect(x.toFloat(), 0f, (x + posterWidth).toFloat(), height.toFloat(), radius, radius, paint)
                offset += stride
            }
        }
    }
}
