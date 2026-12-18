package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import java.util.Locale

/*
 * The cards of the main Settings page that are not rows (Option B, 2026-12-03): the Status card (who is signed in to
 * which server) and the release notes beside About's rows. They draw their own card ([SettingsStandalone]) and never
 * take the focus.
 */

/** The colours and measures of these cards (the phone design's `.px-status` and section card) */
internal object SettingsCardLook {
    const val CARD = 0xFF141719.toInt()
    const val TEXT = NeonColors.TEXT
    const val MID = NeonColors.MID
    const val ON_ACCENT = NeonColors.ON_ACCENT
    const val PLEX = NeonColors.VOLT
    const val RADIUS_DP = 17f
    const val DIVIDER_ALPHA = .18f
}

/**
 * The Status card: a yellow CONNECTED pill and the WEASEL+PLEX wordmark, "Signed in as" with the profile's name, a
 * divider, then "Server" with the server's host. #141719 with a 1.5dp accent border, 17dp corners and a soft glow.
 */
internal class SettingsStatusCardPreference(
    context: Context,
) : Preference(context),
    SettingsStandalone {
    var accent: Int = RailAccents.SETTINGS

    /** A profile is signed in to a server */
    var connected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    var profileName: CharSequence? = null
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    var serverHost: CharSequence? = null
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    init {
        layoutResource = R.layout.settings_standalone_card
        isPersistent = false
        isSelectable = false
        isIconSpaceReserved = false
    }

    private class StatusCardViews(
        val pill: View,
        val pillBg: GradientDrawable,
        val profileLabel: TextView,
        val profileValue: TextView,
        val divider: View,
        val serverLabel: TextView,
        val serverValue: TextView,
        var accent: Int,
    )

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val frame = holder.itemView as ViewGroup
        val ctx = frame.context
        frame.isFocusable = false
        val existingBg = frame.background as? SettingsCardBackground
        if (existingBg == null || existingBg.accent != accent) {
            frame.background = SettingsCardBackground(ctx, accent, borderDp = 1.5f, glow = true)
        }
        val views =
            (frame.tag as? StatusCardViews) ?: run {
                frame.removeAllViews()
                val created = buildViews(ctx)
                frame.addView(
                    created.first,
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
                )
                created.second.also { frame.tag = it }
            }
        if (views.accent != accent) {
            views.accent = accent
            views.pillBg.setColor(accent)
            views.divider.setBackgroundColor(withAlpha(accent, SettingsCardLook.DIVIDER_ALPHA))
        }
        views.pill.visibility = if (connected) View.VISIBLE else View.GONE
        val name = profileName
        val hasProfile = name != null
        views.profileLabel.visibility = if (hasProfile) View.VISIBLE else View.GONE
        views.profileValue.visibility = if (hasProfile) View.VISIBLE else View.GONE
        if (hasProfile && views.profileValue.text != name) views.profileValue.text = name
        val host = serverHost
        val hasServer = host != null
        views.divider.visibility = if (hasProfile && hasServer) View.VISIBLE else View.GONE
        views.serverLabel.visibility = if (hasServer) View.VISIBLE else View.GONE
        views.serverValue.visibility = if (hasServer) View.VISIBLE else View.GONE
        if (hasServer) {
            val wantTop = if (hasProfile) 0 else ctx.dp(21)
            val lp = views.serverLabel.layoutParams as LinearLayout.LayoutParams
            if (lp.topMargin != wantTop) {
                lp.topMargin = wantTop
                views.serverLabel.layoutParams = lp
            }
            if (views.serverValue.text != host) views.serverValue.text = host
        }
    }

    private fun buildViews(ctx: Context): Pair<View, StatusCardViews> {
        val pillBg =
            GradientDrawable().apply {
                setColor(accent)
                cornerRadius = ctx.dpF(PILL_DP / 2f)
            }
        val pillView = pill(ctx, pillBg)
        val profileLabel = text(ctx, ctx.getString(R.string.settings_signed_in_as), 16f, 400, SettingsCardLook.MID)
        val profileValue = text(ctx, "", 28f, 700, SettingsCardLook.TEXT)
        val divider = View(ctx).apply { setBackgroundColor(withAlpha(accent, SettingsCardLook.DIVIDER_ALPHA)) }
        val serverLabel = text(ctx, ctx.getString(R.string.settings_server), 16f, 400, SettingsCardLook.MID)
        val serverValue = text(ctx, "", 22f, 700, SettingsCardLook.TEXT)
        val root =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(17), ctx.dp(17), ctx.dp(17), ctx.dp(19))
                val top =
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = ctx.dp(PILL_DP)
                    }
                top.addView(pillView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(PILL_DP)))
                top.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
                top.addView(wordmark(ctx))
                addView(top)
                addView(profileLabel, margins(ctx, top = 21))
                addView(profileValue, margins(ctx, top = 4))
                addView(
                    divider,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)).apply {
                        topMargin = ctx.dp(17)
                        bottomMargin = ctx.dp(15)
                    },
                )
                addView(serverLabel, margins(ctx, top = 0))
                addView(serverValue, margins(ctx, top = 4))
            }
        return root to StatusCardViews(pillView, pillBg, profileLabel, profileValue, divider, serverLabel, serverValue, accent)
    }

    /** The yellow CONNECTED pill: a dark dot and tracked capitals */
    private fun pill(
        ctx: Context,
        pillBg: GradientDrawable,
    ): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(15), 0, ctx.dp(15), 0)
            background = pillBg
            addView(
                View(ctx).apply {
                    background =
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(SettingsCardLook.ON_ACCENT)
                        }
                },
                LinearLayout.LayoutParams(ctx.dp(DOT_DP), ctx.dp(DOT_DP)).apply { marginEnd = ctx.dp(DOT_DP) },
            )
            addView(
                text(
                    ctx,
                    ctx.getString(R.string.settings_connected).uppercase(Locale.getDefault()),
                    14f,
                    700,
                    SettingsCardLook.ON_ACCENT,
                ).apply {
                    letterSpacing = PILL_TRACKING
                },
            )
        }

    /** WEASEL in the text colour and PLEX in volt, in the display font like the app's brand row */
    private fun wordmark(ctx: Context): TextView =
        AppCompatTextView(ctx).apply {
            text =
                SpannableStringBuilder("WEASELPLEX").apply {
                    setSpan(ForegroundColorSpan(SettingsCardLook.TEXT), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(SettingsCardLook.PLEX), 6, 10, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            typeface = AppFonts.display(ctx)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, WORDMARK_SP)
            letterSpacing = .06f
            maxLines = 1
            includeFontPadding = false
            contentDescription = "WeaselPlex"
        }

    private fun text(
        ctx: Context,
        value: CharSequence,
        sizeSp: Float,
        weight: Int,
        color: Int,
    ): TextView =
        AppCompatTextView(ctx).apply {
            text = value
            typeface = AppFonts.body(ctx, weight)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    private fun margins(
        ctx: Context,
        top: Int,
    ) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = ctx.dp(top)
    }

    private companion object {
        const val PILL_DP = 32
        const val DOT_DP = 8.5f
        const val PILL_TRACKING = .16f
        const val WORDMARK_SP = 20f
    }
}

