package com.github.damontecres.wholphin.leanback.settings

import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatTextView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import java.util.Locale

/*
 * Small private controls for the settings area (no-Compose UI, 2026-11-22). The shared CONTROLS widgets do not exist
 * in this checkout yet (runbooks/no-compose/CONTRACT.md section 3), so the settings panels use these: a text button,
 * an edit box and a confirmation dialog in the old look.
 */

/** Dialog and panel titles: Neon `dialogTitle` (Audiowide 26sp, upper case), otherwise `headlineSmall` */
internal fun TextView.styleDialogTitle(text: CharSequence) {
    if (SettingsLook.neon) {
        typeface = AppFonts.display(context)
        textSize = 26f
        letterSpacing = .06f
        this.text = text.toString().uppercase(Locale.getDefault())
    } else {
        applyTextRole(TextRole.HEADLINE_SMALL)
        this.text = text
    }
    setTextColor(AppTheme.palette.onSurface)
}

/**
 * A text button (the old `TextButton`): Neon is a square outline in `line2` that fills with `chipOn(accent)` and
 * takes the accent border when focused; other themes are tv-material3 pills (`surfaceVariant`, `onSurface` when
 * focused).
 */
internal fun settingsButton(
    context: Context,
    text: CharSequence,
    accent: Int,
    onClick: () -> Unit,
): TextView =
    if (SettingsLook.bold(accent)) {
        boldButton(context, text, accent, onClick)
    } else {
        plainButton(context, text, accent, onClick)
    }

private fun plainButton(
    context: Context,
    text: CharSequence,
    accent: Int,
    onClick: () -> Unit,
): TextView =
    AppCompatTextView(context).apply {
        this.text = text
        isFocusable = true
        isClickable = true
        gravity = Gravity.CENTER
        minHeight = context.dp(40)
        minWidth = context.dp(96)
        setPadding(context.dp(20), context.dp(8), context.dp(20), context.dp(8))
        if (SettingsLook.neon) {
            applyTextRole(TextRole.LABEL_LARGE)
        } else {
            applyTextRole(TextRole.LABEL_LARGE)
        }
        val palette = AppTheme.palette
        val (rest, focused) =
            if (SettingsLook.neon) {
                NeonColors.TEXT to NeonColors.TEXT
            } else {
                palette.onSurfaceVariant to palette.inverseOnSurface
            }
        setTextColor(
            android.content.res.ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(),
                ),
                intArrayOf(disabledColor(rest), focused, rest),
            ),
        )
        background = buttonBackground(context, accent)
        setOnClickListener { onClick() }
    }

private fun buttonBackground(
    context: Context,
    accent: Int,
): Drawable {
    val palette = AppTheme.palette
    val radius = if (SettingsLook.neon) 0f else context.dpF(20f)
    val stroke = context.dp(1)

    fun shape(
        fill: Int,
        border: Int?,
    ) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(fill)
        border?.let { setStroke(stroke, it) }
    }
    return StateListDrawable().apply {
        if (SettingsLook.neon) {
            addState(intArrayOf(android.R.attr.state_focused), shape(NeonColors.chipOn(accent), accent))
            addState(intArrayOf(android.R.attr.state_pressed), shape(NeonColors.chipOn(accent), accent))
            addState(intArrayOf(), shape(NeonColors.CARD, NeonColors.LINE2))
        } else {
            addState(intArrayOf(android.R.attr.state_focused), shape(palette.onSurface, null))
            addState(intArrayOf(android.R.attr.state_pressed), shape(palette.onSurface, null))
            addState(intArrayOf(), shape(palette.surfaceVariant, null))
        }
    }
}

/** An edit box in the old `EditTextBox` look: a filled field with a border that takes the accent when focused */
internal fun settingsEditText(
    context: Context,
    accent: Int,
): EditText =
    AppCompatEditText(context).apply {
        applyTextRole(TextRole.BODY_LARGE)
        val palette = AppTheme.palette
        setTextColor(if (SettingsLook.neon) NeonColors.TEXT else palette.onSurface)
        setHintTextColor(if (SettingsLook.neon) NeonColors.LOW else palette.onSurfaceVariant)
        val radius = if (SettingsLook.neon) 0f else context.dpF(8f)
        val stroke = context.dp(1)

        fun shape(border: Int) =
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(if (SettingsLook.neon) NeonColors.WELL else SettingsLook.surfaceAt(3f))
                setStroke(stroke, border)
            }
        background =
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(accent))
                addState(intArrayOf(), shape(if (SettingsLook.neon) NeonColors.LINE2 else palette.borderVariant))
            }
        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
    }

