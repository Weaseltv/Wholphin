package com.github.damontecres.wholphin.leanback.shell

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.isPlayback
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.neonGlowAccent
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.UpdateChecker
import com.github.damontecres.wholphin.services.WhatsNewEntry
import com.github.damontecres.wholphin.services.WhatsNewService
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.Version
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * A dialog panel (the old `BasicDialogPanel`). WeaselTV theme: `card` with a 1dp `line2` edge and the [tally] accent
 * bar on the leading edge, or with [outline] a 1.5dp border in that colour and a soft 8dp glow outside it (What's
 * New). Other themes: a rounded 8dp tonal surface at [elevationDp].
 */
@SuppressLint("ViewConstructor")
internal class ShellPanel(
    context: Context,
    private val outline: Int? = null,
    private val tally: Int = NeonColors.VOLT,
    elevationDp: Float = 6f,
) : FrameLayout(context) {
    private val neon = AppTheme.isNeon
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowRoom = if (neon && outline != null) context.dp(8) else 0

    init {
        setWillNotDraw(false)
        clipToPadding = false
        if (neon) {
            // The dialog window ends at its content, so leave room for the glow
            setPadding(glowRoom, glowRoom, glowRoom, glowRoom)
            if (outline == null) elevation = context.dpF(20f)
        } else {
            elevation = context.dpF(elevationDp)
            val color = surfaceAtElevation(elevationDp)
            background =
                android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = context.dpF(8f)
                    setColor(color)
                }
        }
        outlineProvider =
            object : ViewOutlineProvider() {
                override fun getOutline(
                    view: View,
                    out: Outline,
                ) {
                    out.setRoundRect(glowRoom, glowRoom, view.width - glowRoom, view.height - glowRoom, if (neon) 0f else context.dpF(8f))
                }
            }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!neon) return
        val l = glowRoom.toFloat()
        val t = glowRoom.toFloat()
        val r = width - glowRoom.toFloat()
        val b = height - glowRoom.toFloat()
        paint.shader = null
        paint.style = Paint.Style.STROKE
        if (outline != null) {
            // A soft glow just outside the panel's edge, fading out over 8dp
            val steps = 10
            val step = context.dpF(8f) / steps
            for (i in 0 until steps) {
                val spread = step * (i + .5f)
                paint.color = withAlpha(outline, .34f * (1f - i.toFloat() / steps))
                paint.strokeWidth = step
                canvas.drawRect(l - spread, t - spread, r + spread, b + spread, paint)
            }
        }
        paint.style = Paint.Style.FILL
        paint.color = NeonColors.CARD
        canvas.drawRect(l, t, r, b, paint)
        if (outline == null) {
            // The selected / current marker: a 3dp accent bar with a 12dp glow, inside the bounds
            val glowW = context.dpF(12f)
            paint.shader = LinearGradient(l, 0f, l + glowW, 0f, withAlpha(neonGlowAccent(tally), .45f), 0, Shader.TileMode.CLAMP)
            canvas.drawRect(l, t, l + glowW, b, paint)
            paint.shader = null
            paint.color = tally
            canvas.drawRect(l, t, l + context.dpF(3f), b, paint)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!neon) return
        val stroke = context.dpF(if (outline != null) 1.5f else 1f)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.color = outline ?: NeonColors.LINE2
        val h = stroke / 2f
        canvas.drawRect(glowRoom + h, glowRoom + h, width - glowRoom - h, height - glowRoom - h, paint)
        paint.style = Paint.Style.FILL
    }
}

/** A popup window around [content]: floating, framed by nothing, dismissible only when [onBack] is supplied */
internal class ShellDialog(
    context: Context,
    content: View,
    dimAmount: Float? = null,
    onBack: (() -> Unit)? = null,
) : AppCompatDialog(context, R.style.LbShellDialog) {
    init {
        setContentView(content)
        setCancelable(onBack != null)
        setCanceledOnTouchOutside(onBack != null)
        if (onBack != null) setOnCancelListener { onBack() }
        window?.let { w ->
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (dimAmount != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                w.setDimAmount(dimAmount)
            } else {
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
    }
}

/** Shared by the automatic update notice and the tour. Only the controller can start an install. */
internal fun updatePromptPanel(
    context: Context,
    version: Version,
): ShellPanel {
    val column =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = context.dp(24)
            setPadding(p, p, p, p)
        }
    column.addView(
        TextView(context).apply {
            text =
                context
                    .getString(
                        R.string.update_prompt_title,
                        context.getString(R.string.app_name),
                        version.run { "$major.$minor.$patch" },
                    ).neonUpper()
            if (AppTheme.isNeon) ShellType.dialogTitle(this) else applyTextRole(TextRole.TITLE_LARGE)
            setTextColor(AppTheme.palette.onSurface)
        },
    )
    column.addView(
        TextView(context).apply {
            setText(R.string.update_prompt_automatic)
            applyTextRole(TextRole.BODY_LARGE)
            setTextColor(AppTheme.palette.onSurface)
        },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(16)
        },
    )
    return ShellPanel(context).apply {
        addView(column, FrameLayout.LayoutParams(context.dp(520), FrameLayout.LayoutParams.WRAP_CONTENT))
    }
}

