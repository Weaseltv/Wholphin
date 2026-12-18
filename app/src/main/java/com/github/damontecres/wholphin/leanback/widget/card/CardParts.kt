package com.github.damontecres.wholphin.leanback.widget.card

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.CollectionBadgeAppearance
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.NeonBadgePainter
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.NeonRulePainter
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.watchedIconBackground
import com.github.damontecres.wholphin.leanback.theme.watchedIconColor
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.PerfFeatures
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * `SlidingCardText`: the caption under a card. 12dp of padding is shared between above and below the text: none above
 * and 12dp below at rest, 8dp above and 4dp below while the card is focused, so the text moves down as the card scales
 * up. The caption's own height never changes.
 */
open class CardCaptionView(
    context: Context,
) : LinearLayout(context) {
    private val slidePx = context.dpF((CardDimens.SLIDE_TOTAL_DP - CardDimens.SLIDE_FOCUSED_BOTTOM_DP).toFloat())
    private var captionFocused = false
    private var slideAnimated = false

    init {
        orientation = VERTICAL
        setPadding(0, 0, 0, context.dp(CardDimens.SLIDE_TOTAL_DP))
    }

    /** Slide for the card's focus state (animated like `animateDpAsState`, a critically damped spring) */
    open fun setCardFocused(
        focused: Boolean,
        animate: Boolean = true,
    ) {
        if (focused == captionFocused && animate) return
        captionFocused = focused
        val target = if (focused) slidePx else 0f
        // animate() itself creates a ViewPropertyAnimator. Most recycled captions have never slid.
        if (!PerfFeatures.cards || slideAnimated) animate().cancel()
        slideAnimated = animate
        if (animate) {
            animate()
                .translationY(target)
                .setDuration(SLIDE_MS)
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        } else if (!PerfFeatures.cards || translationY != target) {
            translationY = target
        }
    }

    companion object {
        private const val SLIDE_MS = 150L
    }
}

/** Snapshot on a style change only. Item text, colour and badge fill are independent of these metrics. */
@Suppress("DEPRECATION") // Legacy scaledDensity and the font scale for nonlinear SP can change independently.
private class AppliedTypography(
    view: AppCompatTextView,
    private val spec: TextSpec,
    private val verticalPadding: Int,
) {
    private val theme = AppTheme.theme
    private val typeface = view.typeface
    private val density = view.resources.displayMetrics.density
    private val scaledDensity = view.resources.displayMetrics.scaledDensity
    private val fontScale = view.resources.configuration.fontScale
    private val top = view.paddingTop
    private val bottom = view.paddingBottom

    fun matches(
        view: AppCompatTextView,
        spec: TextSpec,
        padH: Int,
        padV: Int,
    ): Boolean {
        val metrics = view.resources.displayMetrics
        return this.spec == spec && theme == AppTheme.theme && typeface === view.typeface &&
            density == metrics.density && scaledDensity == metrics.scaledDensity &&
            fontScale == view.resources.configuration.fontScale &&
            view.paddingLeft == padH && view.paddingRight == padH && verticalPadding == padV &&
            view.paddingTop == top && view.paddingBottom == bottom
    }
}

private fun AppCompatTextView.bindTypography(
    previous: AppliedTypography?,
    spec: TextSpec,
    padH: Int,
    padV: Int? = null,
): AppliedTypography? {
    if (previous?.matches(this, spec, padH, padV ?: 0) == true) return previous
    // Captions start with their side padding. Badges add their own padding around the text baselines.
    if (padV != null || (PerfFeatures.cards && (paddingLeft != padH || paddingRight != padH))) {
        setPaddingRelative(padH, 0, padH, 0)
    }
    applySpec(spec)
    if (padV != null) setPadding(paddingLeft, paddingTop + padV, paddingRight, paddingBottom + padV)
    return if (PerfFeatures.cards) AppliedTypography(this, spec, padV ?: 0) else null
}

/**
 * The poster caption (`PosterCardTitle` + `PosterCardSubtitle`): a centred title of up to two lines (Neon: mid grey,
 * white while focused) and a one-line subtitle hidden when blank, both with 4dp side padding.
 */