/**
 * A confirmation dialog (the old `ConfirmDialog`): title, optional body, Cancel and Confirm. A platform [Dialog], so
 * focus returns to the row that opened it when it closes. In the Settings area's bold look it is the centred card
 * ([SettingsDialogFrame]) with the two buttons side by side under the text.
 */
internal fun showConfirmDialog(
    context: Context,
    accent: Int,
    title: CharSequence,
    body: CharSequence?,
    bodyColor: Int? = null,
    onCancel: () -> Unit = {},
    focusCancel: Boolean = false,
    onConfirm: () -> Unit,
): Dialog {
    val bold = SettingsLook.bold(accent)
    val dialog = SettingsDialog(context, accent = accent)
    val content = dialog.column
    content.addView(
        AppCompatTextView(context).apply { if (bold) styleCardTitle(title) else styleDialogTitle(title) },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )
    if (!body.isNullOrBlank()) {
        val bodyView =
            AppCompatTextView(context).apply {
                if (bold) styleCardBody() else SettingsLook.styleBody(this)
                text = body
                bodyColor?.let { setTextColor(it) }
            }
        content.addView(
            ScrollView(context).apply {
                isFocusable = false
                addView(bodyView)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = context.dp(12)
            },
        )
    }
    val buttons =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
    val cancel =
        settingsButton(context, context.getString(R.string.cancel), accent) {
            dialog.dismiss()
            onCancel()
        }
    val confirm =
        settingsButton(context, context.getString(R.string.confirm), accent) {
            dialog.dismiss()
            onConfirm()
        }
    if (bold) {
        addCardButtons(context, buttons, cancel, confirm)
    } else {
        buttons.addView(cancel)
        buttons.addView(
            confirm,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(16)
            },
        )
    }
    content.addView(
        buttons,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(if (bold) SettingsDialogLook.SECTION_GAP_DP else 16)
        },
    )
    dialog.setOnCancelListener { onCancel() }
    dialog.show()
    // The old dialog opened on its confirm button; a warning opens on Cancel
    (if (focusCancel) cancel else confirm).requestFocus()
    return dialog
}

/**
 * A centred platform dialog with the panel surface (Neon `card` with a `line2` border, otherwise the 3dp surface,
 * 16dp corners) and the dim scrim behind it; [column] holds the content.
 *
 * With the Settings [accent] in the bold look ([SettingsLook.bold]) the window covers the screen and holds a
 * [SettingsDialogFrame]: its scrim, and its centred card as [column] (padded like the card's heading). Callers that
 * pass no accent keep the old dialog.
 */
internal class SettingsDialog(
    context: Context,
    widthDp: Int = 480,
    accent: Int? = null,
) : Dialog(context) {
    private val bold = SettingsLook.bold(accent)

    private val frame: SettingsDialogFrame? =
        if (bold) {
            SettingsDialogFrame(context, accent!!, maxCardWidthDp = widthDp.coerceAtMost(SettingsDialogLook.WIDE_CARD_WIDTH_DP))
        } else {
            null
        }

    val column: LinearLayout =
        frame?.card?.also { card ->
            card.setPadding(
                card.paddingLeft + context.dp(SettingsDialogLook.SIDE_PADDING_DP),
                card.paddingTop + context.dp(SettingsDialogLook.TOP_PADDING_DP),
                card.paddingRight + context.dp(SettingsDialogLook.SIDE_PADDING_DP),
                card.paddingBottom + context.dp(SettingsDialogLook.SIDE_PADDING_DP),
            )
        } ?: LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = context.dp(24)
            setPadding(pad, pad, pad, pad)
            background =
                GradientDrawable().apply {
                    if (SettingsLook.neon) {
                        setColor(NeonColors.CARD)
                        setStroke(context.dp(1), NeonColors.LINE2)
                    } else {
                        setColor(SettingsLook.surfaceAt(3f))
                        cornerRadius = context.dpF(16f)
                    }
                }
            clipChildren = false
        }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(frame ?: column)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (frame != null) {
                // The frame draws the scrim and centres the card itself
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setDimAmount(0f)
            } else {
                setLayout(context.dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
                setDimAmount(.68f)
            }
        }
    }
}

