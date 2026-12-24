package com.github.damontecres.wholphin.leanback.search

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppFonts
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.Christmas
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.RequestActivityPalette
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.theme.dpF
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.leanback.widget.control.ListLeading
import com.github.damontecres.wholphin.leanback.widget.dialog.MenuDialog
import com.github.damontecres.wholphin.leanback.widget.dialog.MenuItem
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.RequestStageKind
import com.github.damontecres.wholphin.ui.discover.ActivityProgress
import com.github.damontecres.wholphin.ui.discover.ActivityRow
import com.github.damontecres.wholphin.ui.discover.ActivitySection
import com.github.damontecres.wholphin.ui.discover.RequestsQueueUiState
import com.github.damontecres.wholphin.ui.discover.SeerrRequestsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs

// Sizes for the 1080p reference frame (owner mockups 2026-11-03; mockup px / 2). The table spans the content width,
// and its five columns share it in these proportions. The action column took .25 from the title so the "Watch now"
// button fits (owner, 2026-11-20: it showed only "Watch").
private const val TITLE_WEIGHT = 4.45f
private const val TYPE_WEIGHT = .85f
private const val STATUS_WEIGHT = 1.95f
private const val PROGRESS_WEIGHT = 1.45f
private const val ACTION_WEIGHT = 1.6f
private const val TOTAL_WEIGHT = TITLE_WEIGHT + TYPE_WEIGHT + STATUS_WEIGHT + PROGRESS_WEIGHT + ACTION_WEIGHT
private const val POSTER_WIDTH_DP = 28f
private const val POSTER_HEIGHT_DP = 42f
private const val POSTER_GAP_DP = 11f
private const val ROW_HEIGHT_DP = 49f
private const val ROW_GAP_DP = 6f
private const val ROW_VERTICAL_INSET_DP = 3.5f
private const val ROW_START_INSET_DP = 10f
private const val ROW_END_INSET_DP = 8f
private const val BAR_WIDTH_DP = 75f
private const val BAR_HEIGHT_DP = 6f
private const val FADE_HEIGHT_DP = 40f

/**
 * Space kept above a focused row: the 6dp row gap plus 2dp of the row above, so its focus border never meets the
 * list's top edge and the row above stays laid out for the next Up press.
 */
private const val FOCUS_TOP_CLEARANCE_DP = ROW_GAP_DP + 2f

/** The section colours */
private fun ActivitySection.color(): Int =
    when (this) {
        ActivitySection.ACTIVE -> RequestActivityPalette.ACTIVE
        ActivitySection.WAITING -> RequestActivityPalette.WAITING
        ActivitySection.READY -> RequestActivityPalette.READY
    }

private fun requestPosterKey(
    scope: String?,
    url: String,
    width: Int,
    height: Int,
) = "request-poster|$scope|${width}x$height|$url"

private fun requestPoster(
    context: Context,
    scope: String?,
    url: String,
    width: Int,
    height: Int,
): ImageRequest.Builder {
    val key = requestPosterKey(scope, url, width, height)
    return ImageRequest
        .Builder(context)
        .data(url)
        .size(width, height)
        .memoryCacheKey(key)
        .placeholderMemoryCacheKey(key)
        .crossfade(false)
}

/** Style a text view with the Activity fonts (Exo 2 body / Audiowide display) */
private fun TextView.activityStyle(
    sizeSp: Float,
    color: Int,
    display: Boolean = false,
    weight: Int = 400,
    trackingEm: Float = 0f,
    lineHeightSp: Float? = null,
) {
    typeface = if (display) AppFonts.display(context) else AppFonts.body(context, weight)
    if (weight >= 700 && typeface?.isBold == false && !display) setTypeface(typeface, Typeface.BOLD)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    letterSpacing = trackingEm
    includeFontPadding = false
    setTextColor(color)
    lineHeightSp?.let {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, it, resources.displayMetrics)
        val fontHeight = paint.getFontMetricsInt(null)
        setLineSpacing(px - fontHeight, 1f)
    }
}

/**
 * The Requests ACTIVITY queue (`SeerrRequestsPage`, no-Compose UI): the last action's or the service's error,
 * "Requests are reconnecting…" while offline, then the table (Active, Waiting, Ready to watch), the empty state, or the
 * loading / failure line.
 *
 * Table behaviour kept from the old page: the whole row is the focus stop (OK opens the title or its Requests page,
 * holding OK on an Active or Waiting row offers Cancel request); UP / DOWN move one row at a time, scrolling the next
 * row in first when needed, and UP leaves the table only from its first row; the list scrolls only as far as needed,
 * keeping 8dp above the focused row and keeping it above the 40dp fade at the bottom; arriving with a request id
 * focuses that request's row once; otherwise the queue starts at the top whenever its rows change while focus is
 * elsewhere; after a cancel, focus moves to the row that takes the cancelled one's place.
 */
