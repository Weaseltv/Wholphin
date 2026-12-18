package com.github.damontecres.wholphin.leanback.settings

import android.annotation.SuppressLint
import android.content.Context
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import com.github.damontecres.wholphin.leanback.settings.SettingsLook.setLineHeightPx
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.Christmas
import com.github.damontecres.wholphin.leanback.theme.ChristmasHeading
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import java.util.Locale

/**
 * The heading of every settings panel (the old `PreferencePanelHeader`). On the WeaselTV theme: the title in
 * upper case, Audiowide 40sp shrinking to fit up to three lines without breaking a word (down to 18sp), 32dp from
 * the panel edges, with the Neon section rule 6dp below. Other themes: `headlineSmall`, centred.
 */
@SuppressLint("ViewConstructor")
internal class SettingsPanelHeader(
    context: Context,
    accent: Int,
    /** Home settings' plain `titleLarge` heading (the old `TitleText`) instead of the panel heading */
    private val plain: Boolean = false,
) : LinearLayout(context) {
    private val titleView: TextView
    private val neon = SettingsLook.neon && !plain
    private var rule: SettingsRuleView? = null

    /** The page accent (the rule, and the title in the Settings area's bold look) */
    var accent: Int = accent
        set(value) {
            field = value
            rule?.accent = value
            styleBoldTitle()
        }

    /** The bold look ([SettingsLook.bold]): the title in the accent with a soft glow, otherwise as built */
    private fun styleBoldTitle() {
        if (!neon) return
        if (SettingsLook.bold(accent)) {
            titleView.setTextColor(accent)
            titleView.setShadowLayer(
                resources.displayMetrics.density * BOLD_TITLE_GLOW_DP,
                0f,
                0f,
                withAlpha(SettingsLook.glowFor(accent), BOLD_TITLE_GLOW_ALPHA),
            )
        } else {
            titleView.setTextColor(AppTheme.palette.onSurface)
            titleView.setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    init {
        orientation = VERTICAL
        if (plain) setPadding(0, context.dp(8), 0, context.dp(4)) else setPadding(0, context.dp(8), 0, context.dp(8))
        clipChildren = false
        clipToPadding = false
        titleView =
            if (plain) {
                AppCompatTextView(context).apply {
                    applyTextRole(TextRole.TITLE_LARGE)
                    setTextColor(AppTheme.palette.onSurface)
                    setPadding(context.dp(8), 0, context.dp(8), 0)
                }
            } else if (neon) {
                FittedTitleView(context).apply {
                    setPadding(context.dp(32), 0, context.dp(32), 0)
                }
            } else {
                AppCompatTextView(context).apply {
                    applyTextRole(TextRole.HEADLINE_SMALL)
                    gravity = Gravity.CENTER_HORIZONTAL
                    setTextColor(AppTheme.palette.onSurface)
                }
            }
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (neon) {
            ChristmasHeading(titleView)
            val rule = SettingsRuleView(context, accent).also { this.rule = it }
            addView(
                rule,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    // The rule view is the 10dp glow with the 3dp line at its bottom: the line sits 6dp under the title
                    topMargin = context.dp(6) - (context.dp(10) - context.dp(3))
                },
            )
        }
        styleBoldTitle()
    }

    var title: CharSequence
        get() = titleView.text
        set(value) {
            titleView.text = if (neon) value.toString().uppercase(Locale.getDefault()) else value
        }

    private companion object {
        /** The bold title's glow (10px at 40 % in the approved mockup) */
        const val BOLD_TITLE_GLOW_DP = 8f
        const val BOLD_TITLE_GLOW_ALPHA = .4f
    }
}

/**
 * A title that picks the largest size from 40sp down to 18sp at which every word fits the width and the text takes
 * at most three lines (the old `FittedPanelTitle`), with a 1.25 line height and the display font.
 */
internal class FittedTitleView(
    context: Context,
) : AppCompatTextView(context) {
    private var fittedFor: Pair<Int, CharSequence>? = null

    init {
        typeface = AppFonts.display(context)
        letterSpacing = .06f
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(AppTheme.palette.onSurface)
        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        applySize(MAX_SP)
    }

    private fun applySize(sp: Float) {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setLineHeightPx(context, sp * 1.25f)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        if (width > 0 && fittedFor != (width to text)) {
            fittedFor = width to text
            applySize(fit(width))
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun fit(width: Int): Float {
        val content = text?.toString().orEmpty()
        val words = content.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val paint = TextPaint(paint)
        val metrics = resources.displayMetrics
        var size = MAX_SP
        while (size > MIN_SP) {
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, metrics)
            val longest = words.maxOfOrNull { paint.measureText(it) } ?: 0f
            if (longest <= width) {
                val layout =
                    StaticLayout.Builder
                        .obtain(content, 0, content.length, paint, width)
                        .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                        .build()
                if (layout.lineCount <= 3) return size
            }
            size -= 1f
        }
        return MIN_SP
    }

    private companion object {
        const val MAX_SP = 40f
        const val MIN_SP = 18f
    }
}

/**
 * The heading of a full settings page (Option B, 2026-12-03, the phone design's `SettingsHeading`): the page or level
 * title in Audiowide capitals (22sp, #F2F5F9 in a soft yellow glow), the WeaselPlex crest at the far end of the row
 * and, 19dp below, a 4dp rule in the accent with a 16dp glow. The rule runs the full width of the screen (owner,
 * 2026-12-05: it stopped short on both sides): it reaches [ruleBleed] past the heading's sides, the page margin the
 * heading sits in. It never takes focus.
 */
@SuppressLint("ViewConstructor")
internal class SettingsPageHeading(
    context: Context,
    accent: Int,
    ruleBleed: Int = 0,
) : LinearLayout(context) {
    private val titleView: TextView
    private val rule: PageRuleView

    /** The page accent (the title's glow and the rule) */
    var accent: Int = accent
        set(value) {
            field = value
            rule.accent = value
            glowTitle()
        }

    var title: CharSequence
        get() = titleView.text
        set(value) {
            titleView.text = value.toString().uppercase(Locale.getDefault())
        }

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        val row =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(TITLE_ROW_MIN_DP)
                clipChildren = false
                clipToPadding = false
            }
        titleView =
            AppCompatTextView(context).apply {
                typeface = AppFonts.display(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_SP)
                letterSpacing = TITLE_TRACKING
                setTextColor(com.github.damontecres.wholphin.leanback.theme.NeonColors.TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
        row.addView(
            titleView,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(CREST_GAP_DP) },
        )
        if (SettingsIcons.hasCrest(context)) {
            var shownChristmas = Christmas.active
            val initial =
                if (shownChristmas) {
                    Christmas.drawable(context, "mascot") ?: SettingsIcons.crest(context)
                } else {
                    SettingsIcons.crest(context)
                }
            if (initial != null) {
                row.addView(
                    android.widget.ImageView(context).apply {
                        setImageDrawable(initial)
                        Christmas.observe(this) { active ->
                            if (active != shownChristmas) {
                                shownChristmas = active
                                setImageDrawable(
                                    if (active) {
                                        Christmas.drawable(context, "mascot") ?: SettingsIcons.crest(context)
                                    } else {
                                        SettingsIcons.crest(context)
                                    },
                                )
                            }
                        }
                        adjustViewBounds = true
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(CREST_DP)),
                )
            }
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        rule = PageRuleView(context, accent)
        addView(
            rule,
            LayoutParams(LayoutParams.MATCH_PARENT, context.dp(RULE_DP)).apply {
                topMargin = context.dp(RULE_GAP_DP)
                marginStart = -ruleBleed
                marginEnd = -ruleBleed
            },
        )
        glowTitle()
    }

    private fun glowTitle() {
        titleView.setShadowLayer(
            resources.displayMetrics.density * TITLE_GLOW_DP,
            0f,
            0f,
            withAlpha(accent, TITLE_GLOW_ALPHA),
        )
    }

    /** The 4dp rule with its glow drawn around it, outside the view (the parents don't clip) */
    private class PageRuleView(
        context: Context,
        accent: Int,
    ) : android.view.View(context) {
        private val line = android.graphics.Paint().apply { color = accent }
        private val glowAbove = android.graphics.Paint()
        private val glowBelow = android.graphics.Paint()
        private val spread = context.resources.displayMetrics.density * RULE_GLOW_DP

        var accent: Int = accent
            set(value) {
                field = value
                line.color = value
                updateGlow()
                invalidate()
            }

        override fun onSizeChanged(
            w: Int,
            h: Int,
            oldw: Int,
            oldh: Int,
        ) = updateGlow()

        private fun updateGlow() {
            val h = height.toFloat()
            val strong = withAlpha(accent, RULE_GLOW_ALPHA)
            val clear = withAlpha(accent, 0f)
            glowAbove.shader =
                android.graphics.LinearGradient(0f, -spread, 0f, 0f, clear, strong, android.graphics.Shader.TileMode.CLAMP)
            glowBelow.shader =
                android.graphics.LinearGradient(0f, h, 0f, h + spread, strong, clear, android.graphics.Shader.TileMode.CLAMP)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, -spread, w, 0f, glowAbove)
            canvas.drawRect(0f, h, w, h + spread, glowBelow)
            canvas.drawRect(0f, 0f, w, h, line)
        }
    }

    private companion object {
        /** 23.65px at 1.25x on the 1280px board */
        const val TITLE_SP = 22f
        const val TITLE_TRACKING = .06f
        const val TITLE_GLOW_DP = 11f
        const val TITLE_GLOW_ALPHA = .35f
        const val TITLE_ROW_MIN_DP = 32
        const val CREST_DP = 30
        const val CREST_GAP_DP = 17
        const val RULE_DP = 4
        const val RULE_GAP_DP = 19
        const val RULE_GLOW_DP = 12f
        const val RULE_GLOW_ALPHA = .35f
    }
}