/** Sizes and colours of the bold look's dialogs (the "Show next up" list board; 1 board px = 0.94dp in `.tv-scale`) */
internal object SettingsDialogLook {
    /** The card over the page: `#141719` with a 1.5dp accent border, 17dp corners and a 24dp accent glow at 35% */
    const val CARD_COLOR = 0xFF141719.toInt()
    const val CARD_WIDTH_DP = 412
    const val WIDE_CARD_WIDTH_DP = 560
    const val CARD_RADIUS_DP = 17f
    const val BORDER_DP = 1.5f
    const val GLOW_DP = 24f
    const val GLOW_ALPHA = .35f

    /** The dimmed page behind the card (`#050608` at 82%) */
    const val SCRIM = 0xD1050608.toInt()

    /** Room left around the card: at least this much at each side, and this much in all above and below it */
    const val SIDE_MARGIN_DP = 24
    const val VERTICAL_MARGIN_DP = 80

    /** The heading's padding (20 / 22 / 18 board px) */
    const val TOP_PADDING_DP = 19
    const val SIDE_PADDING_DP = 21
    const val HEADER_BOTTOM_DP = 17

    /** Between the text, the fields and the buttons inside the card */
    const val SECTION_GAP_DP = 17

    /** The dividers between choices: the accent at 18% */
    const val DIVIDER_ALPHA = .18f

    /** A choice (`.tv-choice`): 60dp tall at least, 11 / 15dp padding, a 21dp check column 13dp before the label */
    const val CHOICE_MIN_HEIGHT_DP = 60
    const val CHOICE_PADDING_V_DP = 11
    const val CHOICE_PADDING_H_DP = 15
    const val CHOICE_GAP_DP = 13
    const val CHECK_DP = 21

    /** The yellow buttons (`.px-yellow-btn`): 52dp tall, 13dp corners; outlined in the accent at 50% at rest */
    const val BUTTON_HEIGHT_DP = 52
    const val BUTTON_RADIUS_DP = 13f
    const val BUTTON_OUTLINE_ALPHA = .5f

    /** The fields: 52dp tall, 12dp corners, the settings stage inside a `line` border that takes the accent */
    const val FIELD_COLOR = 0xFF090B0B.toInt()
    const val FIELD_LINE = 0xFF292E31.toInt()
    const val FIELD_RADIUS_DP = 12f
}

/**
 * The bold look's dialog (owner's "Option B", 2026-12-03): the page behind dimmed by [SettingsDialogLook.SCRIM] and a
 * centred [card] with the accent border and glow. It fills its container: the whole screen in the full-screen
 * Settings and a platform [SettingsDialog], or a side panel elsewhere, where the card narrows to fit.
 *
 * The card is [SettingsDialogLook.CARD_WIDTH_DP] wide (or [maxCardWidthDp]) and as tall as its content, up to the
 * container less [SettingsDialogLook.VERTICAL_MARGIN_DP]; give a scrolling child `WRAP_CONTENT` with weight 1 so it
 * shrinks to fit. The card clips its children to its rounded corners, so a focused last choice keeps them.
 */
