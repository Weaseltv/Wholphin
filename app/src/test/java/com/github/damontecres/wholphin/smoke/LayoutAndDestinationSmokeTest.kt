package com.github.damontecres.wholphin.smoke

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.CollectionFolderFilter
import com.github.damontecres.wholphin.data.model.DiscoverItem
import com.github.damontecres.wholphin.data.model.HomeRowConfig
import com.github.damontecres.wholphin.data.model.SeerrItemType
import com.github.damontecres.wholphin.leanback.detail.CollectionDetailsFragment
import com.github.damontecres.wholphin.leanback.detail.EpisodeDetailsFragment
import com.github.damontecres.wholphin.leanback.detail.MovieDetailsFragment
import com.github.damontecres.wholphin.leanback.detail.PersonPageFragment
import com.github.damontecres.wholphin.leanback.detail.PlaylistDetailsFragment
import com.github.damontecres.wholphin.leanback.detail.SeriesDetailsFragment
import com.github.damontecres.wholphin.leanback.detail.SeriesOverviewFragment
import com.github.damontecres.wholphin.leanback.home.HomeFragment
import com.github.damontecres.wholphin.leanback.home.HomeRowGridFragment
import com.github.damontecres.wholphin.leanback.home.WatchlistFragment
import com.github.damontecres.wholphin.leanback.library.CollectionFolderFragment
import com.github.damontecres.wholphin.leanback.library.MovieLibraryFragment
import com.github.damontecres.wholphin.leanback.library.TvLibraryFragment
import com.github.damontecres.wholphin.leanback.search.DiscoverFragment
import com.github.damontecres.wholphin.leanback.search.DiscoverMoreFragment
import com.github.damontecres.wholphin.leanback.search.DiscoverMovieFragment
import com.github.damontecres.wholphin.leanback.search.DiscoverPersonFragment
import com.github.damontecres.wholphin.leanback.search.DiscoverSeriesFragment
import com.github.damontecres.wholphin.leanback.search.SearchFragment
import com.github.damontecres.wholphin.leanback.settings.AppSettingsFragment
import com.github.damontecres.wholphin.leanback.settings.DebugFragment
import com.github.damontecres.wholphin.leanback.settings.HomeSettingsFragment
import com.github.damontecres.wholphin.leanback.settings.LicenseFragment
import com.github.damontecres.wholphin.leanback.settings.SubtitleSettingsFragment
import com.github.damontecres.wholphin.leanback.settings.UpdateFragment
import com.github.damontecres.wholphin.leanback.settings.UserPreferencesFragment
import com.github.damontecres.wholphin.leanback.settings.groups
import com.github.damontecres.wholphin.leanback.settings.titleRes
import com.github.damontecres.wholphin.leanback.setup.ProfilePictureFragment
import com.github.damontecres.wholphin.leanback.shell.ScreenFactory
import com.github.damontecres.wholphin.leanback.theme.navigationSectionAccent
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.ui.data.SortAndDirection
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.preferences.PreferenceScreenOption
import com.github.damontecres.wholphin.ui.util.StringStringProvider
import com.github.damontecres.wholphin.util.DiscoverRequestType
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.UUID

