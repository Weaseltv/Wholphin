package com.github.damontecres.wholphin.leanback.detail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.drawable.toBitmap
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.target
import coil3.svg.SvgDecoder
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.filter.DefaultFilterOptions
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.GetItemsFilter
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.ControlBorder
import com.github.damontecres.wholphin.leanback.theme.ControlColors
import com.github.damontecres.wholphin.leanback.theme.ControlStyles
import com.github.damontecres.wholphin.leanback.theme.ControlSurfaceStyle
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.NeonSections
import com.github.damontecres.wholphin.leanback.theme.NeonType
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.TextRole
import com.github.damontecres.wholphin.leanback.theme.applyNeonEyebrow
import com.github.damontecres.wholphin.leanback.theme.applyTextStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.provideNeonAccent
import com.github.damontecres.wholphin.leanback.theme.streamingProviderAccent
import com.github.damontecres.wholphin.leanback.theme.typeAccent
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.CircularProgressView
import com.github.damontecres.wholphin.leanback.widget.text.GenreTextView
import com.github.damontecres.wholphin.leanback.widget.text.HeaderDimens
import com.github.damontecres.wholphin.leanback.widget.text.OverviewTextView
import com.github.damontecres.wholphin.leanback.widget.text.QuickDetailsView
import com.github.damontecres.wholphin.leanback.widget.text.TitleOrLogoView
import com.github.damontecres.wholphin.leanback.widget.text.enabledDisplayToggles
import com.github.damontecres.wholphin.leanback.widget.text.logoUrlFor
import com.github.damontecres.wholphin.leanback.widget.text.reportDetailActionHeight
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.StreamingCollections
import com.github.damontecres.wholphin.services.StreamingQuickList
import com.github.damontecres.wholphin.ui.components.StreamingTypeFilters
import com.github.damontecres.wholphin.ui.components.TypeFilterOption
import com.github.damontecres.wholphin.ui.components.itemKindLabel
import com.github.damontecres.wholphin.ui.data.MovieSortOptions
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.detail.collection.CollectionState
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import org.jellyfin.sdk.model.api.BaseItemKind
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/*
 * The collection page's pieces as Views: CollectionDetailsHeader.kt, CollectionButtons.kt (with TypeFilterButton and
 * QuickListButton from TypeFilterButton.kt), StreamingProviderWordmark / StreamingProviderHeader and the focused
 * item's header (HomePage.kt `HomePageHeader`; DETAILS-private ports of LIBRARY's and HOME's composables).
 */

/** `collectionGridTopPadding()`: room above the grid's first row for a focused card's enlargement and glow */
internal fun collectionGridTopPaddingDp(): Float = if (AppTheme.isNeon) 20f else 16f

/** The bundled wordmark file of a streaming service (`providerWordmark`), or null */
internal fun providerWordmark(name: String?): String? =
    when (name?.trim()?.lowercase(Locale.ROOT)) {
        "netflix" -> "netflix.svg"
        "disney+", "disney plus" -> "disney.svg"
        "hulu" -> "hulu.svg"
        "max", "hbo", "hbo max", "max (hbo)" -> "max.svg"
        "prime video", "amazon prime video" -> "prime_video.svg"
        "paramount+", "paramount plus" -> "paramount.svg"
        "peacock" -> "peacock.svg"
        "apple tv", "apple tv+", "apple tv plus" -> "apple_tv.svg"
        "amc+", "amc plus" -> "amc.png"
        "mgm+", "mgm plus" -> "mgm.svg"
        "starz" -> "starz.svg"
        "britbox", "brit box" -> "britbox.svg"
        "crunchyroll" -> "crunchyroll.svg"
        "hallmark", "hallmark+", "hallmark plus" -> "hallmark.svg"
        "angel", "angel studios" -> "angel.svg"
        else -> null
    }

/**
 * `StreamingProviderWordmark`: the service's bundled wordmark, fitted, tinted like its Home row (its own colour for
 * some, white for the rest, untouched for Peacock). Hidden for a service without one.
 *
 * Decoded bitmaps are cached in memory by asset filename so revisiting a service renders synchronously on Frame 1
 * without re-parsing the SVG or dispatching an async Coil request.
 */