internal class SettingsDialogFrame(
    context: Context,
    private val accent: Int,
    private val maxCardWidthDp: Int = SettingsDialogLook.CARD_WIDTH_DP,
) : FrameLayout(context) {
    private val radius = context.dpF(SettingsDialogLook.CARD_RADIUS_DP)
    private val glowSpread = context.dpF(SettingsDialogLook.GLOW_DP)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowRect = RectF()

    /** The card: a vertical column, inset by the border */
    val card: LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val inset = context.dpF(SettingsDialogLook.BORDER_DP).toInt().coerceAtLeast(1)
            setPadding(inset, inset, inset, inset)
            background =
                GradientDrawable().apply {
                    setColor(SettingsDialogLook.CARD_COLOR)
                    cornerRadius = radius
                    setStroke(context.dpF(SettingsDialogLook.BORDER_DP).toInt().coerceAtLeast(1), accent)
                }
            clipToOutline = true
        }

    init {
        setBackgroundColor(SettingsDialogLook.SCRIM)
        // Touches on the scrim stay off the page behind it; the scrim never takes focus
        isClickable = true
        isFocusable = false
        clipChildren = false
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val cardWidth = minOf(context.dp(maxCardWidthDp), width - 2 * context.dp(SettingsDialogLook.SIDE_MARGIN_DP)).coerceAtLeast(0)
        val heightSpec =
            if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
                MeasureSpec.makeMeasureSpec(
                    (height - context.dp(SettingsDialogLook.VERTICAL_MARGIN_DP)).coerceAtLeast(0),
                    MeasureSpec.AT_MOST,
                )
            }
        card.measure(MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY), heightSpec)
        setMeasuredDimension(
            resolveSize(maxOf(width, card.measuredWidth), widthMeasureSpec),
            resolveSize(maxOf(height, card.measuredHeight), heightMeasureSpec),
        )
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val x = (right - left - card.measuredWidth) / 2
        val y = ((bottom - top - card.measuredHeight) / 2).coerceAtLeast(0)
        card.layout(x, y, x + card.measuredWidth, y + card.measuredHeight)
    }

    override fun dispatchDraw(canvas: Canvas) {
        drawGlow(canvas)
        super.dispatchDraw(canvas)
    }

    /** The card's soft accent glow: rounded rings fading out over [glowSpread] (`box-shadow: 0 0 24px`) */
    private fun drawGlow(canvas: Canvas) {
        if (card.width == 0) return
        val density = resources.displayMetrics.density
        val steps = (glowSpread / density).toInt().coerceAtLeast(1) * 2
        val step = glowSpread / steps
        glowPaint.strokeWidth = step + .5f
        for (i in 0 until steps) {
            val distance = step * (i + .5f)
            val strength = (1f - distance / glowSpread).coerceIn(0f, 1f)
            glowPaint.color = withAlpha(SettingsLook.glowFor(accent), SettingsDialogLook.GLOW_ALPHA * strength * strength * .6f)
            glowRect.set(
                card.left - distance,
                card.top - distance,
                card.right + distance,
                card.bottom + distance,
            )
            canvas.drawRoundRect(glowRect, radius + distance, radius + distance, glowPaint)
        }
    }
}

/**
 * The bold card's heading: the [eyebrow] (the row's section, eg "NEXT UP"; left out when null or blank) in the
 * accent's tracked capitals, then the [title] in Audiowide capitals with a soft accent glow.
 */
internal fun settingsDialogHeader(
    context: Context,
    accent: Int,
    eyebrow: CharSequence?,
    title: CharSequence,
): LinearLayout =
    LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(
            context.dp(SettingsDialogLook.SIDE_PADDING_DP),
            context.dp(SettingsDialogLook.TOP_PADDING_DP),
            context.dp(SettingsDialogLook.SIDE_PADDING_DP),
            context.dp(SettingsDialogLook.HEADER_BOTTOM_DP),
        )
        if (!eyebrow.isNullOrBlank()) {
            addView(
                AppCompatTextView(context).apply {
                    with(SettingsLook) { setFont(14f, 700, 1.25f) }
                    letterSpacing = SettingsLook.BOLD_HEADING_TRACKING
                    isAllCaps = true
                    setTextColor(accent)
                    text = eyebrow
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
        addView(
            AppCompatTextView(context).apply { styleCardTitle(title, accent) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                if (!eyebrow.isNullOrBlank()) topMargin = context.dp(8)
            },
        )
    }

/** The bold card's title (the design's `.section`): Audiowide 19sp capitals in `text`, with a soft accent glow */
internal fun TextView.styleCardTitle(
    text: CharSequence,
    accent: Int = RailAccents.SETTINGS,
) {
    typeface = AppFonts.display(context)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
    letterSpacing = .06f
    with(SettingsLook) { setLineHeightPx(context, 23.5f) }
    setTextColor(NeonColors.TEXT)
    setShadowLayer(context.dpF(8f), 0f, 0f, withAlpha(SettingsLook.glowFor(accent), SettingsDialogLook.GLOW_ALPHA))
    this.text = text.toString().uppercase(Locale.getDefault())
}

/** Body text in the bold card: Exo 2 16sp in `mid` */
internal fun TextView.styleCardBody() {
    with(SettingsLook) { setFont(16f, 400, 1.3f) }
    setTextColor(NeonColors.MID)
}

/** A field's label in the bold card: Exo 2 15 / 600 in `mid` */
internal fun TextView.styleCardLabel() {
    with(SettingsLook) { setFont(15f, 600, 1.3f) }
    setTextColor(NeonColors.MID)
}

/** An error under the bold card's fields: Exo 2 15 / 600 (the caller sets the error colour) */
internal fun TextView.styleCardError() {
    with(SettingsLook) { setFont(15f, 600, 1.3f) }
}

/** A thin accent line between the bold card's choices (`border-top: 1px solid #ffea002e`) */
internal fun settingsDialogDivider(
    context: Context,
    accent: Int,
): View =
    View(context).apply {
        setBackgroundColor(withAlpha(accent, SettingsDialogLook.DIVIDER_ALPHA))
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(1))
    }

/** Puts [first] and [second] side by side in [row], sharing its width with a 12dp gap (the bold card's buttons) */
internal fun addCardButtons(
    context: Context,
    row: LinearLayout,
    first: View,
    second: View,
) {
    row.orientation = LinearLayout.HORIZONTAL
    row.addView(
        first,
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) },
    )
    row.addView(
        second,
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = context.dp(6) },
    )
}