class PosterCaptionView(
    context: Context,
) : CardCaptionView(context) {
    val title: AppCompatTextView = captionText(context, maxLines = 2)
    val subtitle: AppCompatTextView = captionText(context, maxLines = 1)
    private var titleStyle: AppliedTypography? = null
    private var subtitleStyle: AppliedTypography? = null
    private var colorTheme: AppThemeColors? = null
    private var focused = false

    init {
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(subtitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(
        title: String?,
        subtitle: String?,
    ) {
        val pad = context.dp(4)
        titleStyle = this.title.bindTypography(titleStyle, CardTextStyles.posterTitle(), pad)
        subtitleStyle = this.subtitle.bindTypography(subtitleStyle, CardTextStyles.posterSubtitle(), pad)
        this.title.bindText(title.orEmpty())
        this.subtitle.bindText(subtitle.orEmpty())
        this.subtitle.visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        applyColors(focused)
    }

    private fun AppCompatTextView.bindText(value: String) {
        if (!PerfFeatures.cards || !TextUtils.equals(text, value)) text = value
    }

    override fun setCardFocused(
        focused: Boolean,
        animate: Boolean,
    ) {
        applyColors(focused)
        super.setCardFocused(focused, animate)
    }

    private fun applyColors(focused: Boolean) {
        val theme = AppTheme.theme
        val themeChanged = !PerfFeatures.cards || colorTheme != theme
        if (!themeChanged && this.focused == focused) return
        if (AppTheme.isNeon) {
            title.setTextColor(if (focused) NeonColors.TEXT else NeonColors.MID)
            if (themeChanged) subtitle.setTextColor(NeonColors.LOW)
        } else if (themeChanged) {
            title.setTextColor(AppTheme.palette.onSurface)
            subtitle.setTextColor(AppTheme.palette.onSurface)
        }
        colorTheme = theme
        this.focused = focused
    }

    companion object {
        private class CachedHeight(
            val theme: AppThemeColors,
            val weaselFonts: Boolean,
            val density: Float,
            val scaledDensity: Float,
            val fontScale: Float,
            val titleLines: Int,
            val withSubtitle: Boolean,
            val heightPx: Int,
        ) {
            @Suppress("DEPRECATION")
            fun matches(
                context: Context,
                titleLines: Int,
                withSubtitle: Boolean,
            ): Boolean {
                val metrics = context.resources.displayMetrics
                return this.titleLines == titleLines &&
                    this.withSubtitle == withSubtitle &&
                    theme == AppTheme.theme &&
                    weaselFonts == AppTheme.useWeaselFonts &&
                    density == metrics.density &&
                    scaledDensity == metrics.scaledDensity &&
                    fontScale == context.resources.configuration.fontScale
            }
        }

        @Volatile
        private var cachedPrimary: CachedHeight? = null

        @Volatile
        private var cachedSecondary: CachedHeight? = null

        /** Height of a poster caption with [titleLines] title lines and a subtitle, padding included (`gridCardHeight`) */
        @Suppress("DEPRECATION")
        fun heightPx(
            context: Context,
            titleLines: Int,
            withSubtitle: Boolean = true,
        ): Int {
            cachedPrimary?.let { if (it.matches(context, titleLines, withSubtitle)) return it.heightPx }
            cachedSecondary?.let { if (it.matches(context, titleLines, withSubtitle)) return it.heightPx }
            val computed =
                context.linesHeightPx(CardTextStyles.posterTitle(), titleLines) +
                    (if (withSubtitle) context.linesHeightPx(CardTextStyles.posterSubtitle(), 1) else 0) +
                    context.dp(CardDimens.SLIDE_TOTAL_DP)
            val metrics = context.resources.displayMetrics
            val entry =
                CachedHeight(
                    theme = AppTheme.theme,
                    weaselFonts = AppTheme.useWeaselFonts,
                    density = metrics.density,
                    scaledDensity = metrics.scaledDensity,
                    fontScale = context.resources.configuration.fontScale,
                    titleLines = titleLines,
                    withSubtitle = withSubtitle,
                    heightPx = computed,
                )
            if (titleLines == 2 && withSubtitle) {
                cachedPrimary = entry
            } else {
                cachedSecondary = entry
            }
            return computed
        }
    }
}

internal fun captionText(
    context: Context,
    maxLines: Int,
): AppCompatTextView =
    AppCompatTextView(context).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        this.maxLines = maxLines
        if (maxLines == 1) isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        // Simple line breaks without hyphenation, as the Compose captions had: much cheaper to lay out for every card
        // that scrolls in (TextView's default before Android 13 hyphenates and optimises the breaks)
        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        val pad = context.dp(4)
        setPaddingRelative(pad, 0, pad, 0)
    }

/** Gives every visible child after the first [spacingPx] of start margin (`Arrangement.spacedBy`) */
internal fun LinearLayout.spaceChildren(spacingPx: Int) {
    var first = true
    for (i in 0 until childCount) {
        val child = getChildAt(i)
        if (child.visibility == View.GONE) continue
        val lp = child.layoutParams as LinearLayout.LayoutParams
        val margin = if (first) 0 else spacingPx
        if (orientation == LinearLayout.HORIZONTAL) {
            if (lp.marginStart != margin) {
                lp.marginStart = margin
                child.layoutParams = lp
            }
        } else if (lp.topMargin != margin) {
            lp.topMargin = margin
            child.layoutParams = lp
        }
        first = false
    }
}

/**
 * `NeonBadge`: the WeaselTV poster type badge (MOVIE / SHOW / S2 · E4 …), uppercase in the accent on a dark fill with
 * a 1dp accent outline and a soft glow, sized by the poster count appearance. Only shown on the WeaselTV theme.
 * Draws its glow outside its bounds; its parent must not clip children.
 */
class NeonBadgeView(
    context: Context,
) : AppCompatTextView(context) {
    private var typography: AppliedTypography? = null
    private val painter = NeonBadgePainter(context)
    private var accent = NeonColors.VOLT
    private var filled = false
    private var boundRawText: String? = null
    private var boundTextColor = 0
    private var hasBound = false

    init {
        maxLines = 1
        isSingleLine = true
    }

    /** @param countAppearance `LocalPosterCountAppearance` (text size and padding), or null for 11sp / 4dp */
    fun bind(
        text: String,
        accent: Int,
        countAppearance: HomeCardAppearance?,
        filled: Boolean = false,
    ) {
        val padH = context.dp(countAppearance?.badgeHorizontalPaddingDp ?: 4)
        val padV = context.dp(countAppearance?.badgeVerticalPaddingDp ?: 4)
        val spec = roleSpec(TextRole.BODY_SMALL, sizeSp = (countAppearance?.badgeTextSizeSp ?: 11).toFloat()).copy(trackingEm = 0f)
        if (hasBound && PerfFeatures.cards && boundRawText == text && this.accent == accent && this.filled == filled &&
            typography?.matches(this, spec, padH, padV) == true
        ) {
            return
        }
        val prevTypography = typography
        val nextTypography = bindTypography(prevTypography, spec, padH, padV)
        typography = nextTypography
        val typographyChanged = !PerfFeatures.cards || nextTypography !== prevTypography
        val upper = if (boundRawText == text && hasBound) this.text else text.uppercase()
        val textChanged = !hasBound || !TextUtils.equals(this.text, upper)
        val nextColor = if (filled) NeonColors.ON_ACCENT else accent
        val appearanceChanged = !hasBound || this.accent != accent || this.filled != filled || boundTextColor != nextColor
        if (!typographyChanged && !textChanged && !appearanceChanged) return
        hasBound = true
        boundRawText = text
        this.accent = accent
        this.filled = filled
        if (textChanged) this.text = upper
        if (boundTextColor != nextColor) {
            boundTextColor = nextColor
            setTextColor(nextColor)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        painter.draw(canvas, width.toFloat(), height.toFloat(), accent, filled)
        super.onDraw(canvas)
    }
}

/**
 * A count / corner badge: text on a translucent black rounded box (`RoundedCornerShape(percent)`), as the unwatched
 * count, versions count and episode corner text of the old cards.
 */
class CountBadgeView(
    context: Context,
) : AppCompatTextView(context) {
    private var typography: AppliedTypography? = null
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var cornerPercent = 25
    private var boundTextColor = 0
    private var hasBound = false

    init {
        maxLines = 1
        isSingleLine = true
    }

    internal fun bind(
        text: String,
        spec: TextSpec,
        textAlpha: Float,
        backgroundColor: Int,
        cornerPercent: Int,
        paddingHorizontalPx: Int,
        paddingVerticalPx: Int,
    ) {
        val nextTextColor = withAlpha(AppTheme.palette.onSurface, textAlpha)
        if (hasBound && PerfFeatures.cards && this.cornerPercent == cornerPercent &&
            bgPaint.color == backgroundColor && boundTextColor == nextTextColor &&
            TextUtils.equals(this.text, text) &&
            typography?.matches(this, spec, paddingHorizontalPx, paddingVerticalPx) == true
        ) {
            return
        }
        val prevTypography = typography
        val nextTypography = bindTypography(prevTypography, spec, paddingHorizontalPx, paddingVerticalPx)
        typography = nextTypography
        val typographyChanged = !PerfFeatures.cards || nextTypography !== prevTypography
        val textChanged = !hasBound || !TextUtils.equals(this.text, text)
        val visualChanged =
            !hasBound || this.cornerPercent != cornerPercent || bgPaint.color != backgroundColor || boundTextColor != nextTextColor
        if (!typographyChanged && !textChanged && !visualChanged) return
        hasBound = true
        this.cornerPercent = cornerPercent
        bgPaint.color = backgroundColor
        if (textChanged) this.text = text
        if (boundTextColor != nextTextColor) {
            boundTextColor = nextTextColor
            // `onSurface.copy(alpha = …)` replaced the colour's alpha
            setTextColor(nextTextColor)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val radius = cornerPercent.coerceIn(0, 50) / 100f * min(width, height)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        super.onDraw(canvas)
    }
}

/**
 * `WatchedIcon`: a check on the theme's watched colour, 24dp with 2dp padding and a .5dp black edge. A square on the
 * WeaselTV theme (dark check on green), a circle elsewhere (white check).
 */
class WatchedIconView(
    context: Context,
) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val check: Drawable =
        DrawableCompat.wrap(ContextCompat.getDrawable(context, R.drawable.lb_widget_card_check)!!.mutate())
    private val paddingPx = context.dp(2)

    init {
        edgePaint.strokeWidth = context.dpF(.5f)
        edgePaint.color = 0xFF000000.toInt()
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val size = context.dp(24)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val half = edgePaint.strokeWidth / 2
        bgPaint.color = watchedIconBackground()
        rect.set(0f, 0f, w, h)
        val neon = AppTheme.isNeon
        if (neon) canvas.drawRect(rect, bgPaint) else canvas.drawOval(rect, bgPaint)
        rect.set(half, half, w - half, h - half)
        if (neon) canvas.drawRect(rect, edgePaint) else canvas.drawOval(rect, edgePaint)
        DrawableCompat.setTint(check, watchedIconColor())
        check.setBounds(paddingPx, paddingPx, width - paddingPx, height - paddingPx)
        check.draw(canvas)
    }
}

/** `FavoriteIndicator`: the Font Awesome heart in light red ([sizeSp] 20sp, 16sp on banner cards) */
@SuppressLint("ViewConstructor")
class FavoriteView(
    context: Context,
    sizeSp: Float = 20f,
) : AppCompatTextView(context) {
    init {
        setText(R.string.fa_heart)
        setTextColor(ContextCompat.getColor(context, android.R.color.holo_red_light))
        maxLines = 1
        setSize(sizeSp)
    }

    fun setSize(sizeSp: Float) {
        val spec = CardTextStyles.bodyLargeAt(sizeSp)
        applySpec(spec)
        typeface = AppFonts.icons(context)
        applyLineHeight(context.spPx(spec.lineHeightSp).roundToInt())
    }
}

/**
 * The watched-progress bar along a card's bottom edge. WeaselTV: a 3dp bar in [accent] with an 8dp glow fading up from
 * it (`neonProgress`); other themes: a 6dp bar in `tertiary`. Lay it out full width at the bottom with [heightPx] (it
 * draws only the played fraction).
 */
class CardProgressView(
    context: Context,
) : View(context) {
    private val painter = NeonRulePainter()
    private val paint = Paint()
    private var fraction = 0f
    private var accent = NeonColors.VOLT

    fun bind(
        percent: Double,
        accent: Int,
    ) {
        val nextFraction = (percent / 100.0).toFloat().coerceIn(0f, 1f)
        if (nextFraction == fraction && this.accent == accent) return
        fraction = nextFraction
        this.accent = accent
        invalidate()
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), heightPx(context))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width * fraction
        if (w <= 0f) return
        val h = height.toFloat()
        if (AppTheme.isNeon) {
            painter.draw(canvas, w, h, accent, context.dpF(3f), context.dpF(8f), .56f)
        } else {
            paint.color = AppTheme.palette.tertiary
            canvas.drawRect(0f, 0f, w, h, paint)
        }
    }

    companion object {
        /** Neon: the 8dp glow box ending in the 3dp bar; otherwise the 6dp bar */
        fun heightPx(context: Context): Int = if (AppTheme.isNeon) context.dp(8) else context.dp(CardDimens.PLAYED_PERCENT_HEIGHT_DP)
    }
}