/**
 * Deterministic app-wide structural smoke checks:
 * 1. Every XML layout resource in `app/src/main/res/layout` inflates cleanly under `Theme.Wholphin`
 *    and every custom view class referenced in XML exists with an `(Context, AttributeSet)` constructor.
 * 2. Every supported [Destination] routes to its expected Fragment through [ScreenFactory] and resolves
 *    a non-zero section accent via [navigationSectionAccent].
 * 3. Every [PreferenceScreenOption] has non-empty preference groups and a valid string resource title.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class LayoutAndDestinationSmokeTest {
    class ThemeActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Wholphin)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun allAppXmlLayoutsInflateAndCustomViewsHaveXmlConstructors() {
        val activity = Robolectric.buildActivity(ThemeActivity::class.java).setup().get()
        val inflater = LayoutInflater.from(activity)
        val parent = FrameLayout(activity)

        val layoutDir =
            listOf(File("src/main/res/layout"), File("app/src/main/res/layout")).firstOrNull { it.isDirectory }
        assertNotNull("Could not locate app/src/main/res/layout directory", layoutDir)

        val xmlFiles = layoutDir!!.listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.sortedBy { it.name }.orEmpty()
        assertTrue("Expected XML layout files in ${layoutDir.path}", xmlFiles.isNotEmpty())

        val customTagRegex = Regex("""<([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)\b""")
        for (file in xmlFiles) {
            val content = file.readText()
            for (match in customTagRegex.findAll(content)) {
                val className = match.groupValues[1]
                val clazz = Class.forName(className)
                assertTrue(
                    "XML tag <$className> in ${file.name} must extend android.view.View",
                    View::class.java.isAssignableFrom(clazz),
                )
                val ctor = clazz.getDeclaredConstructor(Context::class.java, AttributeSet::class.java)
                assertNotNull("Missing (Context, AttributeSet) constructor on $className", ctor)
            }

            val resName = file.name.removeSuffix(".xml")
            val resId = activity.resources.getIdentifier(resName, "layout", activity.packageName)
            assertNotEquals("Layout resource not found for ${file.name}", 0, resId)
            val inflated = inflater.inflate(resId, parent, false)
            assertNotNull("Failed to inflate ${file.name}", inflated)
        }
    }

    @Test
    fun everySupportedDestinationRoutesThroughScreenFactoryWithValidAccent() {
        val prefs = UserPreferences(AppPreferences.getDefaultInstance(), null)
        val id = UUID.randomUUID()
        val dummyDiscoverItem =
            DiscoverItem(
                id = 1,
                type = SeerrItemType.MOVIE,
                title = "Sample",
                subtitle = null,
                overview = null,
                availability = com.github.damontecres.wholphin.data.model.SeerrAvailability.UNKNOWN,
                releaseDate = null,
                posterUrl = null,
                backDropUrl = null,
                logoUrl = null,
                jellyfinItemId = null,
            )
        val dummyDiscoverTv = dummyDiscoverItem.copy(type = SeerrItemType.TV)
        val dummyDiscoverPerson = dummyDiscoverItem.copy(type = SeerrItemType.PERSON)

        val expected: List<Pair<Destination, Class<*>>> =
            listOf(
                Destination.Home() to HomeFragment::class.java,
                Destination.HomeSettings to HomeSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.BASIC) to AppSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.ADVANCED) to AppSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.EXO_PLAYER) to AppSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.MPV) to AppSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.SKIP_SEGMENTS) to AppSettingsFragment::class.java,
                Destination.Settings(PreferenceScreenOption.EXPERIMENTAL) to AppSettingsFragment::class.java,
                Destination.SubtitleSettings(hdr = false) to SubtitleSettingsFragment::class.java,
                Destination.SubtitleSettings(hdr = true) to SubtitleSettingsFragment::class.java,
                Destination.Search() to SearchFragment::class.java,
                Destination.UserAppPreferences to UserPreferencesFragment::class.java,
                Destination.ProfilePicture to ProfilePictureFragment::class.java,
                Destination.SeriesOverview(id, BaseItemKind.SERIES) to SeriesOverviewFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.MOVIE) to MovieDetailsFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.SERIES) to SeriesDetailsFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.EPISODE) to EpisodeDetailsFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.BOX_SET) to CollectionDetailsFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.PERSON) to PersonPageFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.PLAYLIST) to PlaylistDetailsFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.COLLECTION_FOLDER, CollectionType.MOVIES) to MovieLibraryFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.COLLECTION_FOLDER, CollectionType.TVSHOWS) to TvLibraryFragment::class.java,
                Destination.MediaItem(id, BaseItemKind.COLLECTION_FOLDER, CollectionType.BOXSETS) to CollectionFolderFragment::class.java,
                Destination.FilteredCollection(
                    itemId = id,
                    parentType = BaseItemKind.COLLECTION_FOLDER,
                    filter = CollectionFolderFilter(),
                    recursive = true,
                    collectionType = CollectionType.MOVIES,
                ) to CollectionFolderFragment::class.java,
                Destination.MoreHomeRow(
                    title = StringStringProvider("Row"),
                    config = HomeRowConfig.ContinueWatching(),
                    initialPosition = 0,
                ) to HomeRowGridFragment::class.java,
                Destination.Favorites to WatchlistFragment::class.java,
                Destination.Discover() to DiscoverFragment::class.java,
                Destination.DiscoveredItem(dummyDiscoverItem) to DiscoverMovieFragment::class.java,
                Destination.DiscoveredItem(dummyDiscoverTv) to DiscoverSeriesFragment::class.java,
                Destination.DiscoveredItem(dummyDiscoverPerson) to DiscoverPersonFragment::class.java,
                Destination.DiscoverMoreResult(DiscoverRequestType.TRENDING) to DiscoverMoreFragment::class.java,
                Destination.UpdateApp(installNow = false) to UpdateFragment::class.java,
                Destination.UpdateApp(installNow = true) to UpdateFragment::class.java,
                Destination.License to LicenseFragment::class.java,
                Destination.Debug to DebugFragment::class.java,
                Destination.Slideshow(
                    parentId = id,
                    index = 0,
                    filter = CollectionFolderFilter(),
                    sortAndDirection = SortAndDirection.DEFAULT,
                    recursive = false,
                    startSlideshow = false,
                ) to com.github.damontecres.wholphin.leanback.playback.SlideshowFragment::class.java,
            )

        for ((destination, expectedClass) in expected) {
            val fragment = ScreenFactory.create(destination, prefs)
            assertNotNull("ScreenFactory returned null for $destination", fragment)
            assertEquals("Wrong fragment for $destination", expectedClass, fragment!!::class.java)
            val accent = navigationSectionAccent(listOf(Destination.Home(), destination), emptyList())
            assertNotEquals("Zero accent for $destination", 0, accent)
        }
    }

    @Test
    fun everyPreferenceScreenOptionHasGroupsAndValidTitle() {
        val activity = Robolectric.buildActivity(ThemeActivity::class.java).setup().get()
        for (option in PreferenceScreenOption.entries) {
            assertTrue("$option must have at least one preference group", option.groups.isNotEmpty())
            val title = activity.getString(option.titleRes)
            assertTrue("$option title must be non-blank", title.isNotBlank())
        }
    }
}