class StreamingWordmarkView(
    context: Context,
) : ImageView(context) {
    init {
        scaleType = ScaleType.FIT_CENTER
    }

    /** The wordmark file and tint last loaded */
    private var bound: Pair<String, Int>? = null
    private var loadDisposable: Disposable? = null

    override fun onDetachedFromWindow() {
        loadDisposable?.dispose()
        loadDisposable = null
        super.onDetachedFromWindow()
    }

    fun bind(
        name: String?,
        fallbackAccent: Int,
    ) {
        val wordmark = providerWordmark(name)
        if (wordmark == null) {
            loadDisposable?.dispose()
            loadDisposable = null
            bound = null
            setImageDrawable(null)
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        val providerColor = streamingProviderAccent(name) ?: fallbackAccent
        // The same service again (its count arrived, a type button): already loaded and tinted
        if (bound == wordmark to providerColor) return
        bound = wordmark to providerColor
        colorFilter =
            when (wordmark) {
                "peacock.svg" -> {
                    null
                }

                "netflix.svg", "hulu.svg", "prime_video.svg", "amc.png", "mgm.svg",
                "britbox.svg", "crunchyroll.svg", "hallmark.svg",
                -> {
                    PorterDuffColorFilter(providerColor, PorterDuff.Mode.SRC_IN)
                }

                else -> {
                    PorterDuffColorFilter(0xFFFFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
                }
            }
        loadDisposable?.dispose()
        loadDisposable = null
        wordmarkCache[wordmark]?.let { cached ->
            setImageBitmap(cached)
            return
        }
        val request =
            ImageRequest
                .Builder(context)
                .data("file:///android_asset/provider-wordmarks/$wordmark")
                .size(context.dp(420), context.dp(110))
                .apply {
                    if (wordmark.endsWith(".svg")) decoderFactory(SVG_DECODER_FACTORY)
                }.target(
                    onSuccess = { image ->
                        val drawable = image.asDrawable(resources)
                        val bitmap =
                            (drawable as? BitmapDrawable)?.bitmap
                                ?: if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
                                    runCatching { drawable.toBitmap(config = Bitmap.Config.ARGB_8888) }.getOrNull()
                                } else {
                                    null
                                }
                        if (bitmap != null) {
                            wordmarkCache.putIfAbsent(wordmark, bitmap)
                            if (bound?.first == wordmark) setImageBitmap(bitmap)
                        } else if (bound?.first == wordmark) {
                            setImageDrawable(drawable)
                        }
                    },
                ).build()
        loadDisposable = context.imageLoader.enqueue(request)
    }

    companion object {
        private val SVG_DECODER_FACTORY = SvgDecoder.Factory()
        private val wordmarkCache = ConcurrentHashMap<String, Bitmap>()
    }
}

/**
 * `CollectionDetailsHeader`: the title or logo (75 % wide; 46 % beside a streaming service's wordmark on the WeaselTV
 * theme, which sits at the end, half the width, 110dp tall, 96dp in), then the quick details (no age rating for
 * streaming collections), genres, tagline and overview (3 lines; 2 for streaming collections, without "in WeaselPlex").
 */
class CollectionHeaderView(
    context: Context,
) : FrameLayout(context) {
    private val neon = AppTheme.isNeon
    private val wordmark = StreamingWordmarkView(context)
    private val wordmarkBox = FractionColumn(context, .5f)
    private val column = FractionColumn(context, 1f, 4f)
    private val titleColumn = FractionColumn(context, .75f)
    private val title = TitleOrLogoView(context)
    private val info = FractionColumn(context, .60f, 4f)
    private val quickDetails = QuickDetailsView(context)
    private val genres = GenreTextView(context)
    private val tagline = taglineView(context)
    private val overview = OverviewTextView(context)

    init {
        clipChildren = false
        wordmarkBox.addView(wordmark, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(110)))
        addView(
            wordmarkBox,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END),
        )
        titleColumn.addPadded(title)
        column.addView(
            titleColumn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        info.addPadded(quickDetails)
        info.addPadded(genres)
        info.addPadded(tagline)
        info.addView(overview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(info, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    var compact: Boolean = false
        set(value) {
            field = value
            title.compactHeader = value
            overview.compact = value
            genres.compact = value
        }

    /** What each part was last bound with: a part whose content is unchanged isn't set (and laid out) again */
    private var boundLayout: Boolean? = null
    private var boundTitle: List<Any?>? = null
    private var boundQuick: List<Any?>? = null
    private var boundGenres: List<String>? = null
    private var boundTagline: List<Any?>? = null
    private var boundOverview: List<Any?>? = null

    fun bind(
        collection: BaseItem,
        streaming: Boolean,
        logoImageUrl: String?,
        preferences: UserPreferences,
        accent: Int,
        overviewOnClick: () -> Unit,
    ) {
        val dto = collection.data
        val showWordmark = streaming && neon
        var changed = false
        if (showWordmark) {
            wordmarkBox.visibility = View.VISIBLE
            wordmark.bind(collection.name, accent)
        } else {
            wordmarkBox.visibility = View.GONE
        }
        if (boundLayout != showWordmark) {
            boundLayout = showWordmark
            changed = true
            // 96dp from the end (the box is half the width, its content inset)
            if (showWordmark) wordmarkBox.setPaddingRelative(0, 0, context.dp(96), 0)
            titleColumn.fraction = if (showWordmark) .46f else .75f
            info.fraction = if (showWordmark) .46f else .60f
        }
        val showLogos = preferences.appPreferences.interfacePreferences.showLogos
        listOf(collection.name, logoImageUrl, showLogos).let {
            if (it != boundTitle) {
                boundTitle = it
                changed = true
                title.bind(collection.name, logoImageUrl, showLogos)
            }
        }
        // The member count arrives after the rest of the header: only this line changes then
        val quick = if (streaming) collection.ui.quickDetailsText.copy(officialRating = null) else collection.ui.quickDetailsText
        val toggles = enabledDisplayToggles(preferences.appPreferences)
        listOf(quick, collection.timeRemainingOrRuntime, toggles).let {
            if (it != boundQuick) {
                boundQuick = it
                changed = true
                quickDetails.bind(quick, collection.timeRemainingOrRuntime, enabledToggles = toggles)
            }
        }
        val genreList = dto.genres.orEmpty()
        if (genreList != boundGenres) {
            boundGenres = genreList
            changed = true
            genres.visibility = if (genreList.isNotEmpty()) View.VISIBLE else View.GONE
            genres.setGenres(genreList)
        }
        val taglineText = dto.taglines?.firstOrNull()
        listOf(taglineText).let {
            if (it != boundTagline) {
                boundTagline = it
                changed = true
                tagline.visibility = if (taglineText != null) View.VISIBLE else View.GONE
                tagline.text = taglineText
            }
        }
        val text = dto.overview
        val shownText = if (streaming) text?.replace(" in WeaselPlex", "", ignoreCase = true) else text
        val lines = if (streaming) 2 else 3
        listOf(shownText, lines).let {
            if (it != boundOverview) {
                boundOverview = it
                changed = true
                overview.visibility = if (text != null) View.VISIBLE else View.GONE
                overview.maxLines = lines
                overview.setText(shownText)
            }
        }
        overview.onClick = overviewOnClick
        if (changed) requestLayout()
    }
}

/**
 * `TypeFilterButton` (ALL / MOVIES / SHOWS): an outline in the type's colour (rest and focus), its label always in that
 * colour, uppercase, 12dp side padding, 40dp tall.
 */
internal fun typeFilterButton(
    context: Context,
    option: TypeFilterOption,
    onClick: () -> Unit,
): AppButton =
    AppButton(context).apply {
        val accent = typeAccent(option.accentKind)
        setSurfaceStyle { scope ->
            val base = ControlStyles.button(scope.copy(accent = accent))
            if (AppTheme.isNeon) base.copy(border = ControlStyles.surfaceBorder(accent, 1f, accent)) else base
        }
        setContentPaddingDp(12f, 0f, 12f, 0f)
        contentHeightDp = MIN_BUTTON_DP
        setLabel(context.getString(option.title), allCaps = true)
        onContentColor = { labelView.setTextColor(accent) }
        setOnClickListener { onClick() }
    }

/**
 * `QuickListButton` (Popular / Trending / Top 10 / New on a streaming collection): the collection's accent; filled
 * (`chipOn`) and outlined 2dp in the accent while its list shows, else a 1dp `line2` outline; white label, the accent
 * when focused; a 14dp spinner before the label while its list loads.
 */
internal class QuickListButtonHolder(
    context: Context,
    private val quickList: StreamingQuickList,
    onClick: () -> Unit,
) {
    private val spinner = CircularProgressView(context)
    private var selected = false
    private var styled = false

    val button: AppButton =
        AppButton(context).apply {
            setContentPaddingDp(12f, 0f, 12f, 0f)
            contentHeightDp = MIN_BUTTON_DP
            setLabel(context.getString(quickList.title), allCaps = true)
            addView(spinner, 0, LinearLayout.LayoutParams(context.dp(14), context.dp(14)).apply { marginEnd = context.dp(6) })
            spinner.visibility = View.GONE
            setOnClickListener { onClick() }
        }

    /** [restyle]: the accent the buttons take changed, so the look is built again even when [selected] is unchanged */
    fun bind(
        selected: Boolean,
        loading: Boolean,
        restyle: Boolean = false,
    ) {
        spinner.visibility = if (loading) View.VISIBLE else View.GONE
        // Rebuilding the look on every page update (a type button, a list arriving) redrew each of these buttons
        if (styled && !restyle && selected == this.selected) return
        styled = true
        this.selected = selected
        button.setSurfaceStyle { scope ->
            val accent = scope.accentOrDefault
            val chipOn = NeonColors.chipOn(accent)
            val restColor = if (selected) accent else scope.outlineRest ?: NeonColors.LINE2
            ControlSurfaceStyle(
                container = ControlColors(rest = if (selected) chipOn else 0, focused = chipOn, pressed = chipOn),
                content = ControlColors(rest = NeonColors.TEXT, focused = accent, pressed = accent),
                border =
                    if (AppTheme.isNeon) {
                        ControlStyles.surfaceBorder(accent, if (selected) 2f else 1f, restColor)
                    } else {
                        com.github.damontecres.wholphin.leanback.theme.ControlBorders.NONE
                    },
                glow = ControlStyles.surfaceGlow(accent),
                scale = com.github.damontecres.wholphin.leanback.theme.ControlScales.BUTTON,
                cornerDp = if (AppTheme.isNeon) 0f else ControlSurfaceStyle.CORNER_PILL,
            )
        }
    }
}

/**
 * `CollectionButtons`: ALL / MOVIES / SHOWS on the first row (8dp above, 16dp below); on the second (16dp from the end,
 * 8dp below) the collection's actions on the left (Watchlist, Delete, View options, More; the quick lists on a
 * streaming collection) and Random, sort and filter as expanding icons on the right. Streaming collections use the
 * service's colour for focus. Reported as the detail action bar.
 *
 * Focus starts on ALL and returns to the last focused button when the buttons come back.
 */
internal class CollectionButtonsView(
    private val fragment: androidx.fragment.app.Fragment,
    context: Context,
    private val actions: Actions,
) : RestoringFocusColumn(context) {
    class Actions(
        val onFilterChange: (GetItemsFilter) -> Unit,
        val onSortChange: (SortAndDirection) -> Unit,
        val onClickRandom: () -> Unit,
        val onQuickListChange: (StreamingQuickList) -> Unit,
        val getPossibleFilterValues: suspend (
            com.github.damontecres.wholphin.data.filter.ItemFilterBy<*>,
        ) -> List<com.github.damontecres.wholphin.data.filter.FilterValueOption>,
        val onClickViewOptions: () -> Unit,
        val favoriteOnClick: () -> Unit,
        val onConfirmDelete: () -> Unit,
        val moreOnClick: () -> Unit,
    )

    private var state: CollectionState? = null
    private val typeRow = buttonRow(context)
    private val actionRow = buttonRow(context)
    private val leftGroup = buttonRow(context)
    private val rightGroup = buttonRow(context)
    private val typeButtons =
        StreamingTypeFilters.map { option ->
            option to
                typeFilterButton(context, option) {
                    state?.let { actions.onFilterChange(it.itemFilter.copy(includeItemTypes = option.types)) }
                }
        }
    private var quickLists: List<QuickListButtonHolder>? = null
    private var favoriteButton: ExpandableButton? = null
    private var deleteButton: ExpandableButton? = null
    private var viewOptionsButton: ExpandableButton? = null
    private var moreButton: ExpandableButton? = null
    private val randomButton =
        DetailButtons.fa(context, R.string.sort_by_random, R.string.fa_dice, collapsed = true) {
            actions.onClickRandom()
        }
    private val sortButton = SortButton(context, MovieSortOptions, collapsed = true) { actions.onSortChange(it) }
    private val filterButton =
        FilterButton(
            fragment,
            context,
            DefaultFilterOptions,
            actions.getPossibleFilterValues,
            allCaps = true,
        ) { actions.onFilterChange(it) }

    init {
        typeButtons.forEach { (_, b) -> typeRow.addView(b) }
        typeRow.setPadding(0, context.dp(8), 0, context.dp(16))
        addView(typeRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        listOf(randomButton, sortButton.button, filterButton.button).forEach(rightGroup::addView)
        actionRow.addView(leftGroup, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        actionRow.addView(rightGroup, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        actionRow.setPaddingRelative(0, 0, context.dp(16), context.dp(8))
        addView(actionRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        firstFocus = typeButtons.first().second
        reportDetailActionHeight()
    }

    private fun ensureQuickLists(): List<QuickListButtonHolder> =
        quickLists ?: StreamingQuickList.entries
            .map { q -> QuickListButtonHolder(context, q) { actions.onQuickListChange(q) } }
            .also { holders ->
                quickLists = holders
                holders.forEachIndexed { i, holder -> leftGroup.addView(holder.button, i) }
            }

    private fun ensureLocalButtons() {
        if (favoriteButton != null) return
        val fav =
            DetailButtons.fa(context, R.string.add_favorite, R.string.fa_heart, allCaps = true) {
                actions.favoriteOnClick()
            }
        val del =
            DetailButtons.delete(context, title = {
                state?.collection?.title ?: ""
            }, allCaps = true) { actions.onConfirmDelete() }
        val viewOpts =
            DetailButtons.fa(context, R.string.view_options, R.string.fa_sliders, allCaps = true) {
                actions.onClickViewOptions()
            }
        val more =
            DetailButtons.fa(
                context,
                R.string.more,
                R.string.fa_ellipsis_vertical,
                allCaps = true,
            ) { actions.moreOnClick() }
        favoriteButton = fav
        deleteButton = del
        viewOptionsButton = viewOpts
        moreButton = more
        listOf(fav, del, viewOpts, more).forEach(leftGroup::addView)
    }

    private fun buttonRow(context: Context): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            showDividers = SHOW_DIVIDER_MIDDLE
            dividerDrawable = SpaceDrawable(context.dp(16))
        }

    /** What the buttons were last bound with: an unchanged one isn't set (and laid out) again */
    private var boundAccent: Int? = null
    private var quickListsStyledAccent: Int? = null
    private var boundFavorite: Boolean? = null
    private var boundSort: SortAndDirection? = null
    private var boundFilter: GetItemsFilter? = null

    fun bind(
        state: CollectionState,
        canDelete: Boolean,
        sectionAccent: Int,
    ) {
        this.state = state
        // Streaming collections use the service's colour for focus borders and glow
        val serviceColor = if (state.isStreaming) streamingProviderAccent(state.collection?.name) else null
        val accent = serviceColor ?: sectionAccent
        val restyle = accent != boundAccent
        if (restyle) {
            boundAccent = accent
            provideNeonAccent(accent)
        }
        val showQuickLists = state.isStreaming && state.justWatch != null
        if (showQuickLists) {
            val holders = ensureQuickLists()
            val restyleQuick = restyle || quickListsStyledAccent != accent
            quickListsStyledAccent = accent
            holders.forEachIndexed { index, holder ->
                holder.button.visibility = View.VISIBLE
                val list = StreamingQuickList.entries[index]
                holder.bind(selected = state.quickList == list, loading = state.quickListLoading == list, restyle = restyleQuick)
            }
        } else {
            quickLists?.forEach { it.button.visibility = View.GONE }
        }
        val local = !state.isStreaming
        if (local) {
            ensureLocalButtons()
            val fav = favoriteButton!!
            val del = deleteButton!!
            val viewOpts = viewOptionsButton!!
            val more = moreButton!!
            val favorite = state.collection?.favorite == true
            if (favorite != boundFavorite) {
                boundFavorite = favorite
                DetailButtons.updateFa(
                    fav,
                    context.getString(if (favorite) R.string.remove_favorite else R.string.add_favorite),
                    R.string.fa_heart,
                    if (favorite) FAVORITE_RED else null,
                )
            }
            fav.visibility = View.VISIBLE
            if (!canDelete && del.hasFocus()) fav.requestFocus()
            del.visibility = if (canDelete) View.VISIBLE else View.GONE
            viewOpts.visibility = View.VISIBLE
            more.visibility = View.VISIBLE
        } else {
            favoriteButton?.visibility = View.GONE
            deleteButton?.visibility = View.GONE
            viewOptionsButton?.visibility = View.GONE
            moreButton?.visibility = View.GONE
        }
        if (state.sortAndDirection != boundSort) {
            boundSort = state.sortAndDirection
            sortButton.bind(state.sortAndDirection)
        }
        // A type button changes the filter too: the filter menu must start from it
        if (state.itemFilter != boundFilter) {
            boundFilter = state.itemFilter
            filterButton.bind(state.itemFilter)
        }
    }
}

/**
 * A vertical group of buttons that remembers its last focused button (Compose `focusGroup().focusRestorer(firstFocus)`):
 * entering it from outside lands there, else on [firstFocus]. Inside, the D-pad moves between buttons as usual.
 */
internal open class RestoringFocusColumn(
    context: Context,
) : LinearLayout(context) {
    var firstFocus: View? = null
    private var lastFocused: View? = null

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
    }

    val restoreTarget: View?
        get() = lastFocused?.takeIf { it.isShown && it.isFocusable && isInside(it) } ?: firstFocus?.takeIf { it.isShown }

    /** Forget the last focused button (e.g. when a pop-retained page reopens cleanly from Home). */
    fun resetFocusMemory() {
        lastFocused = null
    }

    private fun isInside(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === this) return true
            v = v.parent as? View
        }
        return false
    }

    override fun requestChildFocus(
        child: View?,
        focused: View?,
    ) {
        super.requestChildFocus(child, focused)
        if (focused != null) lastFocused = focused
    }

    override fun addFocusables(
        views: ArrayList<View>,
        direction: Int,
        focusableMode: Int,
    ) {
        if (!hasFocus()) {
            val target = restoreTarget
            if (target != null) {
                views.add(target)
                return
            }
        }
        super.addFocusables(views, direction, focusableMode)
    }

    override fun onRequestFocusInDescendants(
        direction: Int,
        previouslyFocusedRect: android.graphics.Rect?,
    ): Boolean {
        restoreTarget?.let { if (it.requestFocus(direction, previouslyFocusedRect)) return true }
        return super.onRequestFocusInDescendants(direction, previouslyFocusedRect)
    }
}

/** Placeholder text view helper for collection pieces */
internal fun plainText(
    context: Context,
    role: TextRole,
): TextView =
    AppCompatTextView(context).apply {
        applyTextStyle(
            com.github.damontecres.wholphin.leanback.theme.ControlTextStyle
                .of(role),
        )
        setTextColor(AppTheme.palette.onSurface)
    }

/** The height of a header box on other themes (`HeaderUtils.height`, plus its paddings) */
internal fun ViewGroup.fixHeaderHeight(
    heightDp: Float?,
    topDp: Float,
    bottomDp: Float,
) {
    minimumHeight = 0
    if (heightDp != null) {
        layoutParams =
            (layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)).apply {
                height = context.dp(heightDp + topDp + bottomDp)
            }
    }
}
