package com.github.damontecres.wholphin.leanback.widget.card

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.widget.ImageViewCompat
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.formatEpisodeNumber
import org.jellyfin.sdk.model.api.BaseItemKind

/** What [ItemImageView] shows: the parameters of the old `ItemCardImage` / `ItemCardImageOverlay` */
data class ItemImageState(
    val imageUrl: String?,
    /** Image content description and fallback text */
    val name: String?,
    val showOverlay: Boolean,
    val favorite: Boolean,
    val watched: Boolean,
    val unwatchedCount: Int,
    val watchedPercent: Double?,
    val numberOfVersions: Int,
    /** Card accent: the type badge's colour */
    val accent: Int,
    /** Colour of the WeaselTV progress bar (the item's type accent) */
    val progressAccent: Int = accent,
    val typeBadge: String? = null,
    /** Shown in the count badge in place of [unwatchedCount] (a Recently Added TV Shows card's "S4 · 26 New") */
    val countText: String? = null,
    val useFallbackText: Boolean = true,
    val scale: CardImageScale = CardImageScale.FIT,
    val fallback: ItemImageFallback = ItemImageFallback.DEFAULT,
)

/** What an [ItemImageView] shows without an image */
enum class ItemImageFallback {
    /** `ItemCardImageFallback`: the name (when asked for) or a video glyph on the empty poster well */
    DEFAULT,

    /** `PersonCard`: the Font Awesome user glyph, 64sp, on surfaceVariant */
    PERSON,
}

/**
 * `ItemCardImage`: an item's image filling the card, the fallback when there is none or it fails to load, and the
 * overlay of badges (type badge, versions, watched check, unwatched count), favourite heart and progress bar.
 *
 * Put it in a card's [CardFrameView.content]. Badge sizes follow the page's poster count appearance
 * ([PageStyle.posterCountAppearance], WeaselTV only), the type badge is hidden by [PageStyle.hidePosterTypeBadge].
 */