/**
 * Release notes in their own card (About's end column), styled as the notes beside "Install update" were (the notes
 * start with their version's heading). Long notes are cut at [maxHeightFraction] of the screen with a fading edge, as
 * the old side pane cut them.
 */
internal class SettingsNotesPreference(
    context: Context,
) : Preference(context),
    SettingsStandalone {
    var accent: Int = RailAccents.SETTINGS

    var notes: CharSequence? = null
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }

    private val maxHeightFraction = .6f

    init {
        layoutResource = R.layout.settings_standalone_card
        isPersistent = false
        isSelectable = false
        isIconSpaceReserved = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val frame = holder.itemView as ViewGroup
        val ctx = frame.context
        frame.isFocusable = false
        frame.removeAllViews()
        frame.background = SettingsCardBackground(ctx, accent, borderDp = 1f, borderAlpha = .5f, glow = false)
        val column =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val pad = ctx.dp(16)
                setPadding(pad, pad, pad, pad)
            }
        column.addView(
            AppCompatTextView(ctx).apply {
                SettingsMarkdown.styleNotes(this)
                text = notes
                maxHeight = (ctx.resources.displayMetrics.heightPixels * maxHeightFraction).toInt()
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(ctx.dp(32))
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        frame.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
}

/**
 * A standalone card: #141719 with an accent border and 17dp corners; the Status card also has a soft accent glow
 * drawn outside it (the list leaves room for it and doesn't clip it).
 */
internal class SettingsCardBackground(
    context: Context,
    internal val accent: Int,
    borderDp: Float,
    private val borderAlpha: Float = 1f,
    private val glow: Boolean,
) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val radius = SettingsCardLook.RADIUS_DP * density
    private val border = borderDp * density
    private val glowSpread = GLOW_DP * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SettingsCardLook.CARD }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        if (glow) {
            val steps = 10
            val step = glowSpread / steps
            stroke.strokeWidth = step + .5f
            for (i in 0 until steps) {
                val distance = step * (i + .5f)
                val strength = (1f - distance / glowSpread).coerceIn(0f, 1f)
                stroke.color = withAlpha(accent, GLOW_ALPHA * strength * strength)
                canvas.drawRoundRect(
                    rect.left - distance,
                    rect.top - distance,
                    rect.right + distance,
                    rect.bottom + distance,
                    radius + distance,
                    radius + distance,
                    stroke,
                )
            }
        }
        canvas.drawRoundRect(rect, radius, radius, fill)
        stroke.color = withAlpha(accent, borderAlpha)
        stroke.strokeWidth = border
        val half = border / 2f
        canvas.drawRoundRect(rect.left + half, rect.top + half, rect.right - half, rect.bottom - half, radius - half, radius - half, stroke)
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        /** `0 0 14px` at 22 % on the board */
        const val GLOW_DP = 10f
        const val GLOW_ALPHA = .22f
    }
}