/**
 * `CollectionTypeBadge`: the COLLECTION label tuned by [CollectionBadgeAppearance] (text size / opacity, background,
 * border, glow, padding, tracking, corners) in [accent]. The old UI defined it but no card shows it today; it is here so
 * the appearance setting has a View when a screen adopts it.
 */
class CollectionTypeBadgeView(
    context: Context,
) : AppCompatTextView(context) {
    private val glowPaint = Paint()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private var appearance = CollectionBadgeAppearance()
    private var accent = NeonColors.VOLT

    init {
        maxLines = 1
        isSingleLine = true
    }

    fun bind(
        text: String,
        accent: Int,
        appearance: CollectionBadgeAppearance,
    ) {
        this.accent = accent
        this.appearance = appearance
        val padH = context.dp(appearance.horizontalPaddingDp)
        val padV = context.dp(appearance.verticalPaddingDp)
        setPaddingRelative(padH, 0, padH, 0)
        val size = appearance.textSizeSp.toFloat()
        val base = roleSpec(TextRole.LABEL_SMALL)
        applySpec(
            base.copy(
                sizeSp = size,
                lineHeightSp = size * 1.2f,
                trackingEm =
                    if (size >
                        0
                    ) {
                        appearance.letterSpacingTenthsSp / 10f / size
                    } else {
                        0f
                    },
            ),
        )
        setPadding(paddingLeft, paddingTop + padV, paddingRight, paddingBottom + padV)
        this.text = text.uppercase()
        setTextColor(withAlpha(accent, appearance.textOpacityPercent / 100f))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val glow = context.dpF(appearance.glowSpreadDp.toFloat())
        val alpha = appearance.glowOpacityPercent / 100f
        if (glow > 0f && alpha > 0f) {
            glowPaint.shader =
                android.graphics.RadialGradient(
                    w / 2,
                    h / 2,
                    maxOf(w, h) / 2 + glow,
                    withAlpha(accent, alpha * .5f),
                    0,
                    android.graphics.Shader.TileMode.CLAMP,
                )
            canvas.drawRect(-glow, -glow, w + glow, h + glow, glowPaint)
        }
        val radius = context.dpF(appearance.cornerRadiusDp.toFloat())
        rect.set(0f, 0f, w, h)
        fillPaint.color = withAlpha(NeonColors.CARD, appearance.backgroundOpacityPercent / 100f)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        if (appearance.borderWidthDp > 0 && appearance.borderOpacityPercent > 0) {
            strokePaint.strokeWidth = context.dpF(appearance.borderWidthDp.toFloat())
            strokePaint.color = withAlpha(accent, appearance.borderOpacityPercent / 100f)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }
        super.onDraw(canvas)
    }
}
