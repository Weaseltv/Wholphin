package com.github.damontecres.wholphin.leanback.search

import android.view.View
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.data.model.monitoredTitle
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.leanback.widget.card.CardCallbacks
import com.github.damontecres.wholphin.leanback.widget.card.CardRowAdapter
import com.github.damontecres.wholphin.leanback.widget.card.CardRowStyle
import com.github.damontecres.wholphin.leanback.widget.card.CardRowView
import com.github.damontecres.wholphin.leanback.widget.card.DiscoverItemCardView
import com.github.damontecres.wholphin.leanback.widget.card.PlaceholderRowView
import com.github.damontecres.wholphin.leanback.widget.card.cardPresenter
import com.github.damontecres.wholphin.ui.discover.RequestsSessionChanged
import com.github.damontecres.wholphin.ui.search.SearchResult

/** Requests and Search share the same two strips and one progress batch for the original search page. */
internal class RequestResultRows(
    private val screen: DestinationFragment,
    private val list: PageRowsView,
    private val onClick: (Int, DiscoverItem) -> Unit,
    private val onRowFocus: (Boolean) -> Unit = {},
) {
    private val context = list.context
    private val posters = TitlePosters(screen)
    private val placeholder by lazy(LazyThreadSafetyMode.NONE) { PlaceholderRowView(context) }
    private val style =
        CardRowStyle(
            contentInsetStartPx = context.gutterStartPx() + context.dp(16),
            contentInsetEndPx = context.gutterEndPx() + context.dp(16),
        )
    private var page = emptyList<DiscoverItem>()
    private var monitored = emptyList<TitleKey>()
    private val movies = Row(R.string.request_movies)
    private val series = Row(R.string.request_series)
    private var first: CardRowView? = null

    private inner class Row(
        val title: Int,
    ) {
        // Opening the queue or a library-only search needs neither horizontal grid.
        val cards by lazy(LazyThreadSafetyMode.NONE) { CardRowView(context) }
        private var setupDone = false
        private var lastPageStyle: PageStyle? = null
        val adapter =
            CardRowAdapter(
                cardPresenter<DiscoverItem, DiscoverItemCardView>(::DiscoverItemCardView) { card, item, _, _ ->
                    card.bind(item, screen.pageStyle)
                    item?.monitoredTitle()?.let { posters.bindPage(card, it, monitored) }
                },
                CardCallbacks(
                    onClick = onClick,
                    onFocus = { _, _ -> onRowFocus(cards == first) },
                ),
            )

        fun setup(force: Boolean = false) {
            val currentStyle = screen.pageStyle
            if (!force && setupDone && lastPageStyle == currentStyle) return
            setupDone = true
            lastPageStyle = currentStyle
            cards.setup(context.getString(title), currentStyle.sectionAccent, currentStyle, style)
        }

        fun bind(items: List<DiscoverItem>) {
            // A previously populated row must still release its cards and poster bindings.
            if (items.isEmpty() && adapter.items.isEmpty()) return
            if (items.isNotEmpty()) setup()
            cards.setCards(adapter, items)
            if (items.isNotEmpty()) cards.strip.selectedPosition = 0
        }

        fun hasFocus(): Boolean = adapter.items.isNotEmpty() && cards.hasFocus()
    }

    fun bind(
        result: SearchResult,
        query: String,
        standalone: Boolean = true,
    ): List<View> {
        val items = (result as? SearchResult.SuccessSeerr)?.items.orEmpty()
        if (page !== items) {
            page = items
            monitored = items.mapNotNull { it.monitoredTitle() }
            val (films, shows) = items.partition { it.type == SeerrItemType.MOVIE }
            movies.bind(films)
            series.bind(shows)
        }
        val rows =
            buildList {
                if (movies.adapter.items.isNotEmpty()) add(movies.cards)
                if (series.adapter.items.isNotEmpty()) add(series.cards)
            }
        first = rows.firstOrNull()
        if (rows.isNotEmpty()) return rows

        val message =
            when {
                result is SearchResult.Error && result.ex is RequestsSessionChanged -> context.getString(R.string.unavailable)
                result is SearchResult.Error -> result.ex.localizedMessage ?: "Error occurred during search"
                result == SearchResult.Searching -> context.getString(R.string.searching)
                standalone && result is SearchResult.SuccessSeerr -> context.noResultsText(query, screen.pageStyle.sectionAccent)
                else -> return emptyList()
            }
        placeholder.bind(
            context.getString(if (standalone) R.string.results else R.string.discover),
            message,
            screen.pageStyle.sectionAccent,
            isError = result is SearchResult.Error,
            focusableRow = false,
            insetStartPx = style.contentInsetStartPx,
            insetEndPx = style.contentInsetEndPx,
        )
        return listOf(placeholder)
    }

    fun restyle() {
        for (row in listOf(movies, series)) {
            if (row.adapter.items.isEmpty()) continue
            row.setup(force = true)
            row.adapter.notifyDataSetChanged()
        }
    }

    fun focusFirst(stillWanted: () -> Boolean = { true }): Boolean {
        val row = first ?: return false
        if (row !in list.rows || !list.isShown) return false
        list.selectRow(row) {
            if (stillWanted() && first === row && row.isShown) row.strip.requestFocus()
        }
        return true
    }

    fun startOver() {
        first?.strip?.selectedPosition = 0
    }

    fun onBackPressed(): Boolean {
        val row = first ?: return false
        if (!movies.hasFocus() && !series.hasFocus()) return false
        if (row.hasFocus() && row.selectedIndex <= 0) return false
        startOver()
        return focusFirst()
    }
}
