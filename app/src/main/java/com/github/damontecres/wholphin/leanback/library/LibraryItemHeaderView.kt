package com.github.damontecres.wholphin.leanback.library

import android.content.Context
import android.graphics.PorterDuff
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import coil3.load
import coil3.svg.SvgDecoder
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonSections
import com.github.damontecres.wholphin.leanback.theme.NeonType
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyNeonEyebrow
import com.github.damontecres.wholphin.leanback.theme.applyTextRole
import com.github.damontecres.wholphin.leanback.theme.applyTextStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.streamingProviderAccent
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.text.PosterOverviewView
import com.github.damontecres.wholphin.leanback.widget.text.QuickDetailsView
import com.github.damontecres.wholphin.leanback.widget.text.TitleOrLogoView
import com.github.damontecres.wholphin.leanback.widget.text.logoUrlFor
import com.github.damontecres.wholphin.preferences.DisplayToggle
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.showOverviews
import com.github.damontecres.wholphin.ui.components.itemKindLabel
import com.github.damontecres.wholphin.ui.components.providerWordmark
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import org.jellyfin.sdk.model.api.BaseItemKind
import java.util.EnumSet

/**
 * A vertical [LinearLayout] whose children can take a fraction of its width (Compose `fillMaxWidth(fraction)`); other
 * children keep their own layout params.
 */