internal class RequestsQueueView(
    context: Context,
    private val viewModel: SeerrRequestsViewModel,
    private val focusRequestId: Int?,
    /** May the queue take focus now (the page is the top page) */
    private val canTakeFocus: () -> Boolean,
) : LinearLayout(context) {
    private val errorText = TextView(context)
    private val reconnectingText = TextView(context)
    private val statusText = TextView(context)
    private val table = LinearLayout(context)
    private var emptyView: EmptyStateView? = null
    private val list = QueueList(context)
    private val adapter = QueueAdapter()
    private val posterWidth = context.dp(POSTER_WIDTH_DP)
    private val posterHeight = context.dp(POSTER_HEIGHT_DP)

    private var uiState = RequestsQueueUiState()
    private var rows: List<ActivityRow> = emptyList()
    private var scope: String? = null
    private var focusHandled = focusRequestId == null
    private var cancelled: Pair<Int, Int>? = null
    private var menu: MenuDialog? = null
    private var warmJob: Job? = null
    private var warmKey: Any? = null
    private var visibleQueue = false
    private var entryMarked = false

    fun setQueueVisible(visible: Boolean) {
        if (visibleQueue == visible) return
        visibleQueue = visible
        if (visible) {
            render()
        } else {
            warmJob?.cancel()
            warmKey = null
            entryMarked = false
        }
    }

    /** The page was left for the menu: show the queue from its top next time */
    fun startOver() = list.scrollToPosition(0)

    private var owner: LifecycleOwner? = null

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        errorText.activityStyle(11f, AppTheme.palette.error)
        reconnectingText.activityStyle(11f, RequestActivityPalette.MUTED)
        reconnectingText.text = "Requests are reconnecting. Your last update is kept here."
        statusText.activityStyle(13f, RequestActivityPalette.MUTED)
        addView(errorText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(reconnectingText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) })

        table.orientation = VERTICAL
        table.clipChildren = false
        table.addView(
            ColumnHeadings(context),
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(18)
                bottomMargin = context.dp(4)
            },
        )
        list.adapter = adapter
        table.addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(table, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(statusText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(24) })
        render()
    }

    private fun ensureEmptyView(): EmptyStateView =
        emptyView ?: EmptyStateView(context).also { view ->
            emptyView = view
            val statusIndex = indexOfChild(statusText)
            addView(view, statusIndex.coerceAtLeast(0), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }

    /** Start following the repository with [owner]'s lifecycle (the fragment's view) */
    fun attach(owner: LifecycleOwner) {
        this.owner = owner
    }

    fun setQueueState(state: RequestsQueueUiState) {
        uiState = state
        render()
    }

    private fun render() {
        if (!visibleQueue) return
        val state = uiState
        val ordered = state.rows
        val oldOrder = rows.map { it.row.request.id }
        val scopeChanged = scope != state.scope
        if (scopeChanged) {
            scope = state.scope
            cancelled = null
            menu?.dismiss()
            menu = null
            focusHandled = focusRequestId == null
        }
        rows = ordered
        val message = state.error
        if (errorText.text != message) errorText.text = message
        val errorVis = if (message != null) VISIBLE else GONE
        if (errorText.visibility != errorVis) errorText.visibility = errorVis
        val reconnectingVis = if (!state.connected) VISIBLE else GONE
        if (reconnectingText.visibility != reconnectingVis) reconnectingText.visibility = reconnectingVis
        when {
            ordered.isNotEmpty() -> {
                if (table.visibility != VISIBLE) table.visibility = VISIBLE
                emptyView?.let { if (it.visibility != GONE) it.visibility = GONE }
                if (statusText.visibility != GONE) statusText.visibility = GONE
            }

            state.hasSyncedOnce && state.syncComplete && state.error == null && state.connected -> {
                if (table.visibility != GONE) table.visibility = GONE
                val empty = ensureEmptyView()
                if (empty.visibility != VISIBLE) empty.visibility = VISIBLE
                if (statusText.visibility != GONE) statusText.visibility = GONE
            }

            else -> {
                if (table.visibility != GONE) table.visibility = GONE
                emptyView?.let { if (it.visibility != GONE) it.visibility = GONE }
                if (statusText.visibility != VISIBLE) statusText.visibility = VISIBLE
                val statusLabel =
                    if (!state.hasSyncedOnce && state.error == null) {
                        "Loading your requests…"
                    } else {
                        "Your requests couldn't be loaded right now."
                    }
                if (statusText.text != statusLabel) statusText.text = statusLabel
            }
        }
        adapter.submit(ordered)
        if (!entryMarked && (ordered.isNotEmpty() || emptyView?.visibility == VISIBLE)) {
            val trip = NavTiming.current()
            doOnPreDraw {
                if (!entryMarked && isShown && (table.isShown || emptyView?.isShown == true)) {
                    entryMarked = true
                    NavTiming.mark("requests entry", trip, once = true)
                }
            }
        }
        val order = ordered.map { it.row.request.id }
        if (order != oldOrder || scopeChanged) onOrderChanged(order)
        warmRows()
    }

    /** The old `LaunchedEffect(order, focusRequestId, scope)` */
    private fun onOrderChanged(order: List<Int>) {
        cancelled?.let { (id, index) ->
            if (id !in order) {
                cancelled = null
                val next = order.getOrNull(index.coerceAtMost(order.lastIndex))
                if (next != null) focusPosition(order.indexOf(next))
                return
            }
        }
        if (!focusHandled) {
            val index = order.indexOf(focusRequestId)
            if (index >= 0 && canTakeFocus()) {
                (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
                focusHandled = true
                focusPosition(index)
                return
            }
        }
        // Otherwise the queue starts at the top: on opening the page, on coming back to it, and whenever rows change
        // section while focus is elsewhere
        if (!list.hasFocus()) list.scrollToPosition(0)
    }

    /**
     * The page became the top page: focus the request it was opened for, if that row is here and has not been focused
     * yet. Returns whether it will take focus.
     */
    fun focusPendingRequest(): Boolean {
        if (focusHandled || table.visibility != VISIBLE) return false
        val index = rows.indexOfFirst { it.row.request.id == focusRequestId }
        if (index < 0) return false
        focusHandled = true
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
        focusPosition(index)
        return true
    }

    /** Focus the row at [index] once it is laid out */
    private fun focusPosition(index: Int) {
        if (!canTakeFocus()) return
        list.post {
            val view = list.layoutManager?.findViewByPosition(index)
            (view as? QueueItemView)?.row?.requestFocus()
        }
    }

    /** Warm only the viewport neighbours and the leading rows, never all history (metadata and posters) */
    private fun warmRows() {
        if (!visibleQueue) return
        val lifecycleOwner = owner ?: return
        val lm = list.layoutManager as LinearLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        val wanted = rows.take(2).mapTo(linkedSetOf()) { it.row.request.id }
        if (first >= 0 && last >= first) {
            for (index in first..last) {
                for (nearby in (index - 1).coerceAtLeast(0)..(index + 1).coerceAtMost(rows.lastIndex)) {
                    wanted.add(rows[nearby].row.request.id)
                }
            }
        }
        val warm = rows.filter { it.row.request.id in wanted }.take(8)
        val key = scope to warm.map { it.row.request.id to it.row.item?.posterUrl }
        if (key == warmKey) return
        warmKey = key
        warmJob?.cancel()
        warmJob =
            lifecycleOwner.lifecycleScope.launch {
                warm.forEach { viewModel.requests.loadMetadata(it.row.request.id) }
                val limit = Semaphore(2)
                coroutineScope {
                    warm.mapNotNull { it.row.item?.posterUrl }.distinct().forEach { url ->
                        launch {
                            limit.withPermit {
                                try {
                                    context.imageLoader.execute(requestPoster(context, scope, url, posterWidth, posterHeight).build())
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (_: Exception) {
                                    // Prefetch is optional; it cannot take down the page
                                }
                            }
                        }
                    }
                }
            }
    }

    private fun onLongPress(
        entry: ActivityRow,
        index: Int,
        opener: View,
    ) {
        menu?.dismiss()
        menu =
            MenuDialog.show(
                context,
                title = entry.row.title,
                entries =
                    listOf(
                        MenuItem(
                            headline = context.getString(R.string.cancel_request),
                            leading = ListLeading.Icon(R.drawable.lb_search_ic_close, withAlpha(0xFFFF0000.toInt(), .8f)),
                            onClick = {
                                cancelled = entry.row.request.id to index
                                viewModel.cancel(entry.row.request.id)
                            },
                        ),
                    ),
                onDismissRequest = { menu = null },
                opener = opener,
            )
    }

    /** UP / DOWN one row at a time (the old `RowNavigator`) */
    private fun onRowKey(
        index: Int,
        event: KeyEvent,
    ): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || index < 0) return false
        val delta =
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> -1
                KeyEvent.KEYCODE_DPAD_DOWN -> 1
                else -> return false
            }
        val next = index + delta
        // Up from the first row goes on to the search bar; nothing else leaves the queue
        if (next !in rows.indices) return delta > 0
        val lm = list.layoutManager as LinearLayoutManager
        val step = context.dp(ROW_HEIGHT_DP + ROW_GAP_DP)
        repeat(12) {
            val view = lm.findViewByPosition(next) as? QueueItemView
            if (view != null && view.row.requestFocus()) return true
            // The next row is not laid out yet: scroll it in (RecyclerView lays out new rows at once)
            list.scrollBy(0, delta * step)
        }
        return true
    }

    // ---- views ----

    /** The table's list: plain RecyclerView, scrolling only as far as needed (see [FocusClearanceLayoutManager]) */
    private inner class QueueList(
        context: Context,
    ) : RecyclerView(context) {
        init {
            layoutManager = FocusClearanceLayoutManager(context)
            itemAnimator = null
            clipToPadding = false
            clipChildren = false
            setPadding(0, 0, 0, context.dp(8))
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(context.dp(FADE_HEIGHT_DP))
            overScrollMode = OVER_SCROLL_NEVER
            descendantFocusability = FOCUS_AFTER_DESCENDANTS
            addOnScrollListener(
                object : OnScrollListener() {
                    override fun onScrollStateChanged(
                        recyclerView: RecyclerView,
                        newState: Int,
                    ) {
                        if (newState == SCROLL_STATE_IDLE) warmRows()
                    }
                },
            )
        }

        // Soft fade where the list continues below the screen edge, none at the top
        override fun getTopFadingEdgeStrength(): Float = 0f

        override fun getBottomFadingEdgeStrength(): Float = if (canScrollVertically(1)) 1f else 0f
    }

    /**
     * Scroll only as far as needed, but keep 8dp clear above the focused row and keep it above the bottom fade. On the
     * WeaselTV theme a section's first row brings its heading into view with it (the whole list item).
     */
    private inner class FocusClearanceLayoutManager(
        context: Context,
    ) : LinearLayoutManager(context, VERTICAL, false) {
        override fun requestChildRectangleOnScreen(
            parent: RecyclerView,
            child: View,
            rect: Rect,
            immediate: Boolean,
            focusedChildVisible: Boolean,
        ): Boolean {
            val topPx = context.dpF(FOCUS_TOP_CLEARANCE_DP)
            val bottomPx = context.dpF(FADE_HEIGHT_DP)
            val offset: Float
            val size: Float
            if (AppTheme.isNeon) {
                offset = child.top.toFloat()
                size = child.height.toFloat()
            } else {
                offset = (child.top + rect.top).toFloat()
                size = rect.height().toFloat()
            }
            val container = parent.height.toFloat()
            val viewport = (container - bottomPx).coerceAtLeast(size)
            val top = topPx.coerceAtMost((viewport - size).coerceAtLeast(0f))
            val distance = keepVisible(offset - top, size + top, viewport).toInt()
            if (distance == 0) return false
            if (immediate) parent.scrollBy(0, distance) else parent.smoothScrollBy(0, distance)
            return true
        }

        private fun keepVisible(
            offset: Float,
            size: Float,
            containerSize: Float,
        ): Float {
            val end = offset + size
            val distance =
                when {
                    offset < 0f && end > containerSize -> 0f
                    offset < 0f -> offset
                    end > containerSize -> end - containerSize
                    else -> 0f
                }
            return if (abs(distance) <= 1f) 0f else distance
        }
    }

    /** Visible display fields of one row; used to diff updates without reacting to raw MediaRequest churn. */
    private data class RowVisualKey(
        val requestId: Int,
        val section: ActivitySection,
        val titleUpper: String,
        val yearText: String,
        val isTv: Boolean,
        val status: String,
        val detail: String?,
        val progress: ActivityProgress,
        val watchable: Boolean,
        val posterUrl: String?,
        val cancellable: Boolean,
    )

    private fun visualKeyFor(entry: ActivityRow): RowVisualKey {
        val row = entry.row
        val isTv = row.request.type == "tv"
        val year =
            row.item
                ?.releaseDate
                ?.year
                ?.toString()
        val yearText =
            when {
                year != null && row.request.is4k == true -> "$year · 4K"
                year != null -> year
                row.request.is4k == true -> "4K"
                else -> ""
            }
        return RowVisualKey(
            requestId = row.request.id,
            section = entry.section,
            titleUpper = row.title.uppercase(),
            yearText = yearText,
            isTv = isTv,
            status = entry.status,
            detail = entry.detail,
            progress = entry.progress,
            watchable = entry.watchable,
            posterUrl = row.item?.posterUrl,
            cancellable = entry.section != ActivitySection.READY && viewModel.requests.canCancel(row),
        )
    }

    private class Holder(
        val item: QueueItemView,
    ) : RecyclerView.ViewHolder(item)

    private inner class QueueAdapter : RecyclerView.Adapter<Holder>() {
        private var items: List<ActivityRow> = emptyList()
        private var keys: List<RowVisualKey> = emptyList()
        private var sectionCounts: Map<ActivitySection, Int> = emptyMap()

        init {
            setHasStableIds(true)
        }

        fun submit(newItems: List<ActivityRow>) {
            val oldItems = items
            val oldKeys = keys
            val oldCounts = sectionCounts
            val newCounts = HashMap<ActivitySection, Int>(4)
            for (item in newItems) {
                newCounts[item.section] = (newCounts[item.section] ?: 0) + 1
            }
            val newKeys = newItems.map(::visualKeyFor)
            items = newItems
            keys = newKeys
            sectionCounts = newCounts
            if (oldItems.size == newItems.size && oldItems.indices.all { oldItems[it].row.request.id == newItems[it].row.request.id }) {
                for (i in newItems.indices) {
                    val oldSection = oldItems[i].section
                    val newSection = newItems[i].section
                    val isNewHeading = i == 0 || newItems[i - 1].section != newSection
                    val wasOldHeading = i == 0 || oldItems[i - 1].section != oldSection
                    val headingChanged =
                        isNewHeading != wasOldHeading ||
                            (isNewHeading && (oldSection != newSection || oldCounts[newSection] != newCounts[newSection]))
                    if (oldKeys[i] != newKeys[i] || headingChanged) {
                        notifyItemChanged(i)
                    }
                }
            } else {
                notifyDataSetChanged()
            }
        }

        override fun getItemCount(): Int = items.size

        override fun getItemId(position: Int): Long =
            items[position]
                .row.request.id
                .toLong()

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): Holder =
            Holder(
                QueueItemView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                },
            )

        override fun onBindViewHolder(
            holder: Holder,
            position: Int,
        ) {
            val entry = items[position]
            val key = keys[position]
            val heading = position == 0 || items[position - 1].section != entry.section
            holder.item.bind(
                entry = entry,
                visual = key,
                heading = if (heading) entry.section else null,
                count = sectionCounts[entry.section] ?: 0,
                first = position == 0,
                last = position == items.lastIndex,
            )
            if (entry.row.item == null || entry.row.stage.kind == RequestStageKind.UNRELEASED) {
                viewModel.requests.loadMetadata(entry.row.request.id)
            }
            holder.item.row.setOnClickListener { viewModel.open(entry.row.request.id, uiState.scope) }
            holder.item.row.setOnKeyListener { _, _, event -> onRowKey(holder.bindingAdapterPosition, event) }
            if (key.cancellable) {
                holder.item.row.setOnLongClickListener { v ->
                    onLongPress(entry, holder.bindingAdapterPosition, v)
                    true
                }
            } else {
                holder.item.row.setOnLongClickListener(null)
                holder.item.row.isLongClickable = false
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.item.recycle()
        }
    }

    /** One list item: the section heading when it starts a section, then the row; rows 6dp apart */
    private inner class QueueItemView(
        context: Context,
    ) : LinearLayout(context) {
        private val heading = SectionHeadingView(context)
        val row = ActivityRowView(context)
        private val rowGapPx = context.dp(ROW_GAP_DP)
        private var lastBottomPadding = -1

        init {
            orientation = VERTICAL
            clipChildren = false
            addView(heading, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        fun bind(
            entry: ActivityRow,
            visual: RowVisualKey,
            heading: ActivitySection?,
            count: Int,
            first: Boolean,
            last: Boolean,
        ) {
            if (heading != null) {
                if (this.heading.visibility != VISIBLE) this.heading.visibility = VISIBLE
                this.heading.bind(heading, count, first)
            } else {
                if (this.heading.visibility != GONE) this.heading.visibility = GONE
            }
            val bottom = if (last) 0 else rowGapPx
            if (bottom != lastBottomPadding) {
                lastBottomPadding = bottom
                setPadding(0, 0, 0, bottom)
            }
            row.bind(entry, visual, scope)
        }

        fun recycle() = row.recycle()
    }

    /**
     * One table row implemented as a flat single-pass custom [ViewGroup]: computes all 5 column widths once
     * in [onMeasure] (1x measure instead of nested weighted LinearLayouts) and uses a single-pass
     * `paint.measureText` fit check for the title instead of `TextViewCompat` auto-size.
     */
    private inner class ActivityRowView(
        context: Context,
    ) : ViewGroup(context) {
        private val background = RowBackground(context)
        private val poster = ImageView(context)
        private val title = TextView(context)
        private val year = TextView(context)
        private val type = TextView(context)
        private val status = TextView(context)
        private val detail = TextView(context)
        private val progress = ProgressCellView(context)
        private val pill = WatchNowPillView(context)

        private val minRowHeightPx = context.dp(ROW_HEIGHT_DP)
        private val posterGapPx = context.dp(POSTER_GAP_DP)
        private val cellEndGapPx = context.dp(8)
        private val pillHeightPx = context.dp(24)

        private var col1W = 0
        private var col2W = 0
        private var col3W = 0
        private var col4W = 0
        private var col5W = 0

        private var currentTitleSizeSp = 11f
        private var lastTitleMeasuredWidth = -1
        private var lastTitleText = ""

        private var entry: ActivityRow? = null
        private var boundVisual: RowVisualKey? = null
        private var boundScope: String? = null
        private var posterKey: String? = null

        init {
            isFocusable = true
            isClickable = true
            isSoundEffectsEnabled = false
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            setBackground(background)
            minimumHeight = minRowHeightPx
            setPaddingRelative(
                context.dp(ROW_START_INSET_DP),
                context.dp(ROW_VERTICAL_INSET_DP),
                context.dp(ROW_END_INSET_DP),
                context.dp(ROW_VERTICAL_INSET_DP),
            )

            poster.scaleType = ImageView.ScaleType.CENTER_CROP
            poster.setBackgroundColor(NeonColors.CARD2)
            addView(poster)

            title.activityStyle(11f, NeonColors.TEXT, display = true, trackingEm = .08f, lineHeightSp = 14f)
            title.maxLines = 1
            title.isSingleLine = true
            title.ellipsize = TextUtils.TruncateAt.END
            addView(title)

            year.activityStyle(10f, RequestActivityPalette.MUTED, lineHeightSp = 13f)
            year.maxLines = 1
            addView(year)

            type.activityStyle(11f, RequestActivityPalette.MOVIE, weight = 700)
            type.maxLines = 1
            addView(type)

            status.activityStyle(12f, NeonColors.TEXT, weight = 600, lineHeightSp = 15f)
            status.maxLines = 2
            status.ellipsize = TextUtils.TruncateAt.END
            addView(status)

            detail.activityStyle(10f, RequestActivityPalette.MUTED, lineHeightSp = 12.5f)
            // The longest explanations ("No release date yet…" with "Last known status") need more than two lines; the row grows
            detail.maxLines = 4
            detail.ellipsize = TextUtils.TruncateAt.END
            addView(detail)

            addView(progress)
            addView(pill)
        }

        private fun fitTitleSize(availWidthPx: Int) {
            if (availWidthPx <= 0) return
            val text = title.text?.toString().orEmpty()
            if (availWidthPx == lastTitleMeasuredWidth && text == lastTitleText) return
            lastTitleMeasuredWidth = availWidthPx
            lastTitleText = text
            val chosen =
                when {
                    measureTitleWidth(text, 11f) <= availWidthPx -> 11f
                    measureTitleWidth(text, 9.5f) <= availWidthPx -> 9.5f
                    else -> 8.5f
                }
            if (chosen != currentTitleSizeSp) {
                currentTitleSizeSp = chosen
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, chosen)
            }
        }

        private fun measureTitleWidth(
            text: String,
            sizeSp: Float,
        ): Float {
            val scaled = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
            val paint = title.paint
            val saved = paint.textSize
            paint.textSize = scaled
            val width = paint.measureText(text)
            paint.textSize = saved
            return width
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val totalWidth = MeasureSpec.getSize(widthMeasureSpec)
            val contentWidth = (totalWidth - paddingLeft - paddingRight).coerceAtLeast(0)
            col1W = (contentWidth * (TITLE_WEIGHT / TOTAL_WEIGHT)).toInt()
            col2W = (contentWidth * (TYPE_WEIGHT / TOTAL_WEIGHT)).toInt()
            col3W = (contentWidth * (STATUS_WEIGHT / TOTAL_WEIGHT)).toInt()
            col4W = (contentWidth * (PROGRESS_WEIGHT / TOTAL_WEIGHT)).toInt()
            col5W = (contentWidth - col1W - col2W - col3W - col4W).coerceAtLeast(0)

            val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            poster.measure(
                MeasureSpec.makeMeasureSpec(posterWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(posterHeight, MeasureSpec.EXACTLY),
            )

            val titleTextW = (col1W - posterWidth - posterGapPx - cellEndGapPx).coerceAtLeast(0)
            fitTitleSize(titleTextW)
            title.measure(MeasureSpec.makeMeasureSpec(titleTextW, MeasureSpec.EXACTLY), unspec)
            var titleBlockH = title.measuredHeight
            if (year.visibility != GONE) {
                year.measure(MeasureSpec.makeMeasureSpec(titleTextW, MeasureSpec.EXACTLY), unspec)
                titleBlockH += year.measuredHeight
            }
            val col1H = maxOf(posterHeight, titleBlockH)

            type.measure(MeasureSpec.makeMeasureSpec(col2W, MeasureSpec.EXACTLY), unspec)

            val statusTextW = (col3W - cellEndGapPx).coerceAtLeast(0)
            status.measure(MeasureSpec.makeMeasureSpec(statusTextW, MeasureSpec.EXACTLY), unspec)
            var col3H = status.measuredHeight
            if (detail.visibility != GONE) {
                detail.measure(MeasureSpec.makeMeasureSpec(statusTextW, MeasureSpec.EXACTLY), unspec)
                col3H += detail.measuredHeight
            }

            progress.measure(MeasureSpec.makeMeasureSpec(col4W, MeasureSpec.AT_MOST), unspec)

            val col5H =
                if (pill.visibility != GONE) {
                    pill.measure(
                        MeasureSpec.makeMeasureSpec(col5W, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(pillHeightPx, MeasureSpec.EXACTLY),
                    )
                    pill.measuredHeight
                } else {
                    0
                }

            val contentH = maxOf(col1H, type.measuredHeight, col3H, progress.measuredHeight, col5H)
            val totalH = maxOf(minRowHeightPx, contentH + paddingTop + paddingBottom)
            setMeasuredDimension(totalWidth, totalH)
        }

        override fun onLayout(
            changed: Boolean,
            l: Int,
            t: Int,
            r: Int,
            b: Int,
        ) {
            val centerY = paddingTop + (b - t - paddingTop - paddingBottom) / 2
            val startX = paddingStart
            val rtl = layoutDirection == LAYOUT_DIRECTION_RTL

            // Positions count from the row's start edge, so the columns mirror with their headings
            fun place(
                child: View,
                start: Int,
                top: Int,
            ) {
                val left = if (rtl) r - l - start - child.measuredWidth else start
                child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
            }

            fun layoutCentered(
                child: View,
                start: Int,
            ) = place(child, start, centerY - child.measuredHeight / 2)

            // Column 1: poster + stacked title/year
            layoutCentered(poster, startX)
            val titleX = startX + posterWidth + posterGapPx
            val titleBlockH = title.measuredHeight + if (year.visibility != GONE) year.measuredHeight else 0
            val titleTop = centerY - titleBlockH / 2
            place(title, titleX, titleTop)
            if (year.visibility != GONE) {
                place(year, titleX, titleTop + title.measuredHeight)
            }

            // Column 2: type
            val col2X = startX + col1W
            layoutCentered(type, col2X)

            // Column 3: stacked status/detail
            val col3X = col2X + col2W
            val statusBlockH = status.measuredHeight + if (detail.visibility != GONE) detail.measuredHeight else 0
            val statusTop = centerY - statusBlockH / 2
            place(status, col3X, statusTop)
            if (detail.visibility != GONE) {
                place(detail, col3X, statusTop + status.measuredHeight)
            }

            // Column 4: progress (at the start of its column)
            val col4X = col3X + col3W
            layoutCentered(progress, col4X)

            // Column 5: Watch now pill (against the table's end edge)
            if (pill.visibility != GONE) {
                val col5End = col4X + col4W + col5W
                layoutCentered(pill, col5End - pill.measuredWidth)
            }
        }

        fun bind(
            entry: ActivityRow,
            visual: RowVisualKey,
            scope: String?,
        ) {
            this.entry = entry
            val prev = boundVisual
            if (prev == visual && boundScope == scope) return
            boundVisual = visual
            boundScope = scope

            val accent = visual.section.color()
            val typeColor = if (visual.isTv) RequestActivityPalette.SERIES else RequestActivityPalette.MOVIE
            background.accent = accent
            if (prev?.titleUpper != visual.titleUpper) {
                title.text = visual.titleUpper
            }
            if (prev?.yearText != visual.yearText) {
                year.text = visual.yearText
                val yearVis = if (visual.yearText.isNotEmpty()) VISIBLE else GONE
                if (year.visibility != yearVis) year.visibility = yearVis
            }
            if (prev == null || prev.isTv != visual.isTv) {
                type.text = if (visual.isTv) "Series" else "Movie"
                type.setTextColor(typeColor)
            }
            if (prev?.status != visual.status) {
                status.text = visual.status
            }
            if (prev == null || prev.section != visual.section) {
                status.setTextColor(if (visual.section == ActivitySection.ACTIVE) NeonColors.TEXT else accent)
            }
            // A recycled row has no previous state but still holds the last request's text
            if (prev == null || prev.detail != visual.detail) {
                detail.text = visual.detail
                val detailVis = if (visual.detail != null) VISIBLE else GONE
                if (detail.visibility != detailVis) detail.visibility = detailVis
            }
            progress.bind(visual.progress, typeColor)
            val pillVis = if (visual.watchable) VISIBLE else GONE
            if (pill.visibility != pillVis) pill.visibility = pillVis
            if (visual.watchable) {
                pill.bind(filled = visual.section == ActivitySection.READY, focused = isFocused, accent = accent)
            }
            loadPoster(visual.posterUrl, scope)
        }

        private fun loadPoster(
            url: String?,
            scope: String?,
        ) {
            val key = url?.let { requestPosterKey(scope, it, posterWidth, posterHeight) }
            if (key == posterKey) return
            posterKey = key
            if (url == null) {
                poster.dispose()
                poster.setImageDrawable(null)
                return
            }
            context.imageLoader.enqueue(requestPoster(context, scope, url, posterWidth, posterHeight).target(poster).build())
        }

        fun recycle() {
            poster.dispose()
            poster.setImageDrawable(null)
            posterKey = null
            boundVisual = null
            boundScope = null
        }

        override fun onFocusChanged(
            gainFocus: Boolean,
            direction: Int,
            previouslyFocusedRect: Rect?,
        ) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            background.focused = gainFocus
            entry?.let {
                if (it.watchable) {
                    pill.bind(filled = it.section == ActivitySection.READY, focused = gainFocus, accent = it.section.color())
                }
            }
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            @Suppress("SENSELESS_COMPARISON")
            if (background != null) background.pressed = isPressed
        }
    }

    /** Row fill and border (focused or pressed: accent at 14 % over `card` with a 1dp accent border) and the divider */
    private class RowBackground(
        context: Context,
    ) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = RectF()
        var accent = NeonColors.VOLT
            set(value) {
                if (field == value) return
                field = value
                invalidateSelf()
            }
        var focused = false
            set(value) {
                if (field == value) return
                field = value
                invalidateSelf()
            }
        var pressed = false
            set(value) {
                if (field == value) return
                field = value
                invalidateSelf()
            }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val active = focused || pressed
            if (active) {
                paint.color = NeonColors.chipOn(accent)
                canvas.drawRect(b, paint)
            }
            // The row's divider runs along its bottom edge, under the focus border
            paint.color = RequestActivityPalette.DIVIDER
            canvas.drawRect(b.left.toFloat(), b.bottom - 1f, b.right.toFloat(), b.bottom.toFloat(), paint)
            if (active) {
                stroke.strokeWidth = density
                stroke.color = accent
                rect.set(b)
                rect.inset(density / 2f, density / 2f)
                canvas.drawRect(rect, stroke)
            }
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** The progress column: a bar with its percentage in the type colour, a note, or a centred dash */
    private class ProgressCellView(
        context: Context,
    ) : LinearLayout(context) {
        private val bar = BarView(context)
        private val text = TextView(context)
        private val barWidthPx = context.dp(BAR_WIDTH_DP)
        private val barGapPx = context.dp(8)
        private var lastProgress: ActivityProgress? = null
        private var lastTypeColor: Int = 0
        private var lastStyleMode: Int = -1
        private var lastStyleColor: Int = 0

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bar, LayoutParams(barWidthPx, context.dp(BAR_HEIGHT_DP)))
            addView(text, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            text.maxLines = 1
            text.ellipsize = TextUtils.TruncateAt.END
        }

        fun bind(
            progress: ActivityProgress,
            typeColor: Int,
        ) {
            if (progress == lastProgress && typeColor == lastTypeColor) return
            lastProgress = progress
            lastTypeColor = typeColor
            val textParams = text.layoutParams as LayoutParams
            var layoutChanged = false
            when (progress) {
                is ActivityProgress.Bar -> {
                    val fraction = progress.fraction.coerceIn(0f, 1f)
                    if (bar.visibility != VISIBLE) bar.visibility = VISIBLE
                    bar.set(fraction, typeColor)
                    if (lastStyleMode != 1 || lastStyleColor != typeColor) {
                        lastStyleMode = 1
                        lastStyleColor = typeColor
                        text.activityStyle(13f, typeColor, weight = 700)
                        text.gravity = Gravity.START
                        if (textParams.width != LayoutParams.WRAP_CONTENT || textParams.marginStart != barGapPx) {
                            textParams.width = LayoutParams.WRAP_CONTENT
                            textParams.marginStart = barGapPx
                            layoutChanged = true
                        }
                    }
                    val pct = "${(fraction * 100).toInt()}%"
                    if (text.text != pct) text.text = pct
                }

                is ActivityProgress.Note -> {
                    if (bar.visibility != GONE) bar.visibility = GONE
                    val mode = if (progress.emphasized) 2 else 3
                    if (lastStyleMode != mode) {
                        lastStyleMode = mode
                        lastStyleColor = 0
                        text.activityStyle(
                            if (progress.emphasized) 12f else 11f,
                            if (progress.emphasized) NeonColors.TEXT else RequestActivityPalette.MUTED,
                            weight = if (progress.emphasized) 600 else 400,
                        )
                        text.gravity = Gravity.START
                        if (textParams.width != LayoutParams.WRAP_CONTENT || textParams.marginStart != 0) {
                            textParams.width = LayoutParams.WRAP_CONTENT
                            textParams.marginStart = 0
                            layoutChanged = true
                        }
                    }
                    if (text.text != progress.text) text.text = progress.text
                }

                ActivityProgress.None -> {
                    if (bar.visibility != GONE) bar.visibility = GONE
                    if (lastStyleMode != 0) {
                        lastStyleMode = 0
                        lastStyleColor = 0
                        text.activityStyle(12f, RequestActivityPalette.MUTED)
                        text.text = "—"
                        text.gravity = Gravity.CENTER
                        if (textParams.width != barWidthPx || textParams.marginStart != 0) {
                            textParams.width = barWidthPx
                            textParams.marginStart = 0
                            layoutChanged = true
                        }
                    }
                }
            }
            if (layoutChanged) text.layoutParams = textParams
        }
    }

    /** The 75 x 6dp progress pill: the track and the filled part */
    private class BarView(
        context: Context,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var fraction = 0f
        private var color = RequestActivityPalette.MOVIE

        fun set(
            fraction: Float,
            color: Int,
        ) {
            if (this.fraction == fraction && this.color == color) return
            this.fraction = fraction
            this.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            paint.color = RequestActivityPalette.TRACK
            canvas.drawRoundRect(rect, r, r, paint)
            if (fraction > 0f) {
                rect.set(0f, 0f, width * fraction, height.toFloat())
                paint.color = color
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
    }

    /**
     * "Watch now", drawn inside the row (not its own focus stop): white filled for Ready (and on the focused row),
     * outlined in `low` for Waiting, a 2dp accent border on the focused row; at least 108dp wide, 24dp tall.
     */
    private class WatchNowPillView(
        context: Context,
    ) : LinearLayout(context) {
        private val icon = ImageView(context)
        private val label = TextView(context)
        private val shape = GradientDrawable().apply { cornerRadius = context.dpF(12f) }
        private var boundFilled: Boolean? = null
        private var boundFocused: Boolean? = null
        private var boundAccent: Int = 0

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            minimumWidth = context.dp(108)
            background = shape
            setPadding(context.dp(14), 0, context.dp(14), 0)
            icon.setImageResource(R.drawable.lb_widget_ctl_ic_play_arrow)
            addView(icon, LayoutParams(context.dp(13), context.dp(13)))
            label.text = "Watch now"
            label.activityStyle(11f, NeonColors.TEXT, weight = 700, trackingEm = .02f)
            // On one line: a narrow column wrapped it at the space and the one-line limit hid "now"
            label.maxLines = 1
            label.setHorizontallyScrolling(true)
            addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(6) })
        }

        fun bind(
            filled: Boolean,
            focused: Boolean,
            accent: Int,
        ) {
            if (boundFilled == filled && boundFocused == focused && boundAccent == accent) return
            boundFilled = filled
            boundFocused = focused
            boundAccent = accent
            val solid = filled || focused
            val content = if (solid) NeonColors.ON_ACCENT else NeonColors.TEXT
            shape.setColor(if (solid) NeonColors.TEXT else 0)
            when {
                focused -> shape.setStroke(context.dp(2), accent)
                filled -> shape.setStroke(0, 0)
                else -> shape.setStroke(context.dp(1), NeonColors.LOW)
            }
            icon.imageTintList =
                android.content.res.ColorStateList
                    .valueOf(content)
            label.setTextColor(content)
        }
    }

    /** "ACTIVE [3]" with its dot, then the section rule */
    private class SectionHeadingView(
        context: Context,
    ) : LinearLayout(context) {
        private val dot = DotView(context, 7f)
        private val text = TextView(context)
        private val rule = View(context)
        private val ornament = ImageView(context)
        private var art = "trees"
        private var lastSection: ActivitySection? = null
        private var lastCount: Int = -1
        private var lastFirst: Boolean? = null
        private var lastChristmas: Boolean? = null
        private val firstTopPad = context.dp(4)
        private val otherTopPad = context.dp(5)
        private val bottomPad = context.dp(10)

        private fun updateOrnament(active: Boolean) {
            val vis = if (active) VISIBLE else GONE
            if (ornament.visibility != vis) ornament.visibility = vis
            ornament.setImageDrawable(if (active) Christmas.drawable(context, art) else null)
        }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dot, LayoutParams(context.dp(7), context.dp(7)))
            text.maxLines = 1
            addView(
                text,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(8)
                    marginEnd = context.dp(10)
                },
            )
            rule.setBackgroundColor(RequestActivityPalette.DIVIDER)
            addView(rule, LayoutParams(0, context.dp(1), 1f))
            ornament.visibility = GONE
            ornament.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(ornament, LayoutParams(context.dp(30), context.dp(15)))
            Christmas.observe(ornament, ::updateOrnament)
        }

        fun bind(
            section: ActivitySection,
            count: Int,
            first: Boolean,
        ) {
            val christmas = Christmas.active
            if (section == lastSection && count == lastCount && first == lastFirst && christmas == lastChristmas) return
            val sectionChanged = section != lastSection
            val firstChanged = first != lastFirst
            val christmasChanged = christmas != lastChristmas || sectionChanged
            lastSection = section
            lastCount = count
            lastFirst = first
            lastChristmas = christmas

            val color = section.color()
            dot.color = color
            if (sectionChanged) {
                art = if (section == ActivitySection.READY) "presents" else "trees"
                text.activityStyle(13f, color, display = true, trackingEm = .1f)
            }
            if (christmasChanged) updateOrnament(christmas)
            val label = "${section.title.uppercase()} [$count]"
            if (text.text != label) text.text = label
            if (firstChanged) setPadding(0, if (first) firstTopPad else otherTopPad, 0, bottomPad)
        }
    }

    private class DotView(
        context: Context,
        sizeDp: Float,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val size = context.dp(sizeDp)
        var color: Int = 0
            set(value) {
                if (field == value) return
                field = value
                paint.color = value
                invalidate()
            }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) = setMeasuredDimension(size, size)

        override fun onDraw(canvas: Canvas) {
            canvas.drawCircle(width / 2f, height / 2f, width / 2f, paint)
        }
    }

    /** The column headings: TITLE (after the poster), TYPE, STATUS, PROGRESS in 9sp SemiBold, 0.2em, muted */
    private class ColumnHeadings(
        context: Context,
    ) : LinearLayout(context) {
        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(context.dp(ROW_START_INSET_DP), 0, context.dp(ROW_END_INSET_DP), 0)

            fun heading(
                text: String,
                weight: Float,
                startPaddingDp: Float = 0f,
            ) {
                addView(
                    TextView(context).apply {
                        this.text = text
                        activityStyle(9f, RequestActivityPalette.MUTED, weight = 600, trackingEm = .2f)
                        setPaddingRelative(context.dp(startPaddingDp), 0, 0, 0)
                    },
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, weight),
                )
            }
            heading("TITLE", TITLE_WEIGHT, POSTER_WIDTH_DP + POSTER_GAP_DP)
            heading("TYPE", TYPE_WEIGHT)
            heading("STATUS", STATUS_WEIGHT)
            heading("PROGRESS", PROGRESS_WEIGHT)
            addView(View(context), LayoutParams(0, 1, ACTION_WEIGHT))
        }
    }

    /**
     * "NOTHING REQUESTED YET": a 95dp teal circle (with a soft glow) holding the search icon, the heading, two lines of
     * guidance and the legend of the three sections.
     */
    private class EmptyStateView(
        context: Context,
    ) : LinearLayout(context) {
        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, context.dp(32), 0, 0)
            addView(EmptyCircleView(context), LayoutParams(context.dp(95), context.dp(95)))
            addView(
                TextView(context).apply {
                    text = "NOTHING REQUESTED YET"
                    activityStyle(23f, NeonColors.TEXT, display = true, trackingEm = .08f)
                    gravity = Gravity.CENTER
                },
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(26) },
            )

            fun body(
                text: String,
                topDp: Int,
            ) = addView(
                TextView(context).apply {
                    this.text = text
                    activityStyle(15f, withAlpha(NeonColors.TEXT, .78f), lineHeightSp = 22f)
                    gravity = Gravity.CENTER
                },
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(topDp) },
            )
            body("Search for a movie or show above, or press the mic and say its name.", 16)
            body("Once you request something, you can follow it here.", 2)
            val legend =
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
            listOf(
                ActivitySection.ACTIVE to "downloading now",
                ActivitySection.WAITING to "not released yet",
                ActivitySection.READY to "ready to play",
            ).forEachIndexed { index, (section, note) ->
                legend.addView(
                    legendItem(context, section, note),
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        if (index > 0) marginStart = context.dp(28)
                    },
                )
            }
            addView(legend, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(34) })
        }

        private fun legendItem(
            context: Context,
            section: ActivitySection,
            note: String,
        ): View =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(DotView(context, 6f).apply { color = section.color() }, LayoutParams(context.dp(6), context.dp(6)))
                addView(
                    TextView(context).apply {
                        text = section.title.uppercase()
                        activityStyle(12f, section.color(), display = true, trackingEm = .1f)
                    },
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(8) },
                )
                addView(
                    TextView(context).apply {
                        text = note
                        activityStyle(11f, RequestActivityPalette.MUTED)
                    },
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = context.dp(8) },
                )
            }
    }

    /** The empty state's circle: glow (teal at 28 % fading out to 0.8 of its size), fill, 1.5dp border, search icon */
    private class EmptyCircleView(
        context: Context,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val icon = context.getDrawable(R.drawable.lb_widget_ctl_ic_search)?.mutate()

        init {
            icon?.setTint(RequestActivityPalette.EMPTY_GLOW)
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val size = minOf(width, height).toFloat()
            val glowRadius = size * .8f
            paint.shader =
                RadialGradient(
                    cx,
                    cy,
                    glowRadius,
                    intArrayOf(withAlpha(RequestActivityPalette.EMPTY_GLOW, .28f), withAlpha(RequestActivityPalette.EMPTY_GLOW, .28f), 0),
                    floatArrayOf(0f, .55f, 1f),
                    Shader.TileMode.CLAMP,
                )
            canvas.drawCircle(cx, cy, glowRadius, paint)
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = NeonColors.chipOn(RequestActivityPalette.EMPTY_BORDER)
            canvas.drawCircle(cx, cy, size / 2f, paint)
            val border = context.dpF(1.5f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = border
            paint.color = RequestActivityPalette.EMPTY_BORDER
            canvas.drawCircle(cx, cy, size / 2f - border / 2f, paint)
            paint.style = Paint.Style.FILL
            val iconSize = context.dp(46)
            icon?.setBounds(
                (cx - iconSize / 2f).toInt(),
                (cy - iconSize / 2f).toInt(),
                (cx + iconSize / 2f).toInt(),
                (cy + iconSize / 2f).toInt(),
            )
            icon?.draw(canvas)
        }
    }
}
