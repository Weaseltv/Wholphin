package com.github.damontecres.wholphin.leanback.settings

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.TextView
import com.github.damontecres.wholphin.data.model.ApprovedHomeLayout
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.NeonSections
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.compositeOver
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import kotlin.math.ln

/**
 * The look of the settings panels (no-Compose UI, 2026-11-22): the ARGB/dp port of the old Compose recipe in
 * `ui/theme/Neon.kt` (`neonListItemColors/Border/Glow/Shape`), `NeonType.settingsLabel/settingsValue`,
 * `PreferencePanelHeader` and the stock tv-material3 `ListItem` the other themes used.
 *
 * Every value is read when a row binds, so all nine themes and the page's section accent apply.
 */
internal object SettingsLook {
    /** The Neon Board recipe is active (the old `isWeaselTv()`) */
    val neon: Boolean get() = AppTheme.isNeon

    /**
     * The Settings area's bold yellow look (owner's pick, "Option C", 2026-11-27) on the WeaselTV theme: yellow
     * headings and title, a solid accent row with dark text while focused, grey values at rest. Only rows in the
     * Settings accent take it; panels elsewhere (eg a library's view options) keep the Neon look in their accent.
     */
    fun bold(accent: Int?): Boolean = neon && accent == RailAccents.SETTINGS

    /** Values at rest in the bold look (`NeonBoard.mid`) */
    const val BOLD_VALUE = NeonColors.MID

    /** Text on the solid accent row (`NeonBoard.stage`) */
    const val ON_FILL = NeonColors.ON_ACCENT

    /** tv-material3 `surfaceColorAtElevation`: primary tinted over surface by the elevation */
    fun surfaceAt(elevationDp: Float): Int {
        val palette = AppTheme.palette
        if (elevationDp <= 0f) return palette.surface
        val alpha = ((4.5f * ln(elevationDp + 1f)) + 2f) / 100f
        return compositeOver(withAlpha(palette.primary, alpha), palette.surface)
    }

    /**
     * `MaterialTheme.colorScheme.surfaceColorAtElevation` under the page accent: on the WeaselTV theme the colour
     * scheme's primary is the section accent (`ProvideNeonAccent`), elsewhere the theme primary.
     */
    fun tonalSurface(
        elevationDp: Float,
        accent: Int,
    ): Int {
        val palette = AppTheme.palette
        val alpha = ((4.5f * ln(elevationDp + 1f)) + 2f) / 100f
        return compositeOver(withAlpha(if (neon) accent else palette.primary, alpha), palette.surface)
    }

    /** The settings panel background: Neon `stage`, otherwise the surface at 1dp elevation */
    val panelBackground: Int get() = if (neon) NeonColors.STAGE else surfaceAt(1f)

    /** The page behind the panel (`MaterialTheme.colorScheme.background`) */
    val pageBackground: Int get() = AppTheme.palette.background

    /** Row label colour at rest */
    val textColor: Int get() = if (neon) NeonColors.TEXT else AppTheme.palette.onSurface

    /** Row label colour while focused: Neon keeps `text`; tv-material3 rows switch to `inverseOnSurface` */
    val focusedTextColor: Int get() = if (neon) NeonColors.TEXT else AppTheme.palette.inverseOnSurface

    /**
     * Row summary colour: the Neon value is the page accent (grey in the bold look); other themes keep the content
     * colour
     */
    fun summaryColor(accent: Int): Int =
        when {
            bold(accent) -> BOLD_VALUE
            neon -> accent
            else -> withAlpha(AppTheme.palette.onSurface, .8f)
        }

    fun focusedSummaryColor(accent: Int): Int =
        when {
            bold(accent) -> ON_FILL
            neon -> accent
            else -> withAlpha(AppTheme.palette.inverseOnSurface, .8f)
        }

    private val rowStates =
        arrayOf(
            intArrayOf(-android.R.attr.state_enabled),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(),
        )
    private val titleColorCache = java.util.concurrent.ConcurrentHashMap<Long, ColorStateList>()
    private val summaryColorCache = java.util.concurrent.ConcurrentHashMap<Long, ColorStateList>()
    private val onFillColorCache = java.util.concurrent.ConcurrentHashMap<Int, ColorStateList>()

    private data class FontHeightKey(
        val typeface: android.graphics.Typeface?,
        val sizeBits: Int,
    )

    private val fontHeightCache = java.util.concurrent.ConcurrentHashMap<FontHeightKey, Int>()