/**
 * An edit box for the settings dialogs and pages: in the bold look the card's field (the settings stage inside a
 * `line` border that turns the accent when focused, 12dp corners, Exo 2 17sp, an accent cursor); otherwise
 * [settingsEditText].
 */
internal fun settingsDialogEditText(
    context: Context,
    accent: Int,
): EditText {
    if (!SettingsLook.bold(accent)) return settingsEditText(context, accent)
    return AppCompatEditText(context).apply {
        with(SettingsLook) { setFont(17f, 500, 1.3f) }
        setTextColor(NeonColors.TEXT)
        setHintTextColor(NeonColors.MID)
        highlightColor = withAlpha(accent, .35f)
        minHeight = context.dp(SettingsDialogLook.BUTTON_HEIGHT_DP)
        val stroke = context.dpF(SettingsDialogLook.BORDER_DP).toInt().coerceAtLeast(1)

        fun shape(border: Int) =
            GradientDrawable().apply {
                cornerRadius = context.dpF(SettingsDialogLook.FIELD_RADIUS_DP)
                setColor(SettingsDialogLook.FIELD_COLOR)
                setStroke(stroke, border)
            }
        background =
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(accent))
                addState(intArrayOf(), shape(SettingsDialogLook.FIELD_LINE))
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            textCursorDrawable =
                GradientDrawable().apply {
                    setColor(accent)
                    setSize(context.dp(2), context.dp(20))
                }
        }
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
    }
}

/**
 * The bold look's button (`.px-yellow-btn`): 52dp tall with 13dp corners, Exo 2 bold capitals. Focused or pressed it
 * fills with the accent and its text turns dark; at rest it is outlined in the accent at 50% with accent text.
 */
private fun boldButton(
    context: Context,
    text: CharSequence,
    accent: Int,
    onClick: () -> Unit,
): TextView =
    AppCompatTextView(context).apply {
        this.text = text
        isFocusable = true
        isClickable = true
        gravity = Gravity.CENTER
        minHeight = context.dp(SettingsDialogLook.BUTTON_HEIGHT_DP)
        minWidth = context.dp(96)
        setPadding(context.dp(18), context.dp(8), context.dp(18), context.dp(8))
        with(SettingsLook) { setFont(16f, 700, 1.2f) }
        letterSpacing = .06f
        isAllCaps = true
        setTextColor(
            android.content.res.ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf(),
                ),
                intArrayOf(withAlpha(NeonColors.MID, NeonColors.DISABLED_ALPHA), SettingsLook.ON_FILL, SettingsLook.ON_FILL, accent),
            ),
        )
        val radius = context.dpF(SettingsDialogLook.BUTTON_RADIUS_DP)
        val stroke = context.dpF(SettingsDialogLook.BORDER_DP).toInt().coerceAtLeast(1)

        fun shape(
            fill: Int,
            border: Int?,
        ) = GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
            border?.let { setStroke(stroke, it) }
        }
        background =
            StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), shape(Color.TRANSPARENT, NeonColors.LINE2))
                addState(intArrayOf(android.R.attr.state_focused), shape(accent, null))
                addState(intArrayOf(android.R.attr.state_pressed), shape(accent, null))
                addState(intArrayOf(), shape(Color.TRANSPARENT, withAlpha(accent, SettingsDialogLook.BUTTON_OUTLINE_ALPHA)))
            }
        setOnClickListener { onClick() }
    }

/** A long text that scrolls with UP/DOWN when focused (release notes, license text) */
internal fun scrollingText(
    context: Context,
    text: CharSequence,
): TextView =
    AppCompatTextView(context).apply {
        SettingsLook.styleBody(this)
        this.text = text
        movementMethod = ScrollingMovementMethod()
        isFocusable = true
        isVerticalScrollBarEnabled = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
