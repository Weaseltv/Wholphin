package com.github.damontecres.wholphin.leanback.widget.card

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatTextView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrAvailability
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.CardContainer
import com.github.damontecres.wholphin.leanback.theme.CardDimens
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.cardFocusLook
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.neonGlowAccent
import com.github.damontecres.wholphin.leanback.theme.typeAccent
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.AspectRatios
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import kotlin.math.roundToInt

/*
 * Poster cards (no-Compose UI): GridCard, SeasonCard, BannerCard / BannerCardWithTitle and DiscoverItemCard as Views.
 * Sizes, image URLs, badges and focus follow the old composables exactly; see runbooks/no-compose/WIDGETS-CARDS.md.
 */

/**
 * `GridCard`: the card of the library / search / collection grids. [bind]'s width is the grid column width; the image
 * is `width / imageAspectRatio` tall (ratio at least 2:3) on surfaceVariant, with the full overlay (type badge, versions,
 * watched, unwatched count, favourite, progress), and the poster caption below when `showTitle`.
 */
class GridCardView(
    context: Context,
) : BaseCardView(context) {
    val image = ItemImageView(context)
    val caption = PosterCaptionView(context)
    private var imageBgColor: Int = AppTheme.palette.surfaceVariant

    init {
        image.setBackgroundColor(imageBgColor)
        frame.content.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(caption, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(CardDimens.CAPTION_GAP_DP) })
        frame.addFocusListener { caption.setCardFocused(it) }
    }

    /**
     * @param widthPx the card width (the grid's column width, `GridItemDetails.widthPx`)
     * @param fillWidth / [fillHeight] image request size; the grids pass the column width
     */
    fun bind(
        item: BaseItem?,
        style: PageStyle,
        widthPx: Int,
        accent: Int = style.accentFor(item),
        imageAspectRatio: Float = AspectRatios.TALL,
        imageScale: CardImageScale = CardImageScale.FIT,
        imageType: ImageType = ImageType.PRIMARY,
        showTitle: Boolean = true,
        fillWidth: Int? = widthPx,
        fillHeight: Int? = null,
    ) {
        val ratio = imageAspectRatio.coerceAtLeast(AspectRatios.MIN)
        setFrameSize(widthPx, (widthPx / ratio).roundToInt())
        layoutParams?.let { if (it.width != widthPx) it.width = widthPx }
        frame.setLook(cardFocusLook(context, style, accent, container = CardContainer.TRANSPARENT))
        frame.contentDescription = item?.headerTitle
        val bgColor = AppTheme.palette.surfaceVariant
        if (bgColor != imageBgColor) {
            imageBgColor = bgColor
            image.setBackgroundColor(bgColor)
        }
        val dto = item?.data
        val url =
            if (item != null && ((fillWidth ?: 0) > 0 || (fillHeight ?: 0) > 0)) {
                CardImages.imageUrlService(context).getItemImageUrl(item, imageType, fillWidth = fillWidth, fillHeight = fillHeight)
            } else {
                null
            }
        // A Recently Added TV Shows Season or Series card (its "View more" page) shows its latest batch, as in the
        // row, never the unwatched total (owner 2026-12-09)
        val recentlyAddedShow =
            item?.recentlyAdded != null && (item.type == BaseItemKind.SEASON || item.type == BaseItemKind.SERIES)
        image.bind(
            ItemImageState(
                imageUrl = url,
                name = item?.name,
                showOverlay = true,
                favorite = dto?.userData?.isFavorite ?: false,
                watched = dto?.userData?.played ?: false,
                unwatchedCount = if (recentlyAddedShow) -1 else item?.countBadge ?: -1,
                watchedPercent = dto?.userData?.playedPercentage,
                numberOfVersions = dto?.mediaSourceCount ?: 0,
                accent = accent,
                progressAccent = typeAccent(item?.type),
                typeBadge = itemTypeBadge(context, item),
                countText = if (recentlyAddedShow) item?.episodeUnplayedCornerText else null,
                useFallbackText = false,
                scale = imageScale,
            ),
            style,
        )
        val captionVis = if (showTitle) View.VISIBLE else View.GONE
        if (caption.visibility != captionVis) caption.visibility = captionVis
        // Every grid card is as tall as one with a two-line title and a subtitle. Leanback's multi-column grid places
        // each card in its shortest column, so cards of different heights drifted out of their rows and UP/DOWN (which
        // moves by index, one row = one column count) landed on the wrong card; the Compose grid kept strict rows.
        if (showTitle) {
            val captionHeight = PosterCaptionView.heightPx(context, 2)
            (caption.layoutParams as? LinearLayout.LayoutParams)?.let { if (it.height != captionHeight) it.height = captionHeight }
        }
        // A season names its show: "Mia and Me" over "Season 4" ("Season 4 · 26 New" on Recently Added's View more page)
        caption.bind(item?.cardTitle, item?.cardSubtitle)
        caption.setCardFocused(frame.isFocused, animate = false)
    }

    override fun recycle() = image.recycle()

    companion object {
        /**
         * `gridCardHeight`: the height of a grid card at [widthPx] with a [titleLines]-line title and a subtitle, known
         * before items load (for headers sized to the first grid row).
         */
        fun heightPx(
            context: Context,
            widthPx: Int,
            imageAspectRatio: Float,
            showTitle: Boolean,
            titleLines: Int = 2,
        ): Int {
            val imageHeight = (widthPx / imageAspectRatio.coerceAtLeast(AspectRatios.MIN)).roundToInt()
            if (!showTitle) return imageHeight
            return imageHeight + context.dp(CardDimens.CAPTION_GAP_DP) + PosterCaptionView.heightPx(context, titleLines)
        }
    }
}