    /** Label colours; [accent] picks the bold look's dark label on the focused row */
    fun titleColors(accent: Int? = null): ColorStateList {
        val isBold = bold(accent)
        val key = (AppTheme.theme.ordinal.toLong() shl 1) or if (isBold) 1L else 0L
        return titleColorCache.getOrPut(key) {
            val focused = if (isBold) ON_FILL else focusedTextColor
            ColorStateList(
                rowStates,
                intArrayOf(withAlpha(textColor, NeonColors.DISABLED_ALPHA), focused, focused, textColor),
            )
        }
    }

    fun summaryColors(accent: Int): ColorStateList {
        val key = (AppTheme.theme.ordinal.toLong() shl 32) or (accent.toLong() and 0xFFFFFFFFL)
        return summaryColorCache.getOrPut(key) {
            ColorStateList(
                rowStates,
                intArrayOf(
                    withAlpha(summaryColor(accent), NeonColors.DISABLED_ALPHA),
                    focusedSummaryColor(accent),
                    focusedSummaryColor(accent),
                    summaryColor(accent),
                ),
            )
        }
    }

    /** A row's label: Neon `settingsLabel` (Exo 2 17 / 500 / 1.3), otherwise `titleSmall` */
    fun styleTitle(
        view: TextView,
        accent: Int? = null,
    ) {
        if (neon) {
            view.setFont(17f, 500, 1.3f)
        } else {
            view.applyTextRole(TextRole.TITLE_SMALL)
        }
        view.setTextColor(titleColors(accent))
    }

    /**
     * A row's value: Neon `settingsValue` (Exo 2 15 / 600 / 1.3, accent), otherwise `bodySmall`. In the bold look
     * the line under a title only describes the setting (`row-subtitle`, Exo 2 14 / 400, grey); values sit at the
     * row's end ([styleValue]).
     */
    fun styleSummary(
        view: TextView,
        accent: Int,
    ) {
        if (bold(accent)) {
            view.setFont(14f, 400, 1.2f)
        } else if (neon) {
            view.setFont(15f, 600, 1.3f)
        } else {
            view.applyTextRole(TextRole.BODY_SMALL)
        }
        view.setTextColor(summaryColors(accent))
    }

    /**
     * The current value at the end of a bold row (`settings-value`, Exo 2 16 / 600 in the accent, dark on the focused
     * row); elsewhere a row's value is its summary ([styleSummary]).
     */
    fun styleValue(
        view: TextView,
        accent: Int,
    ) {
        if (!bold(accent)) return styleSummary(view, accent)
        view.setFont(16f, 600, 1.25f)
        view.setTextColor(onFillColors(accent))
    }

    /**
     * A bold row's trailing text: grey (Exo 2 16 / 500, a hub row's `wtv-hubrow__subtitle`) or [color], dark on the
     * focused row
     */
    fun styleTrailing(
        view: TextView,
        accent: Int,
        color: Int = BOLD_VALUE,
        weight: Int = 500,
    ) {
        if (!bold(accent)) return styleSummary(view, accent)
        view.setFont(16f, weight, 1.25f)
        view.setTextColor(onFillColors(color))
    }

    /** [color] at rest, [ON_FILL] on the focused (solid accent) row, faded when disabled */
    fun onFillColors(color: Int): ColorStateList =
        onFillColorCache.getOrPut(color) {
            ColorStateList(
                rowStates,
                intArrayOf(withAlpha(color, NeonColors.DISABLED_ALPHA), ON_FILL, ON_FILL, color),
            )
        }

    /**
     * A group heading: Neon `titleMedium` at 22 / 28 bold, otherwise `titleMedium`. The bold look's headings are
     * small tracked capitals in the accent (Exo 2 14 / 700, like the phone apps' section labels).
     */
    fun styleCategory(
        view: TextView,
        accent: Int? = null,
    ) {
        view.isAllCaps = bold(accent)
        if (bold(accent)) {
            view.setFont(14f, 700, 1.25f)
            view.letterSpacing = BOLD_HEADING_TRACKING
            view.setTextColor(accent!!)
            return
        }
        if (neon) {
            view.applyTextRole(TextRole.TITLE_MEDIUM, sizeSp = 22f, weight = 700)
            view.setLineHeightPx(view.context, 28f)
        } else {
            view.applyTextRole(TextRole.TITLE_MEDIUM)
        }
        view.setTextColor(AppTheme.palette.onSurface)
    }

    /** Body text in panels and dialogs */
    fun styleBody(view: TextView) {
        view.applyTextRole(TextRole.BODY_MEDIUM)
        view.setTextColor(AppTheme.palette.onSurface)
    }

