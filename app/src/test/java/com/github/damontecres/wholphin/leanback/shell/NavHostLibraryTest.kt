package com.github.damontecres.wholphin.leanback.shell

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.fragment.app.FragmentActivity
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.BackdropResult
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.util.DeviceMemory
import io.mockk.mockk
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.UserPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NavHostLibraryTest {
    class Library : DestinationFragment() {
        var ready = true
        var entries = 0
        var keptFromMenu = 0

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ) = Button(requireContext()).apply { isFocusableInTouchMode = true }

        override fun canReuseFromMenu() = ready

        override fun onKeptFromMenu() {
            keptFromMenu++
        }

        override fun onScreenFocus(restoring: Boolean) {
            if (!restoring) entries++
            requireView().requestFocus()
        }
    }

    class PopRetainedDetail : DestinationFragment() {
        var ready = true
        var reopenAllowed = true
        var keptOnPop = 0
        var prepared = 0

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ) = Button(requireContext()).apply { isFocusableInTouchMode = true }

        override fun canReuseOnPop() = ready

        override fun onKeptOnPop() {
            keptOnPop++
        }

        override fun preparePopReopen(destination: Destination): Boolean {
            prepared++
            return reopenAllowed
        }

        override fun onScreenFocus(restoring: Boolean) {
            requireView().requestFocus()
        }
    }

    private val home = Destination.Home()
    private val movies = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
    private val shows = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.TVSHOWS)
    private val collection = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.BOX_SET)
    private val movie = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.MOVIE)
    private val main = shadowOf(Looper.getMainLooper())
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    private lateinit var host: NavHost
    private val prefs = UserPreferences(AppPreferences.getDefaultInstance(), null)
    private var session: NavHost.MenuSession? = NavHost.MenuSession(5, 1, mockk<UserPolicy>(), prefs)
    private var menuOnlyCollections = false

    @Before
    fun setup() {
        controller.setup()
        start(DeviceMemory.ROOMY)
    }

    /** Replaces the host with one for a box of [memory] */
    private fun restart(memory: DeviceMemory) {
        host.deactivate()
        start(memory)
    }

    private fun start(memory: DeviceMemory) {
        val activity = controller.get()
        val container = PageContainer(activity)
        activity.setContentView(container)
        val callback =
            object : NavHost.Callbacks {
                override val preferences = prefs

                override fun menuSession(destination: Destination): NavHost.MenuSession? =
                    if (menuOnlyCollections && destination is Destination.MediaItem &&
                        (destination.type == BaseItemKind.BOX_SET || destination.type == BaseItemKind.MOVIE)
                    ) {
                        null
                    } else {
                        session
                    }

                override fun adultSession(destination: Destination): NavHost.MenuSession? = session

                override fun pageStyle(
                    stack: List<Destination>,
                    destination: Destination,
                ) = PageStyle()

                override fun mayOpen(destination: Destination) = true

                override fun onBlocked(destination: Destination) = error("Unexpected navigation")

                override fun clearBackdrop() {}

                override fun currentBackdrop() = BackdropResult.NONE

                override fun restoreBackdrop(backdrop: BackdropResult) {}

                override fun menuHasFocus() = false

                override fun onTopChanged(
                    top: DestinationFragment,
                    pop: Boolean,
                ) {}

                override fun layoutPage(
                    fragment: DestinationFragment,
                    view: View,
                ) {}
            }
        host =
            NavHost(activity.supportFragmentManager, container, callback, memory) { destination, _ ->
                if (destination is Destination.MediaItem &&
                    (destination.type == BaseItemKind.BOX_SET || destination.type == BaseItemKind.MOVIE)
                ) {
                    PopRetainedDetail()
                } else {
                    Library()
                }
            }
        host.activate(listOf(home))
        advance()
    }

    @After
    fun finish() {
        host.deactivate()
        controller.pause().stop().destroy()
    }

    private fun advance() = main.idleFor(Duration.ofMillis(250))

    private fun open(destination: Destination): Library {
        host.apply(listOf(home, destination))
        advance()
        return host.top as Library
    }

    @Test
    fun drawerSwitchReusesMultiSlotPoolAndKeepsHiddenViewsInvisible() {
        val first = open(movies)
        val second = open(shows)
        assertTrue(first.isHidden)
        assertEquals(View.INVISIBLE, first.requireView().visibility)
        assertFalse(first.isTopScreen)
        assertFalse(first.requireView().hasFocus())
        assertEquals(listOf(home, shows), host.destinations)
        assertSame(first, open(movies))
        assertEquals(View.VISIBLE, first.requireView().visibility)
        assertTrue(first.requireView().hasFocus())
        assertEquals(2, first.entries)
        assertSame(second, open(shows))

        // Back to Home keeps both drawer shells in the 6-slot LRU pool
        host.apply(listOf(home))
        advance()
        assertEquals(listOf(home), host.destinations)
        assertTrue(first.isAdded)
        assertTrue(second.isAdded)
        assertSame(second, open(shows))
        assertSame(first, open(movies))

        // Watchlist and Discover (without focusRequestId) are also retained
        val watchlist = open(Destination.Favorites)
        val requests = open(Destination.Discover())
        assertSame(watchlist, open(Destination.Favorites))
        assertSame(requests, open(Destination.Discover()))

        // Explicit discard removes all retained off-stack shells and cleans NavHostState
        host.apply(listOf(home))
        val firstKey = first.requireArguments().getString(DestinationFragment.ARG_DESTINATION_KEY)!!
        host.discardLibrary()
        assertFalse(first.isAdded)
        assertFalse(NavHostState.has(firstKey))
        assertEquals(listOf(host.top), controller.get().supportFragmentManager.fragments)
    }

    @Test
    fun drawerLruPoolEvictsEldestBeyondSixSlots() {
        val libs = List(8) { Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES) }
        val created = libs.map { open(it) }
        // Opening 8 distinct drawer libraries keeps the active 8th + 6 most recent in pool -> 1st (index 0) evicted
        assertFalse(created[0].isAdded)
        assertTrue(created[1].isAdded)
        assertSame(created[1], open(libs[1]))
        assertNotSame(created[0], open(libs[0]))
    }

    @Test
    fun twoGigabyteBoxKeepsTwoMenuPagesForAMinute() {
        restart(DeviceMemory.COMPACT)
        val libs = List(4) { Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES) }
        val created = libs.map { open(it) }
        assertFalse(created[0].isAdded)
        assertTrue(created[1].isAdded)
        assertTrue(created[2].isAdded)
        assertSame(created[2], open(libs[2]))
        main.idleFor(Duration.ofSeconds(61))
        assertFalse(created[1].isAdded)
        assertFalse(created[3].isAdded)
        assertSame(created[2], host.top)
    }

    @Test
    fun twoGigabyteBoxKeepsEitherACollectionOrAMovie() {
        restart(DeviceMemory.COMPACT)
        menuOnlyCollections = true
        host.apply(listOf(home, collection))
        advance()
        val firstCollection = host.top as PopRetainedDetail
        host.apply(listOf(home, collection, movie))
        advance()
        val firstMovie = host.top as PopRetainedDetail
        host.apply(listOf(home, collection))
        advance()
        assertTrue(firstMovie.isAdded)
        assertTrue(firstMovie.isHidden)

        host.apply(listOf(home))
        advance()
        assertTrue(firstCollection.isAdded)
        assertFalse(firstMovie.isAdded)
    }

    @Test
    fun lowMemoryBoxKeepsNoPages() {
        restart(DeviceMemory.LOW)
        val first = open(movies)
        open(shows)
        assertFalse(first.isAdded)
        menuOnlyCollections = true
        host.apply(listOf(home, movie))
        advance()
        val firstMovie = host.top
        host.apply(listOf(home))
        advance()
        assertFalse(firstMovie!!.isAdded)
    }

    @Test
    fun popRetainsAdultCollectionAndMovieDetailSlotsWithPrepareHook() {
        menuOnlyCollections = true
        host.apply(listOf(home, collection))
        advance()
        val firstCollection = host.top as PopRetainedDetail
        host.apply(listOf(home, collection, movie))
        advance()
        val firstMovie = host.top as PopRetainedDetail

        // Pop movie -> retained for 30s
        host.apply(listOf(home, collection))
        advance()
        assertTrue(firstMovie.isHidden)
        assertEquals(View.INVISIBLE, firstMovie.requireView().visibility)
        assertEquals(1, firstMovie.keptOnPop)

        // Reopen same movie -> reused after preparePopReopen
        host.apply(listOf(home, collection, movie))
        advance()
        assertSame(firstMovie, host.top)
        assertEquals(1, firstMovie.prepared)

        // Pop back to collection, then to home -> both detail slots retained
        host.apply(listOf(home, collection))
        advance()
        host.apply(listOf(home))
        advance()
        assertTrue(firstCollection.isHidden)
        assertEquals(1, firstCollection.keptOnPop)

        // Rejecting preparePopReopen discards the retained fragment
        firstCollection.reopenAllowed = false
        host.apply(listOf(home, collection))
        advance()
        assertNotSame(firstCollection, host.top)
        assertFalse(firstCollection.isAdded)
    }

    @Test
    fun anotherEpochOrUnverifiedSessionNeverRevivesAView() {
        val first = open(movies)
        val second = open(shows)
        session = session!!.copy(epoch = 6)
        assertNotSame(first, open(movies))
        assertFalse(first.isAdded)
        session = null
        val created = open(shows)
        assertNotSame(second, created)
        open(movies)
        assertNotSame(created, open(shows))
    }

    @Test
    fun discardOnExpiryFreshnessLossOrHomeReload() {
        val first = open(movies)
        open(shows)
        first.ready = false
        val replacement = open(movies)
        assertNotSame(first, replacement)
        open(shows)
        main.idleFor(Duration.ofSeconds(301))
        assertFalse(replacement.isAdded)
        val afterTimeout = open(movies)
        open(shows)
        host.apply(listOf(Destination.Home(1)))
        advance()
        assertFalse(afterTimeout.isAdded)
        assertEquals(
            1,
            controller
                .get()
                .supportFragmentManager.fragments.size,
        )
    }
}