/**
 * `SeasonCard`: a poster [imageHeightDp] tall and `height × aspectRatio` wide (or [imageWidthDp] wide and
 * `width / aspectRatio` tall) with the poster caption, the image fitted on a transparent card. The overlay is off
 * unless `showImageOverlay` (extras turn it on). Used for seasons, extras, people's credits, search results…
 */
class SeasonCardView(
    context: Context,
) : BaseCardView(context) {
    val image = ItemImageView(context)
    val caption = PosterCaptionView(context)

    init {
        frame.content.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(caption, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(CardDimens.CAPTION_GAP_DP) })
        frame.addFocusListener { caption.setCardFocused(it) }
    }

    /**
     * `SeasonCard(item = …)`: image URL from the item's primary image at the card size. A season names its show ("Mia
     * and Me" over "Season 4", owner 2026-12-09) unless [namesShow] is false (the show's own page).
     */
    fun bind(
        item: BaseItem?,
        style: PageStyle,
        imageHeightDp: Float?,
        imageWidthDp: Float? = null,
        accent: Int = style.accentFor(item),
        showImageOverlay: Boolean = false,
        aspectRatio: Float = item?.aspectRatio ?: AspectRatios.TALL,
        namesShow: Boolean = true,
    ) {
        val url =
            item?.let {
                CardImages.imageUrlService(context).getItemImageUrl(
                    it,
                    ImageType.PRIMARY,
                    fillWidth = imageWidthDp?.let { w -> context.dpRound(w) },
                    fillHeight = imageHeightDp?.let { h -> context.dpRound(h) },
                )
            }
        bind(
            title = if (namesShow) item?.cardTitle else item?.title,
            subtitle = if (namesShow) item?.cardSubtitle else item?.subtitle,
            name = item?.name,
            imageUrl = url,
            isFavorite = item?.data?.userData?.isFavorite ?: false,
            isPlayed = item?.data?.userData?.played ?: false,
            unplayedItemCount = item?.countBadge ?: 0,
            playedPercentage = item?.data?.userData?.playedPercentage ?: 0.0,
            numberOfVersions = item?.data?.mediaSourceCount ?: 0,
            style = style,
            imageHeightDp = imageHeightDp,
            imageWidthDp = imageWidthDp,
            accent = accent,
            showImageOverlay = showImageOverlay,
            aspectRatio = aspectRatio,
            contentTitle = if (namesShow) item?.headerTitle else item?.title,
        )
    }

    /** `SeasonCard(title = …, imageUrl = …)`: [accent] defaults to the page accent (`LocalNeonAccent`) */
    fun bind(
        title: String?,
        subtitle: String?,
        name: String?,
        imageUrl: String?,
        isFavorite: Boolean,
        isPlayed: Boolean,
        unplayedItemCount: Int,
        playedPercentage: Double,
        numberOfVersions: Int,
        style: PageStyle,
        imageHeightDp: Float?,
        imageWidthDp: Float? = null,
        accent: Int = style.sectionAccent,
        showImageOverlay: Boolean = false,
        aspectRatio: Float = AspectRatios.TALL,
        contentTitle: String? = title,
    ) {
        val ratio = aspectRatio.coerceAtLeast(AspectRatios.MIN)
        val (w, h) =
            when {
                imageHeightDp != null -> context.dpRound(imageHeightDp * ratio) to context.dpRound(imageHeightDp)
                imageWidthDp != null -> context.dpRound(imageWidthDp) to context.dpRound(imageWidthDp / ratio)
                else -> context.dpRound(CardDimens.HEIGHT_2X3_DP * ratio) to context.dpRound(CardDimens.HEIGHT_2X3_DP.toFloat())
            }
        setFrameSize(w, h)
        layoutParams?.let { if (it.width != w) it.width = w }
        frame.setLook(cardFocusLook(context, style, accent, container = CardContainer.TRANSPARENT))
        frame.contentDescription = contentTitle
        image.bind(
            ItemImageState(
                imageUrl = imageUrl,
                name = name,
                showOverlay = showImageOverlay,
                favorite = isFavorite,
                watched = isPlayed,
                unwatchedCount = unplayedItemCount,
                watchedPercent = playedPercentage,
                numberOfVersions = numberOfVersions,
                accent = accent,
                progressAccent = accent,
                typeBadge = null,
                useFallbackText = false,
                scale = CardImageScale.FIT,
            ),
            style,
        )
        caption.bind(title, subtitle)
        caption.setCardFocused(frame.isFocused, animate = false)
    }

    override fun recycle() = image.recycle()
}