/** Start the existing update flow after a brief notice. Permission returns skip the notice. */
internal class UpdatePromptController(
    private val activity: FragmentActivity,
    private val updateChecker: UpdateChecker,
    private val navigationManager: NavigationManager,
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        stop()
        job =
            scope.launch {
                activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    combine(updateChecker.prompt, updateChecker.resumeInstall, navigationManager.backStackFlow) { release, resume, stack ->
                        Triple(release, resume, stack.lastOrNull())
                    }.distinctUntilChanged()
                        .collectLatest { (release, resume, top) ->
                            if (top == null || top.isPlayback || (release == null && !resume)) return@collectLatest
                            if (!resume && release != null && top !is Destination.UpdateApp) {
                                showNotice(release.version)
                            }
                            // A navigation or permission change can land just as the notice expires.
                            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                navigationManager.backStackFlow.value.lastOrNull() != top ||
                                updateChecker.prompt.value != release ||
                                updateChecker.resumeInstall.value != resume
                            ) {
                                return@collectLatest
                            }
                            if (resume) updateChecker.consumeResumeInstall()
                            updateChecker.dismissPrompt()
                            // An open update page already handles permission returns and manual installs.
                            if (top !is Destination.UpdateApp) {
                                navigationManager.navigateTo(Destination.UpdateApp(installNow = true))
                            }
                        }
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun showNotice(version: Version) {
        val dialog = ShellDialog(activity, updatePromptPanel(activity, version))
        dialog.show()
        try {
            delay(2_000)
        } finally {
            // Leaving the foreground, switching profiles or starting playback cancels the handoff.
            dialog.dismiss()
        }
    }
}

/**
 * What's New once after an update, over Home (the old `WhatsNewPrompt`). It waits while the tour runs (or is about to),
 * while the update popup is up, and away from Home, then shows a moment (1 s) after Home settles so it doesn't flash
 * over a page that is still opening. Never for a kid profile.
 */
