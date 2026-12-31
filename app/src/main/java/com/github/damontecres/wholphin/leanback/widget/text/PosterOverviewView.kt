package com.github.damontecres.wholphin.leanback.widget.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.View
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import androidx.core.graphics.withSave
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.observeGlobalFocusWhileAttached
import java.util.UUID

/** A poster's overview scrolls once per focus visit, inside the original ellipsized text bounds. */
internal class PosterOverviewView(
    context: Context,
    private val cards: View,
) : AppCompatTextView(context) {
    private var itemId: UUID? = null
    private var finished = false
    private var strip: TextStrip? = null
    private var offset = 0f
    private var scrollStep: Choreographer.FrameCallback? = null
    private val startScroll = Runnable { startIfTruncated() }
    private val restorePreview = Runnable { stopScroll() }

    init {
        ellipsize = TextUtils.TruncateAt.END
        // Headers can be bound before focus arrives. Returning from the drawer can also
        // focus the very same poster without another bind.
        observeGlobalFocusWhileAttached { _, _ ->
            finished = false
            updateScroll()
        }
    }

    fun bind(
        id: UUID?,
        description: String?,
    ) {
        val value = description.orEmpty().trimEnd()
        if (itemId == id && text == value) return
        itemId = id
        text = value
        finished = false
        updateScroll()
    }

    private fun canScroll() =
        isAttachedToWindow && isShown && windowVisibility == VISIBLE && hasWindowFocus() &&
            cards.findFocus() is CardFrameView && text.isNotEmpty()

    private fun updateScroll() {
        stopScroll()
        if (!finished && canScroll()) postDelayed(startScroll, READ_PAUSE_MS)
    }

    private fun stopScroll() {
        removeCallbacks(startScroll)
        removeCallbacks(restorePreview)
        scrollStep?.let { Choreographer.getInstance().removeFrameCallback(it) }
        scrollStep = null
        if (strip != null) {
            strip = null
            offset = 0f
            invalidate()
        }
    }

    private fun startIfTruncated() {
        if (!canScroll()) return
        val preview = layout ?: return
        val last = minOf(preview.lineCount, maxLines) - 1
        val visibleHeight = height - compoundPaddingTop - compoundPaddingBottom
        if (last < 0 || preview.width <= 0 || visibleHeight <= 0) return
        if (preview.getEllipsisCount(last) == 0 && preview.getLineEnd(last) >= text.length && preview.height <= visibleHeight) return

        // Only lay out the full description after the viewer has settled on a clipped poster.
        // Changing maxLines here would resize the fitted header and move the rows below it.
        val full =
            StaticLayout.Builder
                .obtain(text, 0, text.length, TextPaint(paint).apply { color = currentTextColor }, preview.width)
                .setAlignment(preview.alignment)
                .setIncludePad(includeFontPadding)
                .setLineSpacing(lineSpacingExtra, lineSpacingMultiplier)
                .setBreakStrategy(breakStrategy)
                .setHyphenationFrequency(hyphenationFrequency)
                .build()
        val distance = full.height - visibleHeight
        if (distance <= 0) return
        strip = TextStrip(full, visibleHeight)
        scrollToEnd(full, distance, 0)
    }

    private fun scrollToEnd(
        full: StaticLayout,
        distance: Int,
        line: Int,
    ) {
        // A compact header pauses on each readable line, skipping paragraph gaps.
        val next =
            if (maxLines == 1) {
                (line + 1 until full.lineCount - 1).firstOrNull {
                    full.text.subSequence(full.getLineStart(it), full.getLineEnd(it)).isNotBlank()
                }
            } else {
                null
            }
        val target = if (next == null) distance else full.getLineBaseline(next) - full.getLineBaseline(0)
        val from = offset
        val durationMs = if (maxLines == 1) 1_200L else MS_PER_LINE * distance / lineHeight.coerceAtLeast(1)
        val durationNanos = durationMs * 1_000_000L
        // Use the display's frame time so callback jitter and animator duration scale don't change the pace.
        val choreographer = Choreographer.getInstance()
        val frame =
            object : Choreographer.FrameCallback {
                private var startedAt = -1L

                override fun doFrame(frameTimeNanos: Long) {
                    if (scrollStep !== this) return
                    if (startedAt < 0) startedAt = frameTimeNanos
                    val elapsed = frameTimeNanos - startedAt
                    offset = if (elapsed >= durationNanos) target.toFloat() else from + (target - from) * elapsed / durationNanos
                    invalidate()
                    if (elapsed < durationNanos) {
                        choreographer.postFrameCallback(this)
                    } else if (next != null) {
                        scrollToEnd(full, distance, next)
                    } else {
                        scrollStep = null
                        finished = true
                        // The scroll covers the extra lines. Allow time for the visible lines too.
                        val hold = maxOf(READ_PAUSE_MS, MS_PER_LINE * maxLines - READ_PAUSE_MS)
                        postDelayed(restorePreview, hold)
                    }
                }
            }
        scrollStep = frame
        choreographer.postFrameCallbackDelayed(frame, if (line == 0) 0L else READ_PAUSE_MS)
    }

    override fun onDraw(canvas: Canvas) {
        val textStrip = strip ?: return super.onDraw(canvas)
        canvas.withClip(compoundPaddingLeft, compoundPaddingTop, width - compoundPaddingRight, height - compoundPaddingBottom) {
            translate(compoundPaddingLeft.toFloat(), compoundPaddingTop.toFloat())
            textStrip.draw(this, offset)
        }
    }

    // Glyph baselines can snap to whole pixels even with a fractional canvas translation.
    // Move the lines together as a filtered bitmap. Before API 28 an unscaled bitmap may still snap.
    private class TextStrip(
        private val layout: StaticLayout,
        private val visibleHeight: Int,
    ) {
        // Bound memory for long descriptions to two viewports plus a pixel on either side for filtering.
        private val bitmap =
            createBitmap(layout.width, minOf(layout.height, visibleHeight * 2 + 2)).apply {
                density = Bitmap.DENSITY_NONE
            }
        private val buffer = Canvas(bitmap)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var top = 0

        init {
            layout.draw(buffer)
        }

        fun draw(
            canvas: Canvas,
            offset: Float,
        ) {
            if (top + bitmap.height < layout.height && offset + visibleHeight + 1 > top + bitmap.height) {
                // Reuse the buffer at an integer origin so overlapping text stays pixel-identical.
                top = (offset.toInt() - 1).coerceIn(0, layout.height - bitmap.height)
                bitmap.eraseColor(Color.TRANSPARENT)
                buffer.withSave {
                    translate(0f, -top.toFloat())
                    layout.draw(this)
                }
            }
            canvas.drawBitmap(bitmap, 0f, top - offset, paint)
        }
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        // A running layout was wrapped for the old viewport.
        if (strip != null) updateScroll()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) updateScroll()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateScroll()
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow) updateScroll()
    }

    override fun onDetachedFromWindow() {
        stopScroll()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val READ_PAUSE_MS = 3_000L
        const val MS_PER_LINE = 4_000L
    }
}
