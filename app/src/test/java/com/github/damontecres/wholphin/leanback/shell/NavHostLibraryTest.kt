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

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ) = Button(requireContext()).apply { isFocusableInTouchMode = true }

        override fun canReuseFromMenu() = ready

        override fun onScreenFocus(restoring: Boolean) {
            if (!restoring) entries++
            requireView().requestFocus()
        }
    }

    private val home = Destination.Home()
    private val movies = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES)
    private val shows = Destination.MediaItem(UUID.randomUUID(), BaseItemKind.COLLECTION_FOLDER, CollectionType.TVSHOWS)
    private val main = shadowOf(Looper.getMainLooper())
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    private lateinit var host: NavHost
    private val prefs = UserPreferences(AppPreferences.getDefaultInstance(), null)
    private var session: NavHost.MenuSession? = NavHost.MenuSession(5, 1, mockk<UserPolicy>(), prefs)

    @Before
    fun setup() {
        val activity = controller.setup().get()
        val container = PageContainer(activity)
        activity.setContentView(container)
        val callback =
            object : NavHost.Callbacks {
                override val preferences = prefs

                override fun menuSession(destination: Destination) = session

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
        host = NavHost(activity.supportFragmentManager, container, callback) { _, _ -> Library() }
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
    fun drawerSwitchReusesOnlyOneAttachedLibraryAndBackSkipsIt() {
        val first = open(movies)
        val second = open(shows)
        assertTrue(first.isHidden)
        assertFalse(first.isTopScreen)
        assertFalse(first.requireView().hasFocus())
        assertEquals(listOf(home, shows), host.destinations)
        assertSame(first, open(movies))
        assertTrue(first.requireView().hasFocus())
        assertEquals(2, first.entries)
        assertSame(second, open(shows))
        host.apply(listOf(home))
        advance()
        assertEquals(listOf(home), host.destinations)
        assertFalse(first.isAdded)
        assertFalse(NavHostState.has(first.requireArguments().getString(DestinationFragment.ARG_DESTINATION_KEY)!!))
        assertSame(second, open(shows))
        host.apply(listOf(home))
        host.discardLibrary()
        assertEquals(listOf(host.top), controller.get().supportFragmentManager.fragments)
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
        main.idleFor(Duration.ofSeconds(31))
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