internal class WhatsNewController(
    private val context: Context,
    private val service: WhatsNewService,
    private val updateChecker: UpdateChecker,
    private val navigationManager: NavigationManager,
) {
    private var dialog: ShellDialog? = null
    private var job: Job? = null

    // The glow extends a quarter of the icon size past each edge. Keep it inside the
    // ImageView and the scrolling viewport, with the check centered on the first line.
    private val checkSize = context.dp(17)
    private val glowRoom = (checkSize + 3) / 4
    private val textInset = glowRoom - context.dp(1.5f)

    fun start(
        scope: CoroutineScope,
        blocked: Flow<Boolean>,
    ) {
        stop()
        val onHome = navigationManager.backStackFlow.map { it.lastOrNull() is Destination.Home }
        job =
            scope.launch {
                combine(service.entry, updateChecker.prompt, onHome, blocked) { entry, prompt, home, block ->
                    entry != null && home && !block && prompt == null
                }.distinctUntilChanged()
                    .collectLatest { clear ->
                        if (clear) {
                            delay(1_000)
                            service.entry.value?.let { show(it) }
                        } else {
                            hide()
                        }
                    }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
        hide()
    }

    private fun show(entry: WhatsNewEntry) {
        if (dialog?.isShowing == true) return
        val yellow = NeonColors.YELLOW
        val panel = ShellPanel(context, outline = yellow, tally = yellow, elevationDp = 6f)
        val column =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                // The notes extend into the start padding to fit the checkmark glow.
                clipToPadding = false
                setPadding(context.dp(26), context.dp(27), context.dp(26), context.dp(25))
            }
        column.addView(
            TextView(context).apply {
                text = context.getString(R.string.whats_new_version, entry.version).neonUpper()
                ShellType.eyebrow(this)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                if (AppTheme.isNeon) setLineHeightPx(context.spToPx(12f))
                setTextColor(yellow)
            },
        )
        column.addView(
            TextView(context).apply {
                text = context.getString(R.string.whats_new_title).neonUpper()
                ShellType.header(this, 30f, TextRole.HEADLINE_SMALL)
                setTextColor(NeonColors.TEXT)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6)
            },
        )
        column.addView(
            View(context).apply { setBackgroundColor(NeonColors.LINE) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(1)).apply { topMargin = context.dp(14) },
        )
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        entry.notes.forEach { note ->
            list.addView(
                bullet(note, yellow),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(14) - textInset
                },
            )
        }
        // The notes scroll when they don't all fit on the screen with the title and OK; the bottom edge fades while
        // there is more below
        val notesHeight = (context.resources.displayMetrics.heightPixels - context.dp(250)).coerceAtLeast(context.dp(120))
        val notes =
            CappedScrollView(context, notesHeight).apply {
                isFocusable = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                overScrollMode = View.OVER_SCROLL_NEVER
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(context.dp(32))
                addView(list)
            }
        column.addView(
            notes,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = -glowRoom
            },
        )
        // As in the mockup: a dark fill and white OK; the yellow border and glow come from the button's own focus
        // style under the yellow accent
        val ok =
            ShellButton(context).apply {
                accent = yellow
                restFill = 0
                focusedFill = NeonColors.CARD2
                restLabel = NeonColors.TEXT
                focusedLabel = NeonColors.TEXT
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setText(R.string.whats_new_ok)
                ShellType.button(this)
                setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
                refresh()
                // OK keeps the focus: Down and Up scroll the notes while there is more that way
                setOnKeyListener { _, keyCode, event ->
                    val direction =
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_DOWN -> 1
                            KeyEvent.KEYCODE_DPAD_UP -> -1
                            else -> 0
                        }
                    if (direction == 0 || !notes.canScrollVertically(direction)) return@setOnKeyListener false
                    if (event.action == KeyEvent.ACTION_DOWN) notes.smoothScrollBy(0, direction * context.dp(72))
                    true
                }
            }
        column.addView(
            ok,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(48)).apply { topMargin = context.dp(23) },
        )
        panel.addView(column, FrameLayout.LayoutParams(context.dp(520), FrameLayout.LayoutParams.WRAP_CONTENT))
        // Dim Home behind the pop-up
        val d =
            ShellDialog(context, panel, dimAmount = .72f, onBack = { service.dismiss() }).also {
                it.setOnShowListener { ok.requestFocus() }
            }
        ok.setOnClickListener { service.dismiss() }
        dialog = d
        d.show()
    }

    private fun bullet(
        text: String,
        yellow: Int,
    ): View {
        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
        val icon =
            object : ImageView(context) {
                private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

                override fun onDraw(canvas: Canvas) {
                    // The mockup's faint glow around each check
                    val r = checkSize * .75f
                    glow.shader =
                        RadialGradient(
                            width / 2f,
                            height / 2f,
                            r,
                            intArrayOf(withAlpha(yellow, .28f), withAlpha(yellow, .28f), 0),
                            floatArrayOf(0f, .5f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                    canvas.drawCircle(width / 2f, height / 2f, r, glow)
                    super.onDraw(canvas)
                }
            }.apply {
                setPadding(glowRoom, glowRoom, glowRoom, glowRoom)
                setImageResource(R.drawable.lb_shell_ic_check_circle)
                imageTintList = ColorStateList.valueOf(yellow)
            }
        val size = checkSize + 2 * glowRoom
        row.addView(icon, LinearLayout.LayoutParams(size, size))
        row.addView(
            TextView(context).apply {
                this.text = text
                ShellType.rowSubtitle(this)
                if (AppTheme.isNeon) setLineHeightPx(context.spToPx(20f))
                setTextColor(withAlpha(NeonColors.TEXT, .93f))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(10) - glowRoom
                topMargin = textInset
            },
        )
        return row
    }

    private fun hide() {
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
    }
}

/** A [ScrollView] never taller than [maxHeight] */
private class CappedScrollView(
    context: Context,
    private val maxHeight: Int,
) : ScrollView(context) {
    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val cap = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight else minOf(maxHeight, size)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }
}
