package com.github.damontecres.wholphin.leanback.shell

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.BackdropResult
import com.github.damontecres.wholphin.services.NavTiming
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DeviceMemory
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserPolicy
import timber.log.Timber
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/**
 * The container of the app's pages, with a 1x1 invisible "focus sink" under them: while a new page is still loading
 * and has nothing to focus, focus waits there instead of falling to the side menu (which would open it). The sink is
 * focusable only while it holds focus, so focus search never finds it.
 */
@SuppressLint("ViewConstructor")
internal class PageContainer(
    context: Context,
) : FrameLayout(context) {
    val sink =
        View(context).apply {
            isFocusable = false
            onFocusChangeListener =
                View.OnFocusChangeListener { v, hasFocus ->
                    if (!hasFocus) v.isFocusable = false
                }
        }

    init {
        id = R.id.lb_shell_pages
        // In the middle of the page area, so arrows from it behave like from a page-filling loading view
        addView(sink, LayoutParams(1, 1, android.view.Gravity.CENTER))
        // Card glows, scaled cards and the Neon section rules draw past a page's edges (into the 24dp gutter at the
        // side menu and the 8dp one at the screen end), as the Compose content did
        clipChildren = false
        clipToPadding = false
    }

    /** Views kept laid-out as [View.INVISIBLE] instead of [View.GONE] while their fragment is hidden. */
    private val invisibleOnHide = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())

    /** Park focus on the sink */
    fun park(): Boolean {
        sink.isFocusable = true
        return sink.requestFocus()
    }

    val parked: Boolean get() = sink.isFocused

    internal fun keepInvisibleOnHide(view: View) {
        invisibleOnHide.add(view)
        if (view.visibility == View.GONE) view.visibility = View.INVISIBLE
    }

    internal fun clearKeepInvisible(view: View) {
        invisibleOnHide.remove(view)
    }

    override fun onViewRemoved(child: View?) {
        super.onViewRemoved(child)
        if (child != null) invisibleOnHide.remove(child)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        if (invisibleOnHide.isNotEmpty()) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE && child in invisibleOnHide) {
                    child.visibility = View.INVISIBLE
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * Turns the app's back stack ([com.github.damontecres.wholphin.services.NavigationManager.backStack]) into pages: one
 * [DestinationFragment] per entry, created by [ScreenFactory], kept alive (hidden) while later pages are on top and
 * removed when its entry goes. A single verified library may stay hidden for the next drawer switch. It is
 * outside the logical stack, cannot take focus, and is discarded before activity state is saved.
 *
 * Going forward the new page fades in over 150 ms while the one under it stays whole; going back (the new stack is a
 * strict prefix of the old one, Navigation3's rule) the page on top fades out over 150 ms and the one under it shows at
 * once. Anything else (replaceTop, menu navigation, reloadHome) counts as forward.
 */
internal class NavHost(
    private val fm: FragmentManager,
    private val container: PageContainer,
    private val callbacks: Callbacks,
    memoryTier: DeviceMemory? = null,
    private val createScreen: (Destination, UserPreferences) -> DestinationFragment? = ScreenFactory::create,
) {
    data class MenuSession(
        val epoch: Long,
        val row: Int,
        val policy: UserPolicy,
        val preferences: UserPreferences,
    )

    /** What the host needs from the shell */
    interface Callbacks {
        val preferences: UserPreferences?

        /** Null outside a verified adult library / drawer page on the current member's menu. */
        fun menuSession(destination: Destination): MenuSession?

        /** Null outside a verified adult session (for pop-retained adult detail shells). */
        fun adultSession(destination: Destination): MenuSession? = menuSession(destination)

        /** The page style of [destination] under [stack] (ApplicationContent's CompositionLocals) */
        fun pageStyle(
            stack: List<Destination>,
            destination: Destination,
        ): PageStyle

        /** The kid guard: whether [destination] may open for the session now */
        fun mayOpen(destination: Destination): Boolean

        /** A kid session was kept out of [destination] */
        fun onBlocked(destination: Destination)

        fun clearBackdrop()

        /** The backdrop showing now, saved on a page that another page covers */
        fun currentBackdrop(): BackdropResult

        /** Show [backdrop] again (a covered page came back) */
        fun restoreBackdrop(backdrop: BackdropResult)

        fun menuHasFocus(): Boolean

        /** A new page is on top; [pop] when it was revealed by going back */
        fun onTopChanged(
            top: DestinationFragment,
            pop: Boolean,
        )

        /** Place a page's view (margins for the side menu, slide) */
        fun layoutPage(
            fragment: DestinationFragment,
            view: View,
        )
    }

    private enum class RetentionKind { NONE, DRAWER, COLLECTION_DETAIL, MOVIE_DETAIL }

    private class Entry(
        val destination: Destination,
        val key: String,
        val fragment: DestinationFragment,
        val session: MenuSession? = null,
        val retentionKind: RetentionKind = RetentionKind.NONE,
    ) {
        var originalFocusability: Int? = null
        var hiddenAt: Long = 0L
    }

    private val entries = ArrayList<Entry>()
    private val memory by lazy { memoryTier ?: DeviceMemory.of(container.context) }
    private val keepLibrary by lazy { PerfFeatures.navigation && memory != DeviceMemory.LOW }
    private val drawerPool = LinkedHashMap<Destination, Entry>(8, 0.75f, true)
    private var retainedCollection: Entry? = null
    private var retainedMovie: Entry? = null
    private val expireRetained = Runnable { purgeExpired() }

    private var applying = false
    private var pendingStack: List<Destination>? = null

    private fun ttlFor(kind: RetentionKind): Long =
        when (kind) {
            RetentionKind.DRAWER -> memory.drawerKeepMs
            RetentionKind.COLLECTION_DETAIL -> KEEP_COLLECTION_MS
            RetentionKind.MOVIE_DETAIL -> KEEP_MOVIE_MS
            RetentionKind.NONE -> 0L
        }

    private fun isFresh(
        entry: Entry,
        now: Long,
    ): Boolean = now - entry.hiddenAt in 0 until ttlFor(entry.retentionKind)

    private fun isRetainableDrawerDestination(destination: Destination): Boolean =
        when (destination) {
            is Destination.MediaItem -> true
            Destination.Favorites -> true
            is Destination.Discover -> destination.focusRequestId == null
            else -> false
        }

    private fun reusableFromMenu(entry: Entry): Boolean =
        entry.retentionKind == RetentionKind.DRAWER &&
            entry.session != null &&
            entry.session == callbacks.menuSession(entry.destination) &&
            callbacks.mayOpen(entry.destination) &&
            entry.fragment.isAdded &&
            entry.fragment.view?.isAttachedToWindow == true &&
            entry.fragment.canReuseFromMenu()

    private fun reusableOnPop(entry: Entry): Boolean =
        (entry.retentionKind == RetentionKind.COLLECTION_DETAIL || entry.retentionKind == RetentionKind.MOVIE_DETAIL) &&
            entry.session != null &&
            entry.session == callbacks.adultSession(entry.destination) &&
            callbacks.mayOpen(entry.destination) &&
            entry.fragment.isAdded &&
            entry.fragment.view?.isAttachedToWindow == true &&
            entry.fragment.canReuseOnPop()

    private fun blockFocus(entry: Entry) {
        (entry.fragment.view as? ViewGroup)?.let { page ->
            if (entry.originalFocusability == null) {
                entry.originalFocusability = page.descendantFocusability
            }
            page.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
    }

    private fun restoreFocusability(
        entry: Entry,
        view: View,
    ) {
        if (view is ViewGroup) {
            entry.originalFocusability?.let { view.descendantFocusability = it }
        }
        entry.originalFocusability = null
    }

    private fun scheduleExpiry() {
        container.removeCallbacks(expireRetained)
        val now = SystemClock.elapsedRealtime()
        var minDelay = Long.MAX_VALUE
        for (entry in drawerPool.values) {
            val remaining = entry.hiddenAt + memory.drawerKeepMs - now
            if (remaining < minDelay) minDelay = remaining
        }
        retainedCollection?.let { entry ->
            val remaining = entry.hiddenAt + KEEP_COLLECTION_MS - now
            if (remaining < minDelay) minDelay = remaining
        }
        retainedMovie?.let { entry ->
            val remaining = entry.hiddenAt + KEEP_MOVIE_MS - now
            if (remaining < minDelay) minDelay = remaining
        }
        if (minDelay != Long.MAX_VALUE) {
            container.postDelayed(expireRetained, minDelay.coerceAtLeast(1L))
        }
    }

    private fun purgeExpired() {
        val now = SystemClock.elapsedRealtime()
        val expired = mutableListOf<Entry>()
        val drawerIt = drawerPool.entries.iterator()
        while (drawerIt.hasNext()) {
            val entry = drawerIt.next().value
            if (!isFresh(entry, now) || !entry.fragment.isAdded || entry.session != callbacks.menuSession(entry.destination)) {
                drawerIt.remove()
                expired += entry
            }
        }
        retainedCollection?.let { entry ->
            if (!isFresh(entry, now) || !entry.fragment.isAdded || entry.session != callbacks.adultSession(entry.destination)) {
                retainedCollection = null
                expired += entry
            }
        }
        retainedMovie?.let { entry ->
            if (!isFresh(entry, now) || !entry.fragment.isAdded || entry.session != callbacks.adultSession(entry.destination)) {
                retainedMovie = null
                expired += entry
            }
        }
        if (expired.isNotEmpty()) {
            if (!fm.isDestroyed) {
                val tx = fm.beginTransaction().setReorderingAllowed(true)
                expired.forEach { entry ->
                    entry.fragment.view?.let(container::clearKeepInvisible)
                    tx.remove(entry.fragment)
                }
                tx.commitNowAllowingStateLoss()
            }
            expired.forEach { NavHostState.unregister(it.key) }
        }
        scheduleExpiry()
    }

    private fun takeAllRetained(): List<Entry> {
        container.removeCallbacks(expireRetained)
        if (drawerPool.isEmpty() && retainedCollection == null && retainedMovie == null) return emptyList()
        val all = ArrayList<Entry>(drawerPool.size + 2)
        all.addAll(drawerPool.values)
        drawerPool.clear()
        retainedCollection?.let {
            all += it
            retainedCollection = null
        }
        retainedMovie?.let {
            all += it
            retainedMovie = null
        }
        return all
    }

    fun discardLibrary() {
        val held = takeAllRetained()
        if (held.isEmpty()) return
        held.forEach {
            it.fragment.view?.let(container::clearKeepInvisible)
            NavHostState.unregister(it.key)
        }
        if (!fm.isDestroyed) {
            val tx = fm.beginTransaction().setReorderingAllowed(true)
            held.forEach { tx.remove(it.fragment) }
            tx.commitNowAllowingStateLoss()
        }
    }

    /** Pages are only built while the signed-in app content shows */
    var active = false
        private set

    private var pendingFocus: DestinationFragment? = null
    private var pendingRestoring = false
    private var pendingPark = false

    /** The visible page */
    val top: DestinationFragment? get() = entries.lastOrNull()?.fragment

    /** Every page, bottom first */
    val pages: List<DestinationFragment> get() = entries.map { it.fragment }

    /** The destinations the pages show */
    val destinations: List<Destination> get() = entries.map { it.destination }

    private val lifecycleCallbacks =
        object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(
                fm: FragmentManager,
                f: Fragment,
                v: View,
                savedInstanceState: Bundle?,
            ) {
                if (f is DestinationFragment && entries.any { it.fragment === f }) callbacks.layoutPage(f, v)
            }

            override fun onFragmentResumed(
                fm: FragmentManager,
                f: Fragment,
            ) {
                if (f === pendingFocus) {
                    pendingFocus = null
                    focusTop(f as DestinationFragment, pendingRestoring, pendingPark)
                }
            }
        }

    init {
        fm.registerFragmentLifecycleCallbacks(lifecycleCallbacks, false)
    }

    /** Start building pages for [stack]; restored pages (activity recreation) that still match it are kept */
    fun activate(stack: List<Destination>) {
        if (active) return
        active = true
        adoptRestored(stack)
        if (entries.isNotEmpty() && entries.map { it.destination } == stack) {
            // Every restored page still matches: show the top one as if it had just been reached
            entries.forEachIndexed { i, e -> e.fragment.isTopScreen = i == entries.lastIndex }
            entries.forEach { e -> e.fragment.view?.let { callbacks.layoutPage(e.fragment, it) } }
            refreshStyles()
            val top = entries.last()
            callbacks.onTopChanged(top.fragment, pop = false)
            focusTop(top.fragment, restoring = true, park = true)
        } else {
            entries.forEach { e -> e.fragment.view?.let { callbacks.layoutPage(e.fragment, it) } }
            apply(stack)
        }
    }

    /** Remove every page (the signed-in content went away) */
    fun deactivate() {
        active = false
        clearAll()
    }

    /** Remove every page now, without animation */
    fun clearAll() {
        pendingFocus = null
        pendingStack = null
        takeAllRetained().forEach {
            it.fragment.view?.let(container::clearKeepInvisible)
            NavHostState.unregister(it.key)
        }
        entries.forEach {
            it.fragment.view?.let(container::clearKeepInvisible)
            NavHostState.unregister(it.key)
        }
        if (fm.isDestroyed) {
            entries.clear()
            return
        }
        val pageFragments = fm.fragments.filter { it.tag?.startsWith(TAG_PREFIX) == true }
        if (pageFragments.isNotEmpty()) {
            val tx = fm.beginTransaction().setReorderingAllowed(true)
            pageFragments.forEach { tx.remove(it) }
            tx.commitNowAllowingStateLoss()
        }
        entries.clear()
    }

    /**
     * After activity recreation the FragmentManager has restored the old pages: keep those whose destination still
     * matches the restored back stack from the bottom, drop the rest (orphans)
     */
    private fun adoptRestored(stack: List<Destination>) {
        if (fm.isDestroyed) return
        val restored = fm.fragments.filter { it.tag?.startsWith(TAG_PREFIX) == true }
        if (restored.isEmpty()) return
        val keep = mutableListOf<Entry>()
        for (f in restored) {
            val i = keep.size
            val d = (f as? DestinationFragment)?.destinationOrNull
            if (f is DestinationFragment && d != null && i < stack.size && stack[i] == d) {
                keep += Entry(d, f.tag!!, f)
            } else {
                break
            }
        }
        val tx = fm.beginTransaction().setReorderingAllowed(true)
        restored.filter { f -> keep.none { it.fragment === f } }.forEach {
            Timber.d("Dropping restored page %s", it.tag)
            it.tag?.let(NavHostState::unregister)
            tx.remove(it)
        }
        keep.forEachIndexed { i, e -> if (i < keep.lastIndex) tx.hide(e.fragment) else tx.show(e.fragment) }
        tx.commitNowAllowingStateLoss()
        entries.clear()
        entries.addAll(keep)
        Timber.d("Kept %s restored pages", keep.size)
    }

    /** Follow [stack]; empty stacks (a caller's clear() before addAll()) are ignored */
    fun apply(stack: List<Destination>) {
        if (!active || stack.isEmpty() || fm.isDestroyed) return
        if (applying) {
            pendingStack = stack
            return
        }
        var next: List<Destination>? = stack
        applying = true
        try {
            while (next != null) {
                val current = next
                next = null
                applyNow(current)
                if (!active || fm.isDestroyed) {
                    pendingStack = null
                    break
                }
                next = pendingStack
                pendingStack = null
            }
        } finally {
            applying = false
        }
    }

    private fun applyNow(stack: List<Destination>) {
        if (!active || stack.isEmpty() || fm.isDestroyed) return
        val old = entries.map { it.destination }
        if (old == stack) return
        var common = 0
        while (common < old.size && common < stack.size && old[common] == stack[common]) common++
        val pop = old.isNotEmpty() && stack.size < old.size && common == stack.size
        val focusInMenu = callbacks.menuHasFocus()
        val oldTop = entries.lastOrNull()
        val removed = entries.subList(common, entries.size).toList()
        val focusInRemoved = removed.any { it.fragment.view?.hasFocus() == true }
        val focusInOldTop = oldTop?.fragment?.view?.hasFocus() == true
        val added = mutableListOf<Entry>()
        val tx = fm.beginTransaction().setReorderingAllowed(true)
        pendingFocus = null
        removed.forEach { it.fragment.isTopScreen = false }

        // Keep the verified adult drawer shells this box has memory for, and 1 adult streaming collection +
        // 1 adult movie detail shell (only one of them on a 2 GB box) off-stack (INVISIBLE, focus-blocked). Any session/policy/style
        // mismatch, Home reload, or full-screen navigation evicts immediately.
        val sameHome = common == 1 && stack.first() is Destination.Home
        val now = SystemClock.elapsedRealtime()
        val evictAll = common == 0 || stack.last().fullScreen
        val candidateOutgoing = removed.singleOrNull()?.takeIf { !evictAll }
        val outgoing =
            candidateOutgoing?.takeIf {
                (sameHome && reusableFromMenu(it)) || (pop && reusableOnPop(it))
            }

        var reopening: Entry? = null
        if (!pop && !evictAll && stack.size - common == 1) {
            val target = stack.last()
            if (sameHome && stack.size == 2) {
                val cachedDrawer = drawerPool[target]
                if (cachedDrawer != null &&
                    isFresh(cachedDrawer, now) &&
                    cachedDrawer.fragment.isHidden &&
                    reusableFromMenu(cachedDrawer) &&
                    cachedDrawer.fragment.pageStyle == callbacks.pageStyle(stack, target)
                ) {
                    drawerPool.remove(target)
                    reopening = cachedDrawer
                }
            }
            if (reopening == null && target is Destination.MediaItem) {
                val slot =
                    when (target.type) {
                        BaseItemKind.BOX_SET -> retainedCollection
                        BaseItemKind.MOVIE -> retainedMovie
                        else -> null
                    }
                if (slot != null &&
                    slot.destination == target &&
                    isFresh(slot, now) &&
                    slot.fragment.isHidden &&
                    reusableOnPop(slot) &&
                    slot.fragment.pageStyle == callbacks.pageStyle(stack, target) &&
                    slot.fragment.preparePopReopen(target)
                ) {
                    if (target.type == BaseItemKind.BOX_SET) retainedCollection = null else retainedMovie = null
                    slot.fragment.destinationOrNull = target
                    NavHostState.register(slot.key, target)
                    reopening = slot
                }
            }
        }

        val outgoingDetail =
            outgoing?.retentionKind?.takeIf { it == RetentionKind.COLLECTION_DETAIL || it == RetentionKind.MOVIE_DETAIL }
        val oneDetailOnly = outgoingDetail != null && memory.detailPages < 2
        val evicted = mutableListOf<Entry>()
        if (evictAll) {
            evicted.addAll(takeAllRetained())
        } else {
            val targetLast = stack.last()
            val drawerIt = drawerPool.entries.iterator()
            while (drawerIt.hasNext()) {
                val entry = drawerIt.next().value
                if (!isFresh(entry, now) ||
                    !entry.fragment.isAdded ||
                    entry.session != callbacks.menuSession(entry.destination) ||
                    !callbacks.mayOpen(entry.destination) ||
                    entry.destination == targetLast
                ) {
                    drawerIt.remove()
                    evicted += entry
                }
            }
            retainedCollection?.let { entry ->
                if (!isFresh(entry, now) ||
                    !entry.fragment.isAdded ||
                    entry.session != callbacks.adultSession(entry.destination) ||
                    !callbacks.mayOpen(entry.destination) ||
                    entry.destination == targetLast ||
                    outgoingDetail == RetentionKind.COLLECTION_DETAIL ||
                    oneDetailOnly
                ) {
                    retainedCollection = null
                    evicted += entry
                }
            }
            retainedMovie?.let { entry ->
                if (!isFresh(entry, now) ||
                    !entry.fragment.isAdded ||
                    entry.session != callbacks.adultSession(entry.destination) ||
                    !callbacks.mayOpen(entry.destination) ||
                    entry.destination == targetLast ||
                    outgoingDetail == RetentionKind.MOVIE_DETAIL ||
                    oneDetailOnly
                ) {
                    retainedMovie = null
                    evicted += entry
                }
            }
            if (outgoing != null && outgoing.retentionKind == RetentionKind.DRAWER) {
                drawerPool.remove(outgoing.destination)?.let { evicted += it }
                while (drawerPool.size >= memory.drawerPages && drawerPool.isNotEmpty()) {
                    val eldest = drawerPool.entries.iterator().next()
                    evicted += eldest.value
                    drawerPool.remove(eldest.key)
                }
            }
        }
        evicted.forEach { entry ->
            entry.fragment.view?.let(container::clearKeepInvisible)
            tx.remove(entry.fragment)
        }

        val popTargetIsHome = pop && entries[common - 1].destination is Destination.Home
        if (pop) {
            if (!popTargetIsHome && outgoing == null) {
                tx.setCustomAnimations(0, R.animator.lb_shell_page_exit)
            }
        } else if (oldTop != null && reopening == null) {
            if (outgoing != null) {
                tx.setCustomAnimations(R.animator.lb_shell_page_enter, 0)
            } else {
                tx.setCustomAnimations(R.animator.lb_shell_page_enter, R.animator.lb_shell_page_hold)
            }
        }

        if (outgoing != null) {
            outgoing.fragment.focusToRestore = null
            outgoing.fragment.backdropToRestore =
                callbacks.currentBackdrop().takeIf { it != BackdropResult.NONE }
            if (outgoing.retentionKind == RetentionKind.DRAWER) {
                outgoing.fragment.onKeptFromMenu()
                drawerPool[outgoing.destination] = outgoing
            } else {
                outgoing.fragment.onKeptOnPop()
                if (outgoing.retentionKind == RetentionKind.COLLECTION_DETAIL) {
                    retainedCollection = outgoing
                } else {
                    retainedMovie = outgoing
                }
            }
            blockFocus(outgoing)
            outgoing.fragment.view?.let(container::keepInvisibleOnHide)
            outgoing.hiddenAt = now
            tx.hide(outgoing.fragment)
        }

        val discarded = if (outgoing == null) removed else emptyList()
        if (pop) {
            discarded.forEach {
                it.fragment.view?.let(container::clearKeepInvisible)
                tx.remove(it.fragment)
            }
            val targetEntry = entries[common - 1]
            targetEntry.fragment.view?.let { page ->
                container.clearKeepInvisible(page)
                restoreFocusability(targetEntry, page)
            }
            tx.show(targetEntry.fragment)
        } else {
            discarded.forEach {
                it.fragment.view?.let(container::clearKeepInvisible)
                tx.remove(it.fragment)
            }
            if (removed.isEmpty() && oldTop != null) {
                // What to restore when this page is shown again: taken now, because when the page above is removed
                // later, Android moves focus into this page by itself and that would overwrite lastFocused
                oldTop.fragment.focusToRestore = oldTop.fragment.lastFocused
                oldTop.fragment.backdropToRestore = callbacks.currentBackdrop()
                blockFocus(oldTop)
                oldTop.fragment.view?.let { page ->
                    if (page.isLaidOut || page.visibility == View.VISIBLE) container.keepInvisibleOnHide(page)
                }
                tx.hide(oldTop.fragment)
            }
            for (i in common until stack.size) {
                val entry = if (i == stack.lastIndex && reopening != null) reopening else create(stack, i)
                if (entry === reopening) {
                    val page = entry.fragment.requireView()
                    container.clearKeepInvisible(page)
                    restoreFocusability(entry, page)
                    callbacks.layoutPage(entry.fragment, page)
                    tx.show(entry.fragment)
                } else {
                    tx.add(container.id, entry.fragment, entry.key)
                }
                if (i < stack.lastIndex) tx.hide(entry.fragment)
                added += entry
            }
        }
        entries.subList(common, entries.size).clear()
        entries.addAll(added)
        entries.forEachIndexed { i, e -> e.fragment.isTopScreen = i == entries.lastIndex }
        tx.commitNowAllowingStateLoss()

        // Ensure kept/under-stack pages stay INVISIBLE (not GONE) so returning skips measure+layout.
        outgoing?.fragment?.view?.let { if (outgoing.fragment.isHidden && it.visibility == View.GONE) it.visibility = View.INVISIBLE }
        if (!pop && removed.isEmpty() && oldTop != null && oldTop.fragment.isHidden) {
            oldTop.fragment.view?.let { if (it.visibility == View.GONE) it.visibility = View.INVISIBLE }
        }
        // A retained or popped-to view may still carry an old animator's alpha.
        if (reopening != null || pop) {
            entries
                .lastOrNull()
                ?.fragment
                ?.view
                ?.alpha = 1f
        }

        val trip = NavTiming.current()
        entries.lastOrNull()?.fragment?.view?.doOnPreDraw {
            NavTiming.destinationFrame(it, trip)
        }
        discarded.forEach { NavHostState.unregister(it.key) }
        evicted.forEach { NavHostState.unregister(it.key) }
        if (reopening != null) {
            if (reopening.retentionKind == RetentionKind.DRAWER) {
                NavTiming.mark("library reused", trip, once = true)
            } else {
                NavTiming.mark("detail reused", trip, once = true)
            }
        }
        scheduleExpiry()

        val newTop = entries.last()
        callbacks.onTopChanged(newTop.fragment, pop)
        val savedBackdrop =
            newTop.fragment.backdropToRestore.takeIf {
                pop || (reopening != null && it != null && it != BackdropResult.NONE)
            }
        newTop.fragment.backdropToRestore = null
        if (savedBackdrop != null) {
            // Back to a covered page or returning to a retained page that had a backdrop
            callbacks.restoreBackdrop(savedBackdrop)
        } else if (callbacks.mayOpen(newTop.destination) && clearsBackdrop(newTop.destination)) {
            if (reopening == null || (newTop.fragment.view?.hasFocus() != true && callbacks.currentBackdrop() != BackdropResult.NONE)) {
                callbacks.clearBackdrop()
            }
        }
        // Focus: a page reached from the menu takes focus itself once it can (the menu keeps it meanwhile); going back
        // with focus in the menu leaves it there; otherwise the new page takes it, or it waits on the sink
        val parkIfNone = !focusInMenu && (focusInRemoved || focusInOldTop || container.parked || !container.hasFocus())
        if (pop) {
            if (!focusInMenu) focusTop(newTop.fragment, restoring = true, park = true)
        } else {
            focusTop(newTop.fragment, restoring = false, park = parkIfNone)
        }
    }

    private fun create(
        stack: List<Destination>,
        index: Int,
    ): Entry {
        val destination = stack[index]
        val key = TAG_PREFIX + UUID.randomUUID()
        val preferences = callbacks.preferences
        val allowed = callbacks.mayOpen(destination)
        val fragment =
            when {
                !allowed -> BlankScreenFragment()
                preferences == null -> UnsupportedScreenFragment()
                else -> createScreen(destination, preferences) ?: UnsupportedScreenFragment()
            }
        fragment.destinationOrNull = destination
        fragment.arguments = (fragment.arguments ?: Bundle()).apply { putString(DestinationFragment.ARG_DESTINATION_KEY, key) }
        NavHostState.register(key, destination)
        fragment.pageStyle = callbacks.pageStyle(stack, destination)
        if (!allowed) container.post { callbacks.onBlocked(destination) }

        var scope: MenuSession? = null
        var retentionKind = RetentionKind.NONE
        if (allowed && keepLibrary) {
            if (index == 1 && stack.firstOrNull() is Destination.Home && isRetainableDrawerDestination(destination)) {
                scope = callbacks.menuSession(destination)
                if (scope != null) retentionKind = RetentionKind.DRAWER
            }
            if (scope == null && index >= 1 && destination is Destination.MediaItem) {
                when (destination.type) {
                    BaseItemKind.BOX_SET -> {
                        scope = callbacks.adultSession(destination)
                        if (scope != null) retentionKind = RetentionKind.COLLECTION_DETAIL
                    }

                    BaseItemKind.MOVIE -> {
                        scope = callbacks.adultSession(destination)
                        if (scope != null) retentionKind = RetentionKind.MOVIE_DETAIL
                    }

                    else -> {}
                }
            }
        }
        return Entry(destination, key, fragment, scope, retentionKind)
    }

    /** Recompute every page's style (side menu items or Home settings changed) */
    fun refreshStyles() {
        if (entries.isEmpty()) return
        val stack = entries.map { it.destination }
        entries.forEach { it.fragment.pageStyle = callbacks.pageStyle(stack, it.destination) }
    }

    /** Give the top page focus: [DestinationFragment.onScreenFocus], or the sink when it has nothing yet */
    fun focusTop(
        fragment: DestinationFragment,
        restoring: Boolean,
        park: Boolean,
    ) {
        val view = fragment.view
        if (view == null || !view.isAttachedToWindow || !fragment.isResumed) {
            pendingFocus = fragment
            pendingRestoring = restoring
            pendingPark = park
            return
        }
        fragment.onScreenFocus(restoring)
        if (park && !view.hasFocus()) container.park()
    }

    /** Remember the focused view of the page holding [focused] (restored when the page above it is popped) */
    fun onFocusChanged(focused: View?) {
        if (focused == null) return
        for (e in entries) {
            val v = e.fragment.view ?: continue
            if (isDescendant(focused, v)) {
                e.fragment.lastFocused = focused
                return
            }
        }
    }

    /** Whether [view] is inside the top page */
    fun inTopPage(view: View?): Boolean {
        val v = top?.view ?: return false
        return view != null && isDescendant(view, v)
    }

    /**
     * The app layer was asked for focus (eg the focused view went away): the top page first (its last focused view),
     * then the sink
     */
    fun requestFocusForLayer(
        direction: Int,
        rect: Rect?,
    ): Boolean {
        val f = top
        val v = f?.view
        if (f != null && v != null && v.isShown) {
            f.onScreenFocus(restoring = true)
            if (v.hasFocus()) return true
        }
        return container.park()
    }

    companion object {
        const val TAG_PREFIX = "lb_page:"
        private const val KEEP_COLLECTION_MS = 60_000L
        private const val KEEP_MOVIE_MS = 30_000L

        fun isDescendant(
            view: View,
            ancestor: View,
        ): Boolean {
            var v: View? = view
            while (v != null) {
                if (v === ancestor) return true
                v = v.parent as? View
            }
            return false
        }

        /**
         * Pages that clear the shared backdrop when they show (the old DestinationContent's `onClearBackdrop` calls):
         * full-screen pages, collections, playlists, libraries, people, photo albums, grids, Watchlist, Search and
         * Requests
         */
        fun clearsBackdrop(destination: Destination): Boolean =
            destination.fullScreen ||
                when (destination) {
                    is Destination.MediaItem -> {
                        destination.type in
                            setOf(
                                BaseItemKind.BOX_SET,
                                BaseItemKind.PLAYLIST,
                                BaseItemKind.COLLECTION_FOLDER,
                                BaseItemKind.FOLDER,
                                BaseItemKind.USER_VIEW,
                                BaseItemKind.PERSON,
                                BaseItemKind.PHOTO_ALBUM,
                            )
                    }

                    is Destination.FilteredCollection,
                    is Destination.MoreHomeRow,
                    is Destination.ItemGrid<*>,
                    Destination.Favorites,
                    is Destination.Search,
                    is Destination.Discover,
                    is Destination.DiscoverMoreResult,
                    -> {
                        true
                    }

                    is Destination.DiscoveredItem -> {
                        destination.item.type == SeerrItemType.PERSON
                    }

                    else -> {
                        false
                    }
                }
    }
}