    /** Exo 2 (or the platform font) at [sizeSp] / [weight] with a [lineHeight] multiple, no tracking */
    fun TextView.setFont(
        sizeSp: Float,
        weight: Int,
        lineHeight: Float,
    ) {
        val tf = AppFonts.body(context, weight)
        if (typeface !== tf) typeface = tf
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, context.resources.displayMetrics)
        if (textSize != px) setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        if (letterSpacing != 0f) letterSpacing = 0f
        setLineHeightPx(context, sizeSp * lineHeight)
    }

    fun TextView.setLineHeightPx(
        context: Context,
        lineHeightSp: Float,
    ) {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, lineHeightSp, context.resources.displayMetrics)
        val fontHeight =
            fontHeightCache.getOrPut(FontHeightKey(typeface, java.lang.Float.floatToIntBits(textSize))) {
                paint.getFontMetricsInt(null)
            }
        val extra = if (px.toInt() != fontHeight) px - fontHeight else 0f
        if (lineSpacingExtra != extra || lineSpacingMultiplier != 1f) setLineSpacing(extra, 1f)
    }

    /** [title] after a Font Awesome [glyph] (the leading icons of the old rows) */
    fun glyphTitle(
        context: Context,
        glyph: CharSequence,
        title: CharSequence,
        glyphVisible: Boolean = true,
    ): CharSequence =
        android.text.SpannableStringBuilder().apply {
            append(glyph)
            setSpan(GlyphSpan(AppFonts.icons(context)), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (!glyphVisible) {
                // Keeps its width so the titles line up (an unselected choice's check)
                setSpan(android.text.style.ForegroundColorSpan(0), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            append("   ")
            append(title)
        }

    /** The section accent's paired glow colour (`neonGlowAccent`) */
    fun glowFor(accent: Int): Int = NeonSections.glowFor(accent)

    /** A settings row's background: [SettingsRowBackground] in the page accent */
    fun rowBackground(
        context: Context,
        accent: Int,
    ): Drawable = SettingsRowBackground(context, accent)

    /** Applies the row background and the focus scale of the stock tv-material3 list item (Neon rows do not scale) */
    fun decorateRow(
        row: View,
        accent: Int,
    ) {
        row.background = rowBackground(row.context, accent)
        if (!neon) {
            row.setOnFocusChangeListener { v, hasFocus ->
                v
                    .animate()
                    .scaleX(if (hasFocus) LIST_ITEM_FOCUS_SCALE else 1f)
                    .scaleY(if (hasFocus) LIST_ITEM_FOCUS_SCALE else 1f)
                    .setDuration(NeonColors.FOCUS_MS)
                    .start()
            }
        }
    }

    /** A filled surface with the given corner radius, for dialogs, cards and the notes pane */
    fun surface(
        context: Context,
        color: Int,
        radiusDp: Float = if (neon) 0f else 16f,
    ): Drawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = context.dpF(radiusDp)
        }

    /** A bold section card's fill (`settings-panel`), corner radius, 1dp border and row dividers (Option B) */
    const val CARD_FILL = 0xFF141719.toInt()
    const val CARD_RADIUS_DP = 17f
    const val CARD_BORDER_ALPHA = .5f
    const val CARD_DIVIDER_ALPHA = .18f

    /** The bold look's heading tracking (2.5px on 18px in the approved mockup) */
    const val BOLD_HEADING_TRACKING = .14f

    /** tv-material3 `ListItemDefaults.scale` focused scale */
    const val LIST_ITEM_FOCUS_SCALE = 1.02f

    /** The Neon row focus glow spread (`NeonBoard.GlowSpec.RowFocus`) and strength (`ROW_FOCUS_ALPHA`) */
    const val ROW_GLOW_DP = 10f
    const val ROW_GLOW_ALPHA = .85f

    /**
     * The focused row pulses (owner, 2026-12-05: the highlight was hard to find): one breath every [FOCUS_PULSE_MS],
     * the glow swelling from [PULSE_GLOW_LOW]× to [PULSE_GLOW_HIGH]× its spread and strength, and the fill lifting
     * [PULSE_FILL_LIFT] towards white at the peak. Steady at the peak when the system turns animations off.
     */
    const val FOCUS_PULSE_MS = 1600L
    const val PULSE_GLOW_LOW = .7f
    const val PULSE_GLOW_HIGH = 1.6f
    const val PULSE_FILL_LIFT = .32f

    /** The old `DialogListEdge`: vertical room for the first and last rows' focus border and glow */
    const val LIST_EDGE_DP = 20

    /**
     * Keeps a settings list's rows inside the list (owner, 2026-11-30: Application Theme's choices scrolled up over
     * the panel title). The list lets its rows draw past their own edges for the focused row's glow, and its parents
     * don't clip it, so a row scrolled off the top would draw over the heading. The glow still fits: the list's
     * padding ([LIST_EDGE_DP] and the side padding) is wider than [ROW_GLOW_DP].
     */
    fun clipToOwnBounds(list: View) {
        list.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            view.clipBounds = Rect(0, 0, right - left, bottom - top)
        }
    }
}