internal open class FractionColumn(
    context: Context,
) : LinearLayout(context) {
    private val fractions = HashMap<View, Float>()

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    fun addFraction(
        view: View,
        fraction: Float,
        params: LayoutParams = LayoutParams(0, WRAP),
    ) {
        fractions[view] = fraction
        addView(view, params)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        fractions.forEach { (view, fraction) ->
            val lp = view.layoutParams ?: return@forEach
            val w = (width * fraction).toInt().coerceAtLeast(0)
            if (lp.width != w) lp.width = w
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * The header above Home-style rows and library grids with details (`HomePageHeader`), for the focused [BaseItem]:
 * the eyebrow ("MOVIE · Drama · Thriller" in the item's accent, WeaselTV), the title or logo, the episode name, the
 * quick details and the overview (three lines, two for episodes; an empty 48dp + 12dp gap without one). [compactDetails]
 * is the first Recommended row's compact form (20sp title or a 28dp logo, one overview line); [compactLogo] limits the
 * logo to 40dp. A streaming service collection shows [StreamingProviderHeaderView] instead (WeaselTV).
 */
class LibraryItemHeaderView(
    context: Context,
    private val cards: View,
) : FrameLayout(context) {
    private class NormalViews(
        context: Context,
        cards: View,
    ) {
        val root = FractionColumn(context)
        val eyebrow = TextView(context)
        val titleOrLogo = TitleOrLogoView(context)
        val titleBox = MaxHeightScaleFrame(context).apply { addView(titleOrLogo, LayoutParams(MATCH, WRAP)) }
        val details = FractionColumn(context)
        val episodeName = episodeNameView(context)
        val quickDetails = QuickDetailsView(context)
        val overview = PosterOverviewView(context, cards)
        val overviewSpace = Space(context)

        init {
            // Normal: Column(spacing 4) { eyebrow; TitleOrLogo (75 %); Column(spacing 8, 92 % / 60 %) { … } }
            root.addView(eyebrow, LinearLayout.LayoutParams(WRAP, WRAP).apply { bottomMargin = context.dp(4) })
            root.addFraction(titleBox, .75f, LinearLayout.LayoutParams(0, WRAP).apply { topMargin = context.dp(4) })
            details.addView(episodeName, LinearLayout.LayoutParams(MATCH, WRAP))
            details.addView(quickDetails, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
            details.addView(overview, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
            details.addView(overviewSpace, LinearLayout.LayoutParams(MATCH, 0).apply { topMargin = context.dp(8) })
            root.addFraction(
                details,
                if (AppTheme.isNeon) .92f else .6f,
                LinearLayout.LayoutParams(0, WRAP).apply { topMargin = context.dp(4) },
            )
        }
    }

    private class CompactViews(
        context: Context,
        cards: View,
    ) {
        val root = FractionColumn(context)
        val eyebrow = TextView(context)
        val row = LinearLayout(context)
        val logoView = TitleOrLogoView(context)
        val title = TextView(context)
        val episode = episodeNameView(context)
        val quick = QuickDetailsView(context)
        val overview = PosterOverviewView(context, cards)

        init {
            // Compact: Column(spacing 2) { eyebrow; Row(spacing 12, 92 %) { logo / title; episode }; QuickDetails; overview (92 %) }
            root.addView(eyebrow, LinearLayout.LayoutParams(WRAP, WRAP))
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            logoView.small = true
            row.addView(logoView, LinearLayout.LayoutParams(context.dp(160), context.dp(28)).apply { marginEnd = context.dp(12) })
            row.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = context.dp(12) })
            row.addView(episode, LinearLayout.LayoutParams(0, WRAP, 1f))
            root.addFraction(row, .92f, LinearLayout.LayoutParams(0, WRAP).apply { topMargin = context.dp(2) })
            root.addView(quick, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(2) })
            root.addFraction(overview, .92f, LinearLayout.LayoutParams(0, WRAP).apply { topMargin = context.dp(2) })
        }
    }

    // Lazily inflated on first bind() that uses each presentation mode.
    private var normalViews: NormalViews? = null
    private var compactViews: CompactViews? = null
    private var providerView: StreamingProviderHeaderView? = null

    init {
        clipChildren = false
        clipToPadding = false
    }

    private fun ensureNormal(): NormalViews =
        normalViews ?: NormalViews(context, cards).also {
            normalViews = it
            addView(it.root, LayoutParams(MATCH, WRAP))
        }

    private fun ensureCompact(): CompactViews =
        compactViews ?: CompactViews(context, cards).also {
            compactViews = it
            addView(it.root, LayoutParams(MATCH, WRAP))
        }

    private fun ensureProvider(): StreamingProviderHeaderView =
        providerView ?: StreamingProviderHeaderView(context).also {
            providerView = it
            addView(it, LayoutParams(MATCH, WRAP))
        }

    /** The item [bind] shows, and that bind again (for a show's overview that came in after) */
    private var shownItem: BaseItem? = null
    private var rebind: (() -> Unit)? = null

    /**
     * Show [item] (null: an empty header of the same size). [style] gives the accent (`neonAccentFor(item)`);
     * [toggles] the quick details pieces enabled in the settings.
     */
    fun bind(
        item: BaseItem?,
        style: PageStyle,
        showLogo: Boolean,
        compactLogo: Boolean = false,
        compactDetails: Boolean = false,
        toggles: Set<DisplayToggle> = EnumSet.allOf(DisplayToggle::class.java),
    ) {
        shownItem = item
        rebind = { bind(item, style, showLogo, compactLogo, compactDetails, toggles) }
        val neon = AppTheme.isNeon
        if (neon && item != null && StreamingCollections.isStreamingCollection(item.data)) {
            normalViews?.root?.visibility = GONE
            compactViews?.root?.visibility = GONE
            val provider = ensureProvider()
            provider.visibility = VISIBLE
            provider.bind(item, style, toggles)
            return
        }
        providerView?.visibility = GONE
        val dto = item?.data
        val isEpisode = item?.type == BaseItemKind.EPISODE
        val eyebrowText =
            item?.let {
                listOfNotNull(
                    itemKindLabel(context, it.type),
                    dto
                        ?.genres
                        ?.take(2)
                        ?.joinToString(" · ")
                        ?.takeIf { g -> g.isNotBlank() },
                ).joinToString(" · ")
            }
        val accent = style.accentFor(item)
        val subtitle = if (isEpisode) dto?.name else null
        val logoUrl = logoUrlFor(item, CardImages.imageUrlService(context))
        // A season reads "Show · Season 4", with its show's overview when it has none (owner 2026-12-09)
        val title = item?.headerTitle
        val overviewText =
            showOverviews(context).headerOverview(item) { if (shownItem === item) rebind?.invoke() }
        val palette = AppTheme.palette
        if (compactDetails) {
            normalViews?.root?.visibility = GONE
            val c = ensureCompact()
            c.root.visibility = VISIBLE
            c.eyebrow.visibility = if (eyebrowText != null) VISIBLE else GONE
            eyebrowText?.let { c.eyebrow.applyNeonEyebrow(it, accent) }
            // spacedBy(2): no gap above the title row without the eyebrow
            val rowLp = c.row.layoutParams as LinearLayout.LayoutParams
            val rowTop = if (eyebrowText != null) context.dp(2) else 0
            if (rowLp.topMargin != rowTop) {
                rowLp.topMargin = rowTop
                c.row.layoutParams = rowLp
            }
            if (showLogo && logoUrl != null) {
                c.logoView.visibility = VISIBLE
                c.title.visibility = GONE
                c.logoView.bind(title, logoUrl, showLogo = true)
            } else {
                c.logoView.visibility = GONE
                c.title.visibility = VISIBLE
                c.title.applyTextStyle(NeonType.hero(20f))
                c.title.setTextColor(palette.onSurface)
                c.title.maxLines = 1
                c.title.ellipsize = android.text.TextUtils.TruncateAt.END
                c.title.text = title.orEmpty().uppercase()
            }
            c.episode.visibility = if (subtitle != null) VISIBLE else GONE
            c.episode.text = subtitle.orEmpty()
            // spacedBy(12) only between shown pieces
            val endMargin = if (subtitle != null) context.dp(12) else 0
            val titleLp = c.title.layoutParams as LinearLayout.LayoutParams
            if (titleLp.marginEnd != endMargin) {
                titleLp.marginEnd = endMargin
                c.title.layoutParams = titleLp
            }
            val logoLp = c.logoView.layoutParams as LinearLayout.LayoutParams
            if (logoLp.marginEnd != endMargin) {
                logoLp.marginEnd = endMargin
                c.logoView.layoutParams = logoLp
            }
            c.quick.bind(item?.ui?.quickDetailsText, item?.timeRemainingOrRuntime, dto?.endDate, toggles)
            c.overview.visibility = if (overviewText.isNotNullOrBlank()) VISIBLE else GONE
            c.overview.applyTextStyle(NeonType.body())
            c.overview.setTextColor(0xFFFFFFFF.toInt())
            c.overview.maxLines = 1
            c.overview.bind(item?.id, overviewText)
            return
        }
        compactViews?.root?.visibility = GONE
        val n = ensureNormal()
        n.root.visibility = VISIBLE
        n.eyebrow.visibility = if (neon && eyebrowText != null) VISIBLE else GONE
        eyebrowText?.let { n.eyebrow.applyNeonEyebrow(it, accent) }
        // spacedBy(4): no gap above the title without the eyebrow
        val titleLp = n.titleBox.layoutParams as LinearLayout.LayoutParams
        val titleTop = if (n.eyebrow.visibility == VISIBLE) context.dp(4) else 0
        if (titleLp.topMargin != titleTop) {
            titleLp.topMargin = titleTop
            n.titleBox.layoutParams = titleLp
        }
        n.titleOrLogo.bind(title, logoUrl, showLogo)
        n.titleBox.maxHeightPx = if (compactLogo && showLogo && logoUrl != null) context.dp(40) else null
        n.episodeName.visibility = if (subtitle != null) VISIBLE else GONE
        n.episodeName.text = subtitle.orEmpty()
        val quickLp = n.quickDetails.layoutParams as LinearLayout.LayoutParams
        val quickTop = if (subtitle != null) context.dp(8) else 0
        if (quickLp.topMargin != quickTop) {
            quickLp.topMargin = quickTop
            n.quickDetails.layoutParams = quickLp
        }
        n.quickDetails.bind(item?.ui?.quickDetailsText, item?.timeRemainingOrRuntime, dto?.endDate, toggles)
        if (overviewText.isNotNullOrBlank()) {
            n.overview.visibility = VISIBLE
            n.overviewSpace.visibility = GONE
            if (neon) n.overview.applyTextStyle(NeonType.body()) else n.overview.applyTextRole(TextRole.BODY_MEDIUM)
            n.overview.setTextColor(if (neon) 0xFFFFFFFF.toInt() else palette.onSurface)
            n.overview.maxLines = if (isEpisode) 2 else 3
            n.overview.bind(item?.id, overviewText)
            val targetWidth = if (neon) MATCH else context.dp(400)
            val ovLp = n.overview.layoutParams as LinearLayout.LayoutParams
            if (ovLp.width != targetWidth) {
                ovLp.width = targetWidth
                n.overview.layoutParams = ovLp
            }
        } else {
            n.overview.visibility = GONE
            n.overviewSpace.visibility = VISIBLE
            val targetHeight = context.dp(48f + if (!isEpisode) 12f else 0f)
            val targetWidth = if (neon) MATCH else context.dp(400)
            val spaceLp = n.overviewSpace.layoutParams as LinearLayout.LayoutParams
            if (spaceLp.height != targetHeight || spaceLp.width != targetWidth) {
                spaceLp.height = targetHeight
                spaceLp.width = targetWidth
                n.overviewSpace.layoutParams = spaceLp
            }
        }
    }

    private companion object {
        /** `EpisodeName`: headlineSmall at 20sp, onSurface, one line */
        fun episodeNameView(context: Context): TextView =
            TextView(context).apply {
                applyTextRole(TextRole.HEADLINE_SMALL, sizeSp = 20f)
                setTextColor(AppTheme.palette.onSurface)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
    }
}

/**
 * `StreamingProviderHeader`: a streaming service collection's header with its bundled wordmark at the end (56 % wide,
 * 120dp tall, 64dp from the end) and, in the first 42 %, the COLLECTION eyebrow, the title, the quick details and
 * "Everything on <service> in one place" (two lines).
 */
class StreamingProviderHeaderView(
    context: Context,
) : FrameLayout(context) {
    private val wordmark = StreamingProviderWordmarkView(context)
    private val column = FractionColumn(context)
    private val eyebrow = TextView(context)
    private val title = TitleOrLogoView(context)
    private val quickDetails = QuickDetailsView(context)
    private val description = TextView(context)

    init {
        clipChildren = false
        val wordmarkBox = FractionColumn(context).apply { gravity = Gravity.END }
        wordmarkBox.addFraction(wordmark, .56f, LinearLayout.LayoutParams(0, context.dp(120)).apply { marginEnd = context.dp(64) })
        addView(wordmarkBox, LayoutParams(MATCH, WRAP, Gravity.CENTER_VERTICAL))
        val inner =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
            }
        inner.addView(eyebrow, LinearLayout.LayoutParams(WRAP, WRAP))
        inner.addView(title, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
        inner.addView(quickDetails, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
        inner.addView(description, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
        column.addFraction(inner, .42f)
        addView(column, LayoutParams(MATCH, WRAP))
    }

    fun bind(
        item: BaseItem,
        style: PageStyle,
        toggles: Set<DisplayToggle>,
    ) {
        eyebrow.applyNeonEyebrow(context.getString(R.string.collection), NeonSections.Collections.glow)
        title.bind(item.title, null, showLogo = false)
        quickDetails.bind(item.ui.quickDetailsText, item.timeRemainingOrRuntime, item.data.endDate, toggles)
        description.applyTextStyle(NeonType.body())
        description.setTextColor(0xFFFFFFFF.toInt())
        description.maxLines = 2
        description.ellipsize = android.text.TextUtils.TruncateAt.END
        description.text = context.getString(R.string.streaming_provider_description, item.name.orEmpty())
        wordmark.bind(item.name, style.sectionAccent)
    }
}

/**
 * `StreamingProviderWordmark`: a streaming service's bundled wordmark (assets/provider-wordmarks), fitted, tinted like
 * its Home row and collection cards (Peacock keeps its colours; Netflix, Hulu, Prime Video, AMC+, MGM+, BritBox,
 * Crunchyroll and Hallmark take the provider colour; the rest white). Nothing for services without one.
 */
class StreamingProviderWordmarkView(
    context: Context,
) : ImageView(context) {
    init {
        scaleType = ScaleType.FIT_CENTER
    }

    /** @param fallbackAccent the accent when the provider has no colour (`LocalNeonAccent`) */
    fun bind(
        name: String?,
        fallbackAccent: Int,
    ) {
        val file = providerWordmark(name)
        if (file == null) {
            visibility = GONE
            setImageDrawable(null)
            return
        }
        visibility = VISIBLE
        val providerColor = streamingProviderAccent(name) ?: fallbackAccent
        when (file) {
            "peacock.svg" -> {
                clearColorFilter()
            }

            "netflix.svg", "hulu.svg", "prime_video.svg", "amc.png", "mgm.svg",
            "britbox.svg", "crunchyroll.svg", "hallmark.svg",
            -> {
                setColorFilter(providerColor, PorterDuff.Mode.SRC_IN)
            }

            else -> {
                setColorFilter(0xFFFFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
            }
        }
        load("file:///android_asset/provider-wordmarks/$file") {
            if (file.endsWith(".svg")) decoderFactory(SvgDecoder.Factory())
        }
    }
}

/**
 * Lays out its child at its natural size and, when taller than [maxHeightPx], scales it down from the top-left corner
 * (the old `heightIn(max = 40.dp)` on a fitted logo, which shrinks it keeping its shape).
 */
internal class MaxHeightScaleFrame(
    context: Context,
) : FrameLayout(context) {
    var maxHeightPx: Int? = null
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }
    private var scale = 1f

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val child = if (childCount > 0) getChildAt(0) else null
        val max = maxHeightPx
        val natural = child?.measuredHeight ?: 0
        scale = if (max != null && natural > max) max.toFloat() / natural else 1f
        setMeasuredDimension(measuredWidth, (natural * scale).toInt() + paddingTop + paddingBottom)
    }

    override fun onLayout(
        changed: Boolean,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) {
        val child = if (childCount > 0) getChildAt(0) else return
        child.layout(paddingLeft, paddingTop, paddingLeft + child.measuredWidth, paddingTop + child.measuredHeight)
        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = scale
        child.scaleY = scale
    }
}
