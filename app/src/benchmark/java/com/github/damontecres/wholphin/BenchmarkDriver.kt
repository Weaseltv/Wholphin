package com.github.damontecres.wholphin

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.leanback.detail.CollectionDetailsFragment
import com.github.damontecres.wholphin.leanback.setup.UserListFragment
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.shell.RailRow
import com.github.damontecres.wholphin.leanback.shell.SideMenuView
import com.github.damontecres.wholphin.leanback.widget.card.CardFrameView
import com.github.damontecres.wholphin.leanback.widget.control.AppButton
import com.github.damontecres.wholphin.leanback.widget.control.SearchEditTextBox
import com.github.damontecres.wholphin.services.PerfFeatures
import com.github.damontecres.wholphin.services.PerfTrace
import com.github.damontecres.wholphin.services.SetupDestination
import com.github.damontecres.wholphin.ui.components.CollectionFolderViewModel
import com.github.damontecres.wholphin.ui.components.StreamingTypeFilters
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewModel
import com.github.damontecres.wholphin.ui.main.HomeViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.setup.SwitchUserViewModel
import com.github.damontecres.wholphin.util.HomeRowLoadingState
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.successValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Non-exported initializer, present only in the opt-in benchmark source set. */
class BenchmarkDriver :
    ContentProvider(),
    Application.ActivityLifecycleCallbacks {
    override fun onCreate(): Boolean {
        val app = requireNotNull(context).applicationContext as Application
        if (Build.HARDWARE in setOf("ranchu", "goldfish") &&
            app.packageName == "tv.theweasel.weaselplex.benchmark" &&
            BuildConfig.DEFAULT_SERVER_URL == "http://127.0.0.1:18196" &&
            BuildConfig.DEFAULT_SEERR_URL == "http://127.0.0.1:18555"
        ) {
            app.registerActivityLifecycleCallbacks(this)
        }
        return true
    }

    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        if (activity !is MainActivity || savedInstanceState != null) return
        val intent = activity.intent
        val token = intent.getStringExtra("sample")?.takeIf { it.matches(Regex("[a-f0-9]{16}")) } ?: return
        val route = intent.getStringExtra("route") ?: return
        val mode = intent.getStringExtra("mode") ?: return
        val profile = intent.getStringExtra("profile") ?: return
        PerfTrace.controlServiceCache = route == "streaming" || route == "filters" || route.startsWith("drawer_")
        activity.lifecycleScope.launch {
            // The callback runs inside super.onCreate, before the shell exists.
            delay(1)
            val disabled = BuildConfig.PERF_DISABLED.ifEmpty { "none" }
            val compilation = if (BuildConfig.DEBUG) "debug" else "optimized"
            Log.i("WPBench", "$token started version=${BuildConfig.VERSION_CODE} disabled=$disabled compilation=$compilation")
            runCatching { Trial(activity, route, intent.getStringExtra("membership") ?: "same").run(mode, profile) }
                .onSuccess { Log.i("WPBench", "$token ready") }
                .onFailure { Log.e("WPBench", "$token failed") }
        }
    }

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/** Drive the actual chooser, shell, filters and search field. No session or model is injected. */
private class Trial(
    private val activity: MainActivity,
    private val route: String,
    private val membership: String,
) {
    private val nav get() = activity.navigationManager
    private val setup get() = activity.setupNavigationManager
    private val fragments get() = activity.supportFragmentManager.fragments
    private val session get() = (setup.backStack.last() as? SetupDestination.AppContent)?.current
    private val focus get() = activity.currentFocus?.takeIf { it.usable() && activity.hasWindowFocus() }
    private val page get() =
        fragments.filterIsInstance<DestinationFragment>().lastOrNull {
            it.destinationOrNull == nav.backStack.last() && it.isVisible
        }
    private val views get() = (page?.view as? ViewGroup)?.descendants.orEmpty()

    private fun View.usable() = isShown && isEnabled && isLaidOut && width > 0 && height > 0

    private suspend fun await(condition: () -> Boolean) {
        while (!condition()) delay(16)
    }

    private suspend fun chooser(): SwitchUserViewModel {
        var model: SwitchUserViewModel? = null
        await {
            val fragment = fragments.filterIsInstance<UserListFragment>().singleOrNull() ?: return@await false
            if (!fragment.isResumed || !fragment.isVisible) return@await false
            model = ViewModelProvider(fragment)[SwitchUserViewModel::class.java]
            val state = requireNotNull(model).state.value
            state.loading == LoadingState.Success && !state.serverVersionPending &&
                state.users.any { it.user.name == "Fixture Viewer" } && activity.hasWindowFocus() &&
                (fragment.view as? ViewGroup)?.descendants?.any {
                    it.usable() && it.isClickable && it.contentDescription == "Fixture Viewer"
                } == true
        }
        return requireNotNull(model).also { check(it.server.url == BuildConfig.DEFAULT_SERVER_URL) }
    }

    private fun card(prefix: String): Boolean {
        val frame = focus as? CardFrameView ?: return false
        return frame.isClickable && frame.contentDescription?.startsWith(prefix) == true &&
            page?.view?.findFocus() === frame
    }

    private suspend fun home(restricted: Boolean) {
        val expected = UUID(0, if (restricted) 2L else 1L)
        await {
            val user = session?.user ?: return@await false
            user.id == expected && user.policyState == (if (restricted) PolicyState.KID else PolicyState.ADULT) &&
                nav.backStack.last() is Destination.Home &&
                (card(if (restricted) "Junior " else "Orbit ") || (!restricted && card("Netflix")))
        }
    }

    suspend fun run(
        mode: String,
        profile: String,
    ) {
        if (profile == "switched") {
            switchProfile(mode)
            PerfTrace.stage("sample_ready")
            return
        }
        if (mode != "restore") {
            val vm = chooser()
            if (route == "chooser") return
            activity.whatsNewService.dismiss()
            activity.coachMarkTour.end()
            vm.initiateQuickConnect(vm.server, null)
        }
        home(profile == "restricted")
        if (mode == "prime") {
            // Let the real asynchronous writer commit before Python stops the process.
            val directory = if (profile == "restricted") "kid-home" else "saved-home"
            awaitWrite(directory)
        }
        if (route.startsWith("drawer_")) {
            val selected = route.removePrefix("drawer_")
            if (mode == "warm") {
                clickLibrary(selected, measuring = false)
                if (selected == "collections") {
                    nav.goBack()
                    home(false)
                } else {
                    clickLibrary(if (selected == "movies") "shows" else "movies", measuring = false)
                }
            }
            clickLibrary(selected, measuring = true)
        } else if (route == "home") {
            if (mode == "warm") {
                PerfTrace.begin("benchmark_home")
                nav.reloadHome()
                await { PerfTrace.homeFocused }
                home(profile == "restricted")
            }
        } else {
            if (mode == "warm") {
                visit()
                nav.goBack()
                home(profile == "restricted")
            }
            visit()
        }
        PerfTrace.stage("sample_ready")
        if (mode == "prime" && route in setOf("streaming", "filters")) awaitWrite("streaming-collections")
        if (mode == "prime" && route in setOf("search", "empty")) awaitWrite("search-index")
    }

    private suspend fun switchProfile(mode: String) {
        val vm = chooser()
        if (mode == "prime") {
            activity.whatsNewService.dismiss()
            activity.coachMarkTour.end()
            // Both accounts must be real saved chooser rows. Finish as the adult.
            vm.initiateQuickConnect(vm.server, null)
            home(true)
            setup.navigateTo(SetupDestination.UserList(requireNotNull(session).server))
            val next = chooser()
            next.initiateQuickConnect(next.server, null)
            home(false)
            return
        }
        check(mode == "restore")
        val saved =
            vm.state.value.users
                .filter { it.known && !it.user.accessToken.isNullOrEmpty() }
        check(saved.map { it.user.id }.toSet() == setOf(UUID(0, 1), UUID(0, 2)))
        val junior = saved.single { it.user.id == UUID(0, 2) }.user
        val chooser = fragments.filterIsInstance<UserListFragment>().single().requireView() as ViewGroup

        fun tile() =
            chooser.descendants.firstOrNull {
                it.usable() && it.isClickable && it.contentDescription == junior.name
            }
        await { tile() != null }
        val target = requireNotNull(tile())
        check(target.requestFocus())
        PerfTrace.begin("benchmark_switch")
        check(target.performClick())
        home(true)
    }

    private suspend fun awaitWrite(directory: String) =
        withContext(Dispatchers.IO) {
            val dir = activity.cacheDir.resolve(directory)
            while (dir.listFiles()?.none { it.name.endsWith(".json") && '_' in it.name } != false) delay(100)
        }

    private suspend fun serviceTile(): Destination.MediaItem {
        val model = ViewModelProvider(requireNotNull(page))[HomeViewModel::class.java]

        fun service() =
            model.shown.value.homeRows
                .asSequence()
                .filterIsInstance<HomeRowLoadingState.Success>()
                .flatMap { it.items.asSequence() }
                .filterNotNull()
                .firstOrNull { it.id == UUID(0, 20) && it.type == BaseItemKind.BOX_SET }
        await { model.canShow(model.shown.value) && service() != null }
        return Destination.MediaItem(requireNotNull(service()))
    }

    /** Exercise the menu's own click listener. Leave focus on the chosen row until the page takes it. */
    private suspend fun clickLibrary(
        library: String,
        measuring: Boolean,
    ) {
        val (label, folder, prefix) =
            when (library) {
                "movies" -> Triple("Movies", 11L, "Orbit Movie ")
                "shows" -> Triple("TV Shows", 12L, "Orbit Series ")
                "collections" -> Triple("Collections", 10L, "Spotlight ")
                else -> error("Unknown test library")
            }
        val root = activity.window.decorView as ViewGroup
        val menu = root.descendants.filterIsInstance<SideMenuView>().single { it.isShown }

        fun row() =
            menu.descendants.filterIsInstance<RailRow>().firstOrNull { candidate ->
                candidate.usable() && candidate.isClickable &&
                    candidate.descendants.any {
                        it is TextView && it.text.toString() == label
                    }
            }
        await { row() != null }
        val target = requireNotNull(row())
        check(target.requestFocus())
        await { focus !== target || (menu.isOpen && menu.openFraction >= .999f) }
        check(focus === target)
        PerfTrace.begin(if (measuring) "benchmark_$route" else "drawer_prime_$library")
        check(target.performClick())
        check((nav.backStack.last() as? Destination.MediaItem)?.itemId == UUID(0, folder))
        PerfTrace.stage("drawer_clicked")
        await { card(prefix) }
        if (library == "collections") verifyCollections()
        // A matching card in the outgoing page or the drawer itself cannot end this action.
        check(nav.backStack.size == 2 && !menu.hasFocus())
    }

    private suspend fun visit() {
        val dest =
            when (route) {
                "collections" -> Destination.MediaItem(UUID(0, 10), BaseItemKind.COLLECTION_FOLDER, CollectionType.BOXSETS)
                "movies" -> Destination.MediaItem(UUID(0, 11), BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
                "shows" -> Destination.MediaItem(UUID(0, 12), BaseItemKind.COLLECTION_FOLDER, CollectionType.TVSHOWS)
                "details" -> Destination.MediaItem(UUID(0, 1000), BaseItemKind.MOVIE)
                "streaming", "filters" -> serviceTile()
                "search", "empty" -> Destination.Search()
                "requests" -> Destination.Discover()
                else -> error("Unknown route")
            }
        if (route == "streaming" || route == "filters") {
            streaming(dest as Destination.MediaItem)
            return
        }
        PerfTrace.begin("benchmark_$route")
        nav.navigateTo(dest)
        when (route) {
            "collections" -> {
                await { card("Spotlight ") }
                verifyCollections()
            }

            "movies" -> {
                await { card("Orbit Movie ") }
            }

            "shows" -> {
                await { card("Orbit Series ") }
            }

            "details" -> {
                await {
                    if (!PerfTrace.detailsVerified) return@await false
                    val button = focus as? AppButton
                    button != null && button.isClickable &&
                        button.labelView.text
                            .toString()
                            .equals(activity.getString(R.string.play), true)
                }
            }

            "requests" -> {
                await {
                    val state = activity.requestStatusRepository.state.value
                    state.connected && state.syncComplete &&
                        views.any { it is TextView && it.usable() && it.text == "NOTHING REQUESTED YET" }
                }
            }

            "search", "empty" -> {
                await { views.any { it is SearchEditTextBox && it.usable() } }
                val field = views.filterIsInstance<SearchEditTextBox>().first { it.usable() }
                PerfTrace.begin("benchmark_edit")
                field.editText.setText(if (route == "empty") "MissingTitle" else "Orbit")
                val marker = if (route == "empty") "search_empty" else "search_result"
                await {
                    if (PerfTrace.searchResult != marker) return@await false
                    if (route == "empty") {
                        val expected = activity.getString(R.string.no_results_for, "“MissingTitle”")
                        views.any { it is TextView && it.usable() && it.text.toString() == expected }
                    } else {
                        views.any {
                            it is CardFrameView && it.usable() && it.isClickable &&
                                it.contentDescription?.startsWith("Orbit ") == true
                        }
                    }
                }
            }
        }
    }

    // Keep the first focused card as the endpoint. Don't prime a warm visit by backing out
    // of a partial list, or accept a sample with a moved focus or a missing tail.
    private suspend fun verifyCollections() {
        check(card("Spotlight 100"))
        val state = ViewModelProvider(requireNotNull(page))[CollectionFolderViewModel::class.java].state
        val first = state.value
        val expected = (100L..179L).map { UUID(0, it) } + UUID(0, 20L)
        if (first.openingGroup) {
            check(first.items.successValue?.map { it?.id } == expected.take(40))
            PerfTrace.stage("collections_prefix_verified")
        }
        await { !state.value.openingGroup }
        check(
            state.value.items.successValue
                ?.map { it?.id } == expected,
        )
        await { views.any { it is TextView && it.usable() && it.text.toString() == "1 / ${expected.size}" } }
        check(card("Spotlight 100"))
        PerfTrace.stage("collections_verified")
    }

    private suspend fun streaming(dest: Destination.MediaItem) {
        val home = ViewModelProvider(requireNotNull(page))[HomeViewModel::class.java]
        val shown = home.shown.value
        val first = AtomicReference<List<BaseItem?>?>()
        // The published lists are immutable. Capture the reference synchronously so that
        // a stale first list cannot be hidden by StateFlow conflation or a later rebind.
        PerfTrace.streamingPublication = { published -> first.compareAndSet(null, published) }
        try {
            PerfTrace.begin("benchmark_$route")
            val startedAtClick = home.openCollection(shown, dest)
            check(startedAtClick == PerfFeatures.streaming) { "Unexpected tile validation path" }
            await { first.get() != null }
        } finally {
            PerfTrace.streamingPublication = null
        }
        val expected =
            when (membership) {
                "same" -> "Orbit Movie 1000"
                "added", "swapped" -> "Orbit Series 3296"
                "removed", "restricted" -> "Orbit Movie 1001"
                else -> error("Unknown fixture")
            }
        await {
            PerfTrace.streamingDrawn && page is CollectionDetailsFragment &&
                views.any {
                    it is CardFrameView && it.usable() && it.isClickable && it.isFocusable &&
                        it.contentDescription == expected
                }
        }
        val ids =
            buildList {
                if (membership == "added" || membership == "swapped") add(3296)
                if (membership == "same" || membership == "added") add(1000)
                addAll(1001..3295)
            }
        val published = requireNotNull(first.get())
        check(published.size == ids.size && ids.indices.all { published[it]?.id == UUID(0, ids[it].toLong()) })
        PerfTrace.stage("first_membership_verified")
        if (route == "filters") filters()
    }

    private suspend fun filters() {
        val state = ViewModelProvider(requireNotNull(page))[CollectionViewModel::class.java].state
        await { state.value.items.size == 2296 }
        for ((index, count) in listOf(1 to 1737, 2 to 559, 0 to 2296)) {
            val option = StreamingTypeFilters[index]
            val button =
                views.filterIsInstance<AppButton>().first {
                    it.usable() &&
                        it.labelView.text
                            .toString()
                            .equals(activity.getString(option.title), true)
                }
            check(button.requestFocus())
            PerfTrace.begin("benchmark_filter_$index", expectedStreamingCount = count)
            check(button.performClick())
            await {
                if (!PerfTrace.streamingDrawn) return@await false
                val current = state.value
                val expected = if (index == 2) "Orbit Series 2737" else "Orbit Movie 1000"
                val types = option.types
                current.itemFilter.includeItemTypes == types && current.items.size == count &&
                    current.items.first()?.headerTitle == expected &&
                    current.items.all { it != null && (types == null || it.type in types) } &&
                    (button.hasFocus() || card("Orbit ")) &&
                    views.any {
                        it is CardFrameView && it.usable() && it.isClickable && it.isFocusable &&
                            it.contentDescription == expected
                    }
            }
            PerfTrace.stage("filter_ready")
        }
    }
}