/** A row background that a section card ([SettingsCards]) tells where in the card its row sits */
internal interface SettingsCardEdges {
    /**
     * [inCard]: the row is in a card; [first] / [last]: it is the card's top / bottom row, so the focused fill takes
     * the card's rounded corners there and the glow stays inside the card. Returns whether anything changed.
     */
    fun setCardEdges(
        inCard: Boolean,
        first: Boolean,
        last: Boolean,
    ): Boolean
}

/**
 * The settings row background (`neonListItemColors/Border/Glow` on the WeaselTV theme, the stock tv-material3 list
 * item otherwise): transparent at rest; focused or pressed it is `chipOn(accent)` with a 1dp accent border and a
 * 10dp accent glow drawn outside the row (Neon, square corners), or `inverseSurface` with 8dp corners. In the
 * Settings area's bold look ([SettingsLook.bold]) it is the solid accent in the same glow, without the border; inside
 * a section card ([SettingsCardEdges]) the fill takes the card's rounded corners on its first and last row and the
 * glow spreads only over the neighbouring rows of the card (the card clips it, as `overflow: hidden` does in the
 * design).
 *
 * While focused the row pulses ([SettingsLook.FOCUS_PULSE_MS]).
 *
 * The glow paints outside the view, so the list holding the rows must not clip its children.
 */