/**
 * `BannerCard` (Home rows): an image card `cardHeight × aspectRatio`, surfaceVariant behind the image, the name centred
 * when there is no image, the type badge top-left (WeaselTV), watched check and corner text (episode number or count)
 * top-right, favourite bottom-right and the progress bar. With `withTitle` it is `BannerCardWithTitle`: the poster
 * caption below and no name fallback. Collections shown by a non-primary image fall back to their poster.
 */
class BannerCardView(
    context: Context,
) : BaseCardView(context) {
    private val deferParts: Boolean = PerfFeatures.cards

    val image = CardImageView(context)
    private var fallbackText: AppCompatTextView? = null
    private var typeBadge: NeonBadgeView? = null
    private var topEnd: LinearLayout? = null
    private var watched: WatchedIconView? = null
    private var cornerText: CountBadgeView? = null
    private var favorite: FavoriteView? = null
    private var progress: CardProgressView? = null
    private var captionField: PosterCaptionView? = null

    val caption: PosterCaptionView get() = captionView()

    private var item: BaseItem? = null
    private var imageUrl: String? = null
    private var collectionPosterUrl: String? = null
    private var useSeries = true
    private var useCollectionPoster = false
    private var imageError = false
    private var displayName: String? = null
    private var loadGeneration = 0

    init {
        val content = frame.content
        content.clipChildren = false
        content.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        if (!deferParts) {
            fallbackView()
            typeBadgeView()
            topEndView()
            watchedView()
            cornerTextView()
            favoriteView()
            progressView()
            captionView()
        }
        frame.addFocusListener { captionField?.setCardFocused(it) }
    }

    private fun fallbackView(): AppCompatTextView =
        fallbackText ?: AppCompatTextView(context)
            .apply {
                gravity = Gravity.CENTER
                val pad = context.dp(16)
                setPadding(pad, pad, pad, pad)
            }.also {
                fallbackText = it
                frame.content.addView(it, 1, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
            }

    private fun typeBadgeView(): NeonBadgeView =
        typeBadge ?: NeonBadgeView(context).also {
            typeBadge = it
            val index = 1 + if (fallbackText != null) 1 else 0
            frame.content.addView(it, index, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
        }

    private fun topEndView(): LinearLayout =
        topEnd ?: LinearLayout(context)
            .apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }.also {
                topEnd = it
                val index = 1 + (if (fallbackText != null) 1 else 0) + (if (typeBadge != null) 1 else 0)
                frame.content.addView(it, index, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
            }

    private fun watchedView(): WatchedIconView =
        watched ?: WatchedIconView(context).also {
            watched = it
            topEndView().addView(it, 0, LinearLayout.LayoutParams(WRAP, WRAP))
        }

    private fun cornerTextView(): CountBadgeView =
        cornerText ?: CountBadgeView(context).also {
            cornerText = it
            topEndView().addView(it, LinearLayout.LayoutParams(WRAP, WRAP))
        }

    private fun favoriteView(): FavoriteView =
        favorite ?: FavoriteView(context, 16f).also {
            favorite = it
            val index =
                1 + (if (fallbackText != null) 1 else 0) + (if (typeBadge != null) 1 else 0) + (if (topEnd != null) 1 else 0)
            frame.content.addView(it, index, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END))
        }

    private fun progressView(): CardProgressView =
        progress ?: CardProgressView(context).also {
            progress = it
            frame.content.addView(it, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM or Gravity.START))
        }

    private fun captionView(): PosterCaptionView =
        captionField ?: PosterCaptionView(context).also {
            captionField = it
            addView(it, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(CardDimens.CAPTION_GAP_DP) })
        }

    private fun setMarginsIfChanged(
        view: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val lp = view.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin != left || lp.topMargin != top || lp.rightMargin != right || lp.bottomMargin != bottom) {
            lp.setMargins(left, top, right, bottom)
            view.requestLayout()
        }
    }

    /**
     * @param name shown centred when there is no image (Home passes `seriesName ?: name`); ignored with [withTitle]
     * @param withTitle `BannerCardWithTitle`: [title] / [subtitle] below the card
     */
    fun bind(
        item: BaseItem?,
        style: PageStyle,
        name: String? = null,
        cardHeightDp: Float = 120f,
        aspectRatio: Float = AspectRatios.WIDE,
        accent: Int = style.accentFor(item),
        cornerText: String? = null,
        played: Boolean = false,
        favorite: Boolean = false,
        playPercent: Double = 0.0,
        imageType: ImageType = ImageType.PRIMARY,
        imageScale: CardImageScale = CardImageScale.FILL_BOUNDS,
        useSeriesForPrimary: Boolean = true,
        cornerTextScale: Float = 1f,
        typeBadge: String? = null,
        withTitle: Boolean = false,
        title: String? = null,
        subtitle: String? = null,
    ) {
        val nextDisplayName = if (withTitle) null else name
        displayName = nextDisplayName
        val cardHeight = context.dpRound(cardHeightDp)
        // BannerCard sizes the card by the raw ratio; BannerCardWithTitle's column uses the ratio clamped to 2:3
        setFrameSize(context.dpRound(cardHeightDp * aspectRatio), cardHeight)
        val columnWidth =
            if (withTitle) {
                context.dpRound(
                    cardHeightDp * aspectRatio.coerceAtLeast(AspectRatios.MIN),
                )
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
        layoutParams?.let { if (it.width != columnWidth) it.width = columnWidth }
        frame.setLook(cardFocusLook(context, style, accent, container = CardContainer.SURFACE_VARIANT))
        frame.contentDescription =
            (nextDisplayName ?: item?.title)?.let {
                if (item?.type == BaseItemKind.EPISODE) listOfNotNull(it, item.subtitle).joinToString(", ") else it
            }

        // Image: the override (streaming services' posters) or the item image at the card height
        val service = CardImages.imageUrlService(context)
        val newUrl = item?.let { it.imageUrlOverride ?: service.getItemImageUrl(it, imageType, null, cardHeight, useSeriesForPrimary) }
        val newCollectionUrl =
            if (item?.type == BaseItemKind.BOX_SET && imageType != ImageType.PRIMARY) {
                service.getItemImageUrl(item, ImageType.PRIMARY, fillHeight = cardHeight, useSeriesForPrimary = false)
            } else {
                null
            }
        // Retry after image-setting changes, even when a collection's URL stays the same
        val reset = item != this.item || newUrl != imageUrl || useSeriesForPrimary != useSeries
        this.item = item
        imageUrl = newUrl
        collectionPosterUrl = newCollectionUrl
        useSeries = useSeriesForPrimary
        image.imageScale = imageScale
        if (reset) {
            loadGeneration++
            useCollectionPoster = false
            imageError = false
            loadDisplayed()
        }
        showImageOrFallback()

        val showType = typeBadge != null && AppTheme.isNeon
        val showWatched = played && (playPercent <= 0 || playPercent >= 100)
        val showCorner = cornerText != null
        val showTopEnd = showWatched || showCorner
        val showProgress = playPercent > 0 && playPercent < 100

        if (showType || showTopEnd || favorite) {
            // Badges: LocalPosterCountAppearance ?: LocalHomeCardAppearance
            val appearance = style.posterCountAppearance.takeIf { AppTheme.isNeon } ?: style.homeCardAppearance
            val insetX = appearance.badgeHorizontalInsetDp?.let { context.dp(it) } ?: context.dpRound(4f * cornerTextScale)
            val insetY = appearance.badgeVerticalInsetDp?.let { context.dp(it) } ?: context.dpRound(4f * cornerTextScale)

            if (showType) {
                val badge = typeBadgeView()
                if (badge.visibility != View.VISIBLE) badge.visibility = View.VISIBLE
                badge.bind(typeBadge!!, accent, style.posterCountAppearance)
                setMarginsIfChanged(badge, insetX, insetY, insetX, insetY)
            } else {
                this.typeBadge?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            }

            if (showTopEnd) {
                val row = topEndView()
                if (row.visibility != View.VISIBLE) row.visibility = View.VISIBLE
                if (showWatched) {
                    val w = watchedView()
                    if (w.visibility != View.VISIBLE) w.visibility = View.VISIBLE
                } else {
                    watched?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
                }
                if (showCorner) {
                    val padX = appearance.badgeHorizontalPaddingDp?.let { context.dp(it) } ?: context.dpRound(4f * cornerTextScale)
                    val padY = appearance.badgeVerticalPaddingDp?.let { context.dp(it) } ?: context.dpRound(4f * cornerTextScale)
                    val baseSize = roleSpec(TextRole.BODY_SMALL).sizeSp
                    val corner = cornerTextView()
                    if (corner.visibility != View.VISIBLE) corner.visibility = View.VISIBLE
                    corner.bind(
                        cornerText!!,
                        roleSpec(TextRole.BODY_SMALL, sizeSp = appearance.badgeTextSizeSp?.toFloat() ?: (baseSize * cornerTextScale)),
                        appearance.badgeTextOpacityPercent / 100f,
                        ((appearance.badgeBackgroundOpacityPercent / 100f).coerceIn(0f, 1f) * 255).toInt() shl 24,
                        appearance.badgeCornerPercent,
                        padX,
                        padY,
                    )
                } else {
                    this.cornerText?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
                }
                row.spaceChildren(context.dp(4))
                setMarginsIfChanged(row, insetX, insetY, insetX, insetY)
            } else {
                topEnd?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            }

            if (favorite) {
                val fav = favoriteView()
                if (fav.visibility != View.VISIBLE) fav.visibility = View.VISIBLE
                val lp = fav.layoutParams as FrameLayout.LayoutParams
                if (lp.marginEnd != insetX || lp.bottomMargin != insetY) {
                    lp.marginEnd = insetX
                    lp.bottomMargin = insetY
                    fav.requestLayout()
                }
            } else {
                this.favorite?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            }
        } else {
            this.typeBadge?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            topEnd?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            this.favorite?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        }

        if (showProgress) {
            val bar = progressView()
            if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
            bar.bind(playPercent, typeAccent(item?.type))
        } else {
            progress?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        }

        if (withTitle) {
            val cap = captionView()
            if (cap.visibility != View.VISIBLE) cap.visibility = View.VISIBLE
            cap.bind(title, subtitle)
            cap.setCardFocused(frame.isFocused, animate = false)
        } else {
            captionField?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        }
    }

    private fun displayedUrl(): String? = if (useCollectionPoster) collectionPosterUrl else imageUrl

    private fun loadDisplayed() {
        val url = displayedUrl()
        if (url == null) {
            image.clear()
            return
        }
        val generation = loadGeneration
        image.load(url, onError = {
            if (generation != loadGeneration || displayedUrl() != url) return@load
            val collection = collectionPosterUrl
            if (!useCollectionPoster && collection != null && collection != url) {
                useCollectionPoster = true
                loadDisplayed()
            } else {
                imageError = true
            }
            showImageOrFallback()
        })
    }

    private fun showImageOrFallback() {
        val showImage = !imageError && displayedUrl() != null
        val imageVis = if (showImage) View.VISIBLE else View.INVISIBLE
        if (image.visibility != imageVis) image.visibility = imageVis
        if (showImage) {
            fallbackText?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        } else {
            val fb = fallbackView()
            fb.applySpec(roleSpec(TextRole.TITLE_MEDIUM))
            fb.setTextColor(AppTheme.palette.onSurfaceVariant)
            val text = displayName.orEmpty()
            if (fb.text != text) fb.text = text
            if (fb.visibility != View.VISIBLE) fb.visibility = View.VISIBLE
        }
    }

    override fun recycle() {
        loadGeneration++
        image.clear()
        item = null
        imageUrl = null
        collectionPosterUrl = null
        displayName = null
    }
}

