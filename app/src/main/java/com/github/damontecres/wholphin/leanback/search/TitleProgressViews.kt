package com.github.damontecres.wholphin.leanback.search

import android.os.SystemClock
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.github.damontecres.wholphin.api.seerr.SeerrApiClient
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.TitleKey
import com.github.damontecres.wholphin.data.model.monitoredTitle
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.widget.card.DiscoverItemCardView
import com.github.damontecres.wholphin.services.TITLE_BATCH_SIZE
import com.github.damontecres.wholphin.services.TITLE_TTL_MS
import com.github.damontecres.wholphin.ui.discover.SeerrRequestsViewModel
import com.github.damontecres.wholphin.ui.discover.TitleStatus
import com.github.damontecres.wholphin.ui.discover.status
import com.github.damontecres.wholphin.ui.discover.withoutOwnProgress
import com.github.damontecres.wholphin.util.RequestPager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** NavHost hides covered fragments without stopping them. Cancel the HTTP call and timer in either case. */
internal fun DestinationFragment.observeTitles(
    titles: StateFlow<Set<TitleKey>>,
    detail: Boolean,
    show: (Map<TitleKey, TitleStatus>) -> Unit,
) {
    val model by viewModels<SeerrRequestsViewModel>()
    val requests = model.requests
    var nextRefresh = 0L
    var lastRead: Pair<SeerrApiClient, Set<TitleKey>>? = null
    var displayed = emptyMap<TitleKey, TitleStatus>()
    viewLifecycleOwner.lifecycleScope.launch {
        viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            combine(topScreen, titles, requests.state, requests.progress.state) { visible, keys, state, live ->
                if (!visible || keys.isEmpty() || !state.connected || !requests.acceptsProgress(live)) return@combine null
                val client = live.client ?: return@combine null
                client to keys.withoutOwnProgress(live.records.values)
            }.distinctUntilChanged().collectLatest { selection ->
                if (selection == null || selection.second.isEmpty()) {
                    show(emptyMap())
                    return@collectLatest
                }
                val (client, keys) = selection
                if (lastRead?.first !== client) displayed = emptyMap()
                show(displayed.filterKeys { it in keys })
                // A quick pause/resume must not restart a detail request inside the minute.
                if (detail && lastRead == selection) delay(nextRefresh - SystemClock.elapsedRealtime())
                do {
                    val result = requests.readTitles(client, keys, detail)
                    displayed = result.mapNotNull { (key, value) -> value.status()?.let { key to it } }.toMap()
                    lastRead = selection
                    show(displayed)
                    if (!detail) break
                    nextRefresh = SystemClock.elapsedRealtime() + TITLE_TTL_MS
                    delay(TITLE_TTL_MS)
                } while (true)
            }
        }
    }
}

/** Group visible posters by results page. Recycled cards never start their own network jobs. */
internal class TitlePosters(
    private val screen: DestinationFragment,
) {
    private data class Binding(
        val key: TitleKey,
        val page: List<TitleKey>,
    )

    private val visible = mutableMapOf<DiscoverItemCardView, Binding>()
    private val titles = MutableStateFlow(emptySet<TitleKey>())
    private var statuses = emptyMap<TitleKey, TitleStatus>()
    private var lifecycle: Lifecycle? = null
    private var pending = false

    fun bind(
        card: DiscoverItemCardView,
        item: DiscoverItem?,
        position: Int,
        items: List<DiscoverItem?>,
    ) {
        val key = item?.monitoredTitle() ?: return
        val page =
            if (items is RequestPager<*>) {
                items.loadedPageAt(position).filterIsInstance<DiscoverItem>()
            } else {
                val start = position / TITLE_BATCH_SIZE * TITLE_BATCH_SIZE
                items.subList(start.coerceAtMost(items.size), minOf(start + TITLE_BATCH_SIZE, items.size))
            }
        bindPage(card, key, page.mapNotNull { it?.monitoredTitle() })
    }

    fun bindPage(
        card: DiscoverItemCardView,
        key: TitleKey,
        page: List<TitleKey>,
    ) {
        val binding = Binding(key, page.ifEmpty { listOf(key) })
        card.onPosterVisibility = { shown ->
            if (shown) {
                visible[card] = binding
                card.showStatus(statuses[key]?.badge)
            } else {
                visible.remove(card)
            }
            schedule()
        }
    }

    private fun schedule() {
        val owner = screen.viewLifecycleOwnerLiveData.value ?: return
        if (owner.lifecycle !== lifecycle) {
            lifecycle = owner.lifecycle
            screen.observeTitles(titles, detail = false) { values ->
                statuses = values
                visible.forEach { (card, binding) -> card.showStatus(values[binding.key]?.badge) }
            }
            pending = false
        }
        if (pending) return
        pending = true
        owner.lifecycleScope.launch {
            delay(75) // Coalesce the grid's layout and prefetch passes.
            pending = false
            titles.value = visible.values.flatMapTo(mutableSetOf()) { it.page }
        }
    }
}