internal class SettingsRowBackground(
    context: Context,
    internal val accent: Int,
) : Drawable(),
    SettingsCardEdges {
    internal val theme = AppTheme.theme
    private val neon = SettingsLook.neon
    private val bold = SettingsLook.bold(accent)
    private val density = context.resources.displayMetrics.density
    private val radius = if (neon) 0f else 8f * density
    private val border = ApprovedHomeLayout.CARD_APPEARANCE.borderWidthDp * density
    private val glowSpread = SettingsLook.ROW_GLOW_DP * density

    /** The card's inner corner radius (inside its 1dp border) */
    private val cardRadius = (SettingsLook.CARD_RADIUS_DP - 1f) * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val path = android.graphics.Path()
    private val radii = FloatArray(8)
    private var active = false
    private var disabled = false
    private var inCard = false
    private var cardFirst = false
    private var cardLast = false

    /** 1 at the peak of the focus pulse, 0 at its low */
    private var pulse = 1f
    private var pulseAnimator: ValueAnimator? = null

    override fun setCardEdges(
        inCard: Boolean,
        first: Boolean,
        last: Boolean,
    ): Boolean {
        if (inCard == this.inCard && first == cardFirst && last == cardLast) return false
        this.inCard = inCard
        cardFirst = first
        cardLast = last
        if (active) invalidateSelf()
        return true
    }

    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean {
        val focused = state.contains(android.R.attr.state_focused) || state.contains(android.R.attr.state_pressed)
        val off = !state.contains(android.R.attr.state_enabled)
        val changed = focused != active || off != disabled
        active = focused
        disabled = off
        if (changed) {
            updatePulse()
            invalidateSelf()
        }
        return changed
    }

    override fun setVisible(
        visible: Boolean,
        restart: Boolean,
    ): Boolean {
        val changed = super.setVisible(visible, restart)
        updatePulse()
        return changed
    }

    /** Runs the pulse only while the row is focused and on screen; it starts at the peak so focus lands bright */
    private fun updatePulse() {
        val run = active && !disabled && isVisible
        if (!run) {
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulse = 1f
            return
        }
        if (pulseAnimator != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) {
            pulse = 1f
            return
        }
        pulseAnimator =
            ValueAnimator.ofFloat(1f, 0f).apply {
                duration = SettingsLook.FOCUS_PULSE_MS / 2
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    pulse = it.animatedValue as Float
                    invalidateSelf()
                }
                start()
            }
    }

    private val pulseScale: Float
        get() = SettingsLook.PULSE_GLOW_LOW + (SettingsLook.PULSE_GLOW_HIGH - SettingsLook.PULSE_GLOW_LOW) * pulse

    /** The accent fill, lifted towards white at the pulse's peak */
    private fun pulsedFill(color: Int): Int = compositeOver(withAlpha(Color.WHITE, SettingsLook.PULSE_FILL_LIFT * pulse), color)

    override fun draw(canvas: Canvas) {
        if (!active) return
        rect.set(bounds)
        val spread = glowSpread * pulseScale
        if (bold && inCard) {
            // A row of a section card: the glow over the card's other rows only, the corners of the card
            val save = canvas.save()
            canvas.clipRect(
                rect.left,
                if (cardFirst) rect.top else rect.top - spread,
                rect.right,
                if (cardLast) rect.bottom else rect.bottom + spread,
            )
            // Only around the row: its rounded corners stay clear
            @Suppress("DEPRECATION")
            canvas.clipRect(rect, android.graphics.Region.Op.DIFFERENCE)
            drawGlow(canvas)
            canvas.restoreToCount(save)
            val top = if (cardFirst) cardRadius else 0f
            val bottom = if (cardLast) cardRadius else 0f
            radii.fill(top, 0, 4)
            radii.fill(bottom, 4, 8)
            path.reset()
            path.addRoundRect(rect, radii, android.graphics.Path.Direction.CW)
            fill.color = pulsedFill(accent)
            canvas.drawPath(path, fill)
        } else if (bold) {
            // The bold look: a solid accent row in its glow, no outline
            drawGlow(canvas)
            fill.color = pulsedFill(accent)
            canvas.drawRect(rect, fill)
        } else if (neon) {
            drawGlow(canvas)
            fill.color = NeonColors.chipOn(accent)
            canvas.drawRect(rect, fill)
            stroke.color = accent
            stroke.strokeWidth = border
            val half = border / 2f
            canvas.drawRect(rect.left + half, rect.top + half, rect.right - half, rect.bottom - half, stroke)
        } else {
            fill.color = AppTheme.palette.inverseSurface
            canvas.drawRoundRect(rect, radius, radius, fill)
        }
    }

    /** A soft glow: rings fading out around the row (the tv-material3 `Glow`), as wide and strong as the pulse is */
    private fun drawGlow(canvas: Canvas) {
        val glow = SettingsLook.glowFor(accent)
        val scale = pulseScale
        val spread = glowSpread * scale
        val steps = 10
        val step = spread / steps
        stroke.strokeWidth = step + .5f
        for (i in 0 until steps) {
            val distance = step * (i + .5f)
            val strength = (1f - distance / spread).coerceIn(0f, 1f)
            stroke.color = withAlpha(glow, (SettingsLook.ROW_GLOW_ALPHA * strength * strength * .5f * scale).coerceAtMost(1f))
            canvas.drawRect(
                rect.left - distance,
                rect.top - distance,
                rect.right + distance,
                rect.bottom + distance,
                stroke,
            )
        }
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * The Neon section rule under a panel title (`NeonRule`): a 3dp accent line with a 10dp glow fading up into the
 * space above it. The view is 10dp tall with the line along its bottom; place it with a -7dp top margin so the line
 * sits where the old 3dp rule did. Draws nothing on the other themes.
 */
internal class SettingsRuleView(
    context: Context,
    accent: Int,
) : View(context) {
    private val linePaint = Paint().apply { color = accent }
    private val glowPaint = Paint()
    private val thickness = context.dpF(ApprovedHomeLayout.DIVIDER_THICKNESS_DP.toFloat())

    var accent: Int = accent
        set(value) {
            field = value
            linePaint.color = value
            updateGlow(height)
            invalidate()
        }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            context.dp(ApprovedHomeLayout.DIVIDER_GLOW_DP),
        )
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) = updateGlow(h)

    private fun updateGlow(h: Int) {
        if (h <= 0) return
        val strength = ApprovedHomeLayout.DIVIDER_GLOW_STRENGTH / 100f
        glowPaint.shader =
            LinearGradient(
                0f,
                0f,
                0f,
                h.toFloat(),
                0x00000000,
                withAlpha(SettingsLook.glowFor(accent), strength),
                Shader.TileMode.CLAMP,
            )
    }

    override fun onDraw(canvas: Canvas) {
        if (!SettingsLook.neon) return
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowPaint)
        canvas.drawRect(0f, height - thickness, width.toFloat(), height.toFloat(), linePaint)
    }
}

/** Draws its text in [typeface] (a `TypefaceSpan(Typeface)` that works below API 28) */
internal class GlyphSpan(
    private val typeface: android.graphics.Typeface,
) : android.text.style.MetricAffectingSpan() {
    override fun updateDrawState(paint: android.text.TextPaint) {
        paint.typeface = typeface
    }

    override fun updateMeasureState(paint: android.text.TextPaint) {
        paint.typeface = typeface
    }
}