/** Requests poster with one action or status badge, and the title and release year below. */
class DiscoverItemCardView(
    context: Context,
) : BaseCardView(context) {
    val image = ItemImageView(context)
    private val availability = AvailabilityIndicatorView(context)
    private val badge =
        NeonBadgeView(context).apply {
            isSingleLine = false
            // "Next episode not dated yet · 28 of 28 episodes · Last known status"
            maxLines = 6
            gravity = Gravity.CENTER
            setBackgroundColor(NeonColors.STAGE)
        }
    val caption = PosterCaptionView(context)
    private var badgeStyle: PageStyle? = null
    private var boundItem: DiscoverItem? = null
    internal var onPosterVisibility: ((Boolean) -> Unit)? = null
        set(value) {
            field?.invoke(false)
            field = value
            if (isShown) value?.invoke(true)
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onPosterVisibility?.invoke(isShown)
    }

    override fun onVisibilityChanged(
        changedView: View,
        visibility: Int,
    ) {
        super.onVisibilityChanged(changedView, visibility)
        onPosterVisibility?.invoke(isShown)
    }

    override fun onDetachedFromWindow() {
        onPosterVisibility?.invoke(false)
        super.onDetachedFromWindow()
    }

    internal fun showStatus(label: String?) {
        val item = boundItem
        val style = badgeStyle
        val media = item?.type == SeerrItemType.MOVIE || item?.type == SeerrItemType.TV
        val available = item?.availability == SeerrAvailability.AVAILABLE
        val text =
            when {
                item == null || style == null -> null
                !media -> itemKindLabel(context, item.type.baseItemKind)
                available -> context.getString(R.string.request_available)
                item.availability == SeerrAvailability.UNKNOWN -> context.getString(R.string.request)
                else -> label
            }
        frame.contentDescription = listOfNotNull(item?.title, text).joinToString(", ")
        // Keep the original Seerr indicator if monitored progress is unavailable.
        availability.bind(if (text == null) item?.availability else null)
        badge.visibility = if (text == null) GONE else VISIBLE
        if (text == null || item == null || style == null) return
        val color =
            when {
                available -> NeonColors.GREEN
                media && item.availability == SeerrAvailability.UNKNOWN -> NeonColors.VOLT
                else -> neonGlowAccent(typeAccent(item.type.baseItemKind))
            }
        badge.bind(text, color, style.posterCountAppearance, filled = available)
    }

    init {
        gravity = Gravity.CENTER_HORIZONTAL
        val content = frame.content
        content.clipChildren = false
        content.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        content.addView(availability, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
        content.addView(badge, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
        addView(caption, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(CardDimens.CAPTION_GAP_DP) })
        frame.addFocusListener { caption.setCardFocused(it) }
    }

    /**
     * @param widthPx card width; null for the default `Cards.height2x3 × 2:3` (grids pass their column width)
     * @param accent default: the type accent of movies and shows on WeaselTV, else the page accent (`LocalNeonAccent`)
     */
    fun bind(
        item: DiscoverItem?,
        style: PageStyle,
        widthPx: Int? = null,
        showOverlay: Boolean = true,
        accent: Int = defaultAccent(item, style),
    ) {
        val w = widthPx ?: context.dpRound(CardDimens.HEIGHT_2X3_DP * AspectRatios.TALL)
        setFrameSize(w, (w / AspectRatios.TALL).roundToInt())
        layoutParams?.let { if (it.width != w) it.width = w }
        frame.setLook(cardFocusLook(context, style, accent, container = CardContainer.TRANSPARENT))
        onPosterVisibility = null
        boundItem = item
        badgeStyle = style.takeIf { showOverlay }
        val appearance = style.posterCountAppearance
        val insetX = context.dp(appearance?.badgeHorizontalInsetDp ?: 6)
        val insetY = context.dp(appearance?.badgeVerticalInsetDp ?: 6)
        val badgeLp = badge.layoutParams as FrameLayout.LayoutParams
        if (badgeLp.leftMargin != insetX || badgeLp.topMargin != insetY || badgeLp.rightMargin != insetX ||
            badgeLp.bottomMargin != insetY
        ) {
            badgeLp.setMargins(insetX, insetY, insetX, insetY)
            badge.requestLayout()
        }
        showStatus(null)
        image.bind(
            ItemImageState(
                imageUrl = item?.posterUrl,
                name = item?.title,
                showOverlay = false,
                favorite = false,
                watched = false,
                unwatchedCount = 0,
                watchedPercent = null,
                numberOfVersions = -1,
                accent = accent,
                useFallbackText = false,
                scale = CardImageScale.FILL_BOUNDS,
            ),
            style,
        )
        // As tall as a two-line title and a subtitle, so cards keep their rows in multi-column grids (see GridCardView)
        val captionHeight = PosterCaptionView.heightPx(context, 2)
        (caption.layoutParams as? LinearLayout.LayoutParams)?.let { if (it.height != captionHeight) it.height = captionHeight }
        caption.bind(item?.title, item?.releaseDate?.year?.toString())
        caption.setCardFocused(frame.isFocused, animate = false)
    }

    override fun recycle() {
        onPosterVisibility = null
        boundItem = null
        image.recycle()
    }

    companion object {
        /** `AppColors.Discover` */
        const val DISCOVER_GREEN = 0xFF4ADE80.toInt()
        const val DISCOVER_YELLOW = 0xFFEAB308.toInt()

        fun defaultAccent(
            item: DiscoverItem?,
            style: PageStyle,
        ): Int =
            if (AppTheme.isNeon && (item?.type == SeerrItemType.MOVIE || item?.type == SeerrItemType.TV)) {
                typeAccent(item.type.baseItemKind)
            } else {
                style.sectionAccent
            }

        /** Map [SeerrAvailability] to the indicator shown (BLOCKLISTED / UNKNOWN / DELETED show none) */
        internal fun indicatorFor(availability: SeerrAvailability?): AvailabilityIndicatorView.Kind? =
            when (availability) {
                SeerrAvailability.PENDING, SeerrAvailability.PROCESSING -> AvailabilityIndicatorView.Kind.PENDING
                SeerrAvailability.PARTIALLY_AVAILABLE -> AvailabilityIndicatorView.Kind.PARTIAL
                SeerrAvailability.AVAILABLE -> AvailabilityIndicatorView.Kind.AVAILABLE
                SeerrAvailability.BLOCKLISTED, SeerrAvailability.UNKNOWN, SeerrAvailability.DELETED, null -> null
            }
    }
}

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