class ItemImageView(
    context: Context,
    private val deferParts: Boolean = PerfFeatures.cards,
) : FrameLayout(context) {
    val image: CardImageView = CardImageView(context)
    private var fallback: FallbackView? = null
    private var overlay: FrameLayout? = null
    private var topRow: BadgeRow? = null
    private var favorite: FavoriteView? = null
    private var progress: CardProgressView? = null
    private var state: ItemImageState? = null
    private var imageError = false
    private var loadGeneration = 0

    init {
        clipChildren = false
        addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Keep the eager hierarchy for paired benchmark runs. Both paths use the same binders.
        if (!deferParts) {
            fallbackView()
            badgeRow()
            favoriteView()
            progressView()
        }
    }

    /** The streaming grid knows that its movie and series cards will have a type badge. */
    internal fun prepareTypeBadge() {
        if (state == null) badgeRow().prepareTypeBadge()
    }

    private fun fallbackView(): FallbackView =
        fallback ?: FallbackView(context).also {
            fallback = it
            // A late image failure must put the fallback below an already visible overlay.
            addView(it, 1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

    private fun overlayView(): FrameLayout =
        overlay ?: FrameLayout(context).also {
            overlay = it
            it.clipChildren = false
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

    private fun badgeRow(): BadgeRow =
        topRow ?: BadgeRow(context, deferParts).also {
            topRow = it
            overlayView().addView(it, 0, LayoutParams(LayoutParams.MATCH_PARENT, WRAP, Gravity.TOP or Gravity.START))
        }

    private fun favoriteView(): FavoriteView =
        favorite ?: FavoriteView(context).also {
            favorite = it
            // Keep the heart between the row and the progress bar, regardless of first-use order.
            overlayView().addView(it, if (topRow == null) 0 else 1, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END))
        }

    private fun progressView(): CardProgressView =
        progress ?: CardProgressView(context).also {
            progress = it
            overlayView().addView(it, LayoutParams(LayoutParams.MATCH_PARENT, WRAP, Gravity.BOTTOM or Gravity.START))
        }

    fun bind(
        state: ItemImageState,
        style: PageStyle,
    ) {
        val urlChanged = state.imageUrl != this.state?.imageUrl
        this.state = state
        image.imageScale = state.scale
        image.contentDescription = state.name
        if (urlChanged) {
            // A recycled card can request the same URL again. Only the current load may show its fallback.
            val generation = ++loadGeneration
            imageError = false
            if (state.imageUrl.isNullOrBlank()) {
                image.clear()
            } else {
                image.load(state.imageUrl, onError = {
                    if (generation == loadGeneration) {
                        imageError = true
                        showImageOrFallback()
                    }
                })
            }
        }
        showImageOrFallback()
        if (state.showOverlay) bindOverlay(state, style) else overlay?.visibility = View.GONE
    }

    private fun showImageOrFallback() {
        // Binding a hidden fallback requests a layout for every poster. On a late error use the current item.
        val current = state ?: return
        val showImage = !imageError && !current.imageUrl.isNullOrBlank()
        image.visibility = if (showImage) View.VISIBLE else View.INVISIBLE
        if (showImage) {
            fallback?.visibility = View.GONE
        } else {
            val view = fallbackView()
            view.bind(current)
            view.visibility = View.VISIBLE
        }
    }

    private fun bindOverlay(
        state: ItemImageState,
        style: PageStyle,
    ) {
        val neon = AppTheme.isNeon
        val type = state.typeBadge.takeIf { neon && !style.hidePosterTypeBadge }
        val percent = state.watchedPercent
        val showWatched = state.watched && (percent == null || percent <= 0.0 || percent >= 100.0)
        val played = percent?.takeIf { it > 0 && it < 100 }
        val countText = state.countText ?: if (state.unwatchedCount > 0) state.unwatchedCount.toString() else null
        val showTop = type != null || state.numberOfVersions > 1 || showWatched || countText != null
        if (!showTop && !state.favorite && played == null) {
            overlay?.visibility = View.GONE
            return
        }
        overlayView().visibility = View.VISIBLE
        if (played != null) {
            val bar = progressView()
            bar.visibility = View.VISIBLE
            bar.bind(played, state.progressAccent)
        } else {
            progress?.visibility = View.GONE
        }

        if (!showTop) topRow?.visibility = View.GONE
        if (!state.favorite) favorite?.visibility = View.GONE
        if (!showTop && !state.favorite) return

        // LocalCollectionCardAppearance / LocalPosterCountAppearance only applied on the WeaselTV theme
        val appearance = style.posterCountAppearance.takeIf { neon }
        val insetH = context.dp(appearance?.badgeHorizontalInsetDp ?: 4)
        val insetV = context.dp(appearance?.badgeVerticalInsetDp ?: 4)
        if (showTop) {
            val row = badgeRow()
            row.visibility = View.VISIBLE
            row.setPaddingRelative(insetH, insetV, insetH, insetV)
            row.bind(state, type, showWatched, countText, appearance)
        }
        if (state.favorite) {
            val heart = favoriteView()
            heart.visibility = View.VISIBLE
            val margins = heart.layoutParams as LayoutParams
            if (margins.marginEnd != insetH || margins.bottomMargin != insetV) {
                margins.marginEnd = insetH
                margins.bottomMargin = insetV
                heart.requestLayout()
            }
        }
    }

    /** Cancel the image load (recycling) */
    fun recycle() {
        loadGeneration++
        image.clear()
        state = null
        imageError = false
    }

    /** `ItemCardImageFallback` / the person glyph */
    private class FallbackView(
        context: Context,
    ) : ViewGroup(context) {
        private val text =
            AppCompatTextView(context).apply {
                gravity = Gravity.CENTER
                val pad = context.dp(8)
                setPadding(pad, 0, pad, 0)
            }
        private val icon =
            AppCompatImageView(context).apply {
                setImageResource(R.drawable.video_solid)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
        private val edge = Paint().apply { style = Paint.Style.STROKE }
        private var mode = ItemImageFallback.DEFAULT
        private var showText = false

        init {
            setWillNotDraw(false)
            addView(text)
            addView(icon)
            edge.strokeWidth = context.dpF(1f)
        }

        fun bind(state: ItemImageState) {
            mode = state.fallback
            val palette = AppTheme.palette
            when (mode) {
                ItemImageFallback.DEFAULT -> {
                    // Neon Board: an empty poster well is `well` with a 1dp `line` edge
                    setBackgroundColor(if (AppTheme.isNeon) NeonColors.WELL else palette.surfaceVariant)
                    showText = state.useFallbackText && !state.name.isNullOrBlank()
                    if (showText) {
                        // A start-aligned Text centred in the well
                        text.gravity = Gravity.START
                        text.applySpec(CardTextStyles.bodyLargeAt(14f))
                        text.text = state.name
                    }
                    text.setTextColor(palette.onSurfaceVariant)
                    ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(palette.onSurfaceVariant))
                }

                ItemImageFallback.PERSON -> {
                    setBackgroundColor(palette.surfaceVariant)
                    showText = true
                    text.gravity = Gravity.CENTER_HORIZONTAL
                    val spec = CardTextStyles.bodyLargeAt(64f)
                    text.applySpec(spec)
                    text.typeface = AppFonts.icons(context)
                    text.applyLineHeight(context.spPx(spec.lineHeightSp).toInt())
                    text.setText(R.string.fa_user)
                    text.setTextColor(palette.onSurfaceVariant)
                }
            }
            text.visibility = if (showText) View.VISIBLE else View.GONE
            icon.visibility = if (showText) View.GONE else View.VISIBLE
            invalidate()
            requestLayout()
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            setMeasuredDimension(w, h)
            text.measure(
                MeasureSpec.makeMeasureSpec(w, if (mode == ItemImageFallback.PERSON) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST),
            )
            icon.measure(
                MeasureSpec.makeMeasureSpec((w * .4f).toInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((h * .4f).toInt(), MeasureSpec.EXACTLY),
            )
        }

        override fun onLayout(
            changed: Boolean,
            l: Int,
            t: Int,
            r: Int,
            b: Int,
        ) {
            val w = r - l
            val h = b - t
            val tx = (h - text.measuredHeight) / 2
            val tl = (w - text.measuredWidth) / 2
            text.layout(tl, tx, tl + text.measuredWidth, tx + text.measuredHeight)
            val iw = icon.measuredWidth
            val ih = icon.measuredHeight
            icon.layout((w - iw) / 2, (h - ih) / 2, (w + iw) / 2, (h + ih) / 2)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (mode == ItemImageFallback.DEFAULT && AppTheme.isNeon) {
                edge.color = NeonColors.LINE
                val half = edge.strokeWidth / 2
                canvas.drawRect(half, half, width - half, height - half, edge)
            }
        }
    }

    /** Keep the weighted centre spacer and both groups so badge measurement and glow clipping stay unchanged. */
    private class BadgeRow(
        context: Context,
        deferParts: Boolean,
    ) : LinearLayout(context) {
        private val left = LinearLayout(context)
        private val right = LinearLayout(context)
        private var typeBadge: NeonBadgeView? = null
        private var versions: CountBadgeView? = null
        private var watched: WatchedIconView? = null
        private var unwatched: CountBadgeView? = null

        init {
            configureGroup()
            left.configureGroup()
            right.configureGroup()
            addView(left, LayoutParams(WRAP, WRAP))
            addView(View(context), LayoutParams(0, 0, 1f))
            addView(right, LayoutParams(WRAP, WRAP))
            if (!deferParts) {
                typeView()
                versionsView()
                watchedView()
                unwatchedView()
            }
        }

        private fun LinearLayout.configureGroup() {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        fun prepareTypeBadge() {
            typeView()
        }

        private fun typeView(): NeonBadgeView =
            typeBadge ?: NeonBadgeView(context).also {
                typeBadge = it
                left.addView(it, 0, LayoutParams(WRAP, WRAP))
            }

        private fun versionsView(): CountBadgeView =
            versions ?: CountBadgeView(context).also {
                versions = it
                left.addView(it, LayoutParams(WRAP, WRAP))
            }

        private fun watchedView(): WatchedIconView =
            watched ?: WatchedIconView(context).also {
                watched = it
                right.addView(it, 0, LayoutParams(WRAP, WRAP))
            }

        private fun unwatchedView(): CountBadgeView =
            unwatched ?: CountBadgeView(context).also {
                unwatched = it
                right.addView(it, LayoutParams(WRAP, WRAP))
            }

        fun bind(
            state: ItemImageState,
            type: String?,
            showWatched: Boolean,
            countText: String?,
            countAppearance: HomeCardAppearance?,
        ) {
            if (type != null) {
                val badge = typeView()
                badge.visibility = View.VISIBLE
                badge.bind(type, state.accent, countAppearance)
            } else {
                typeBadge?.visibility = View.GONE
            }
            if (showWatched) watchedView().visibility = View.VISIBLE else watched?.visibility = View.GONE

            val showVersions = state.numberOfVersions > 1
            if (!showVersions) versions?.visibility = View.GONE
            if (countText == null) unwatched?.visibility = View.GONE
            if (!showVersions && countText == null) return

            val countSpec =
                if (countAppearance != null) {
                    roleSpec(TextRole.BODY_SMALL, sizeSp = countAppearance.badgeTextSizeSp?.toFloat())
                } else {
                    roleSpec(TextRole.BODY_MEDIUM)
                }
            val textAlpha = (countAppearance?.badgeTextOpacityPercent ?: 100) / 100f
            val padH = context.dp(countAppearance?.badgeHorizontalPaddingDp ?: 4)
            val padV = context.dp(countAppearance?.badgeVerticalPaddingDp ?: 4)
            if (showVersions) {
                // AppColors.TransparentBlack50 in a 25 % rounded box
                val badge = versionsView()
                badge.visibility = View.VISIBLE
                badge.bind(state.numberOfVersions.toString(), countSpec, textAlpha, 0x80000000.toInt(), 25, padH, padV)
            }
            if (countText != null) {
                val bgAlpha = (countAppearance?.badgeBackgroundOpacityPercent ?: 50) / 100f
                val badge = unwatchedView()
                badge.visibility = View.VISIBLE
                badge.bind(
                    countText,
                    countSpec,
                    textAlpha,
                    (((bgAlpha.coerceIn(0f, 1f) * 255).toInt()) shl 24),
                    countAppearance?.badgeCornerPercent ?: 25,
                    padH,
                    padV,
                )
            }
            val gap = context.dp(4)
            left.spaceChildren(gap)
            right.spaceChildren(gap)
        }
    }

    private companion object {
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

/**
 * The type badge text of an item's poster (`ItemCardImage`): S2 · E4 for an episode with season and episode numbers,
 * otherwise its kind (MOVIE, SHOW, SEASON, EPISODE, COLLECTION, PLAYLIST) or null.
 */
fun itemTypeBadge(
    context: Context,
    item: BaseItem?,
): String? {
    if (item == null) return null
    if (item.type == BaseItemKind.EPISODE) {
        val season = item.data.parentIndexNumber
        val ep = item.data.indexNumber
        if (season != null && ep != null) return "S$season · E${formatEpisodeNumber(ep, item.data.indexNumberEnd)}"
    }
    return itemKindLabel(context, item.type)
}
