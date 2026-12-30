package com.github.damontecres.wholphin.leanback.widget.dialog

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import androidx.core.view.descendants
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.leanback.detail.DetailButtons
import com.github.damontecres.wholphin.leanback.widget.control.AppListItem
import com.github.damontecres.wholphin.test.TestTracks
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.components.ContextMenu
import com.github.damontecres.wholphin.ui.components.ContextMenuActions
import com.github.damontecres.wholphin.ui.toServerString
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.UUID

/** The Version button and "Choose version" in the More menu: the row pressed is the version that plays */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
class VersionChooserTest {
    private lateinit var activity: Activity
    private val chosen = mutableListOf<String?>()

    private fun version(
        name: String,
        id: String? = UUID.randomUUID().toServerString(),
    ): MediaSourceInfo =
        TestTracks
            .Builder()
            .addVideo()
            .buildMediaSourceInfo()
            .copy(name = name, id = id)

    /** Versions the server sent without an id the app can save come between the ones it can */
    private val versions =
        listOf(version("No id", null), version("HD"), version("Blank id", " "), version("4K"), version("Odd id", "abc"), version("SD"))
    private val offered = listOf("HD", "4K", "SD")

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
    }

    @After
    fun tearDown() = activity.finish()

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))

    /** The names on the rows of the menu on top */
    private fun rows(): Map<String, AppListItem> {
        settle()
        return (ShadowDialog.getLatestDialog() as MenuDialog)
            .list.descendants
            .filterIsInstance<AppListItem>()
            .associateBy { it.headlineView.text.toString() }
    }

    private fun press(row: String) {
        assertTrue(requireNotNull(rows()[row]) { "No $row in ${rows().keys}" }.performClick())
        settle()
    }

    @Test
    fun `each row of the Version button chooses its own version`() {
        val anchor = View(activity).also(activity::setContentView)
        for (name in offered) {
            DetailButtons.showVersionChooser(anchor, versions, null) { chosen += it.name }
            press(name)
        }
        assertEquals(offered, chosen)
        DetailButtons.showVersionChooser(anchor, versions, null) {}
        assertEquals(offered, rows().keys.toList())
    }

    @Test
    fun `each row of Choose version in the More menu chooses its own version`() {
        val actions =
            ContextMenuActions(
                navigateTo = {},
                onShowOverview = {},
                onClickWatch = { _, _ -> },
                onClickFavorite = { _, _ -> },
                onClickAddPlaylist = {},
                onSendMediaInfo = {},
                onDeleteItem = {},
                onChooseVersion = { _, source -> chosen += source.name },
                onChooseTracks = {},
                onClearChosenStreams = {},
            )
        val menu =
            ContextMenu.ForBaseItem(
                fromLongClick = false,
                item = BaseItem(movie().copy(mediaSources = versions)),
                chosenStreams = null,
                showGoTo = false,
                showStreamChoices = true,
                canDelete = false,
                canRemoveContinueWatching = false,
                canRemoveNextUp = false,
                actions = actions,
            )

        fun openChooser() {
            ContextMenuDialog.show(activity, menu, { _, _ -> null }, null, {})
            press(activity.getString(R.string.choose_stream, activity.getString(R.string.version)))
        }
        for (name in offered) {
            openChooser()
            press(name)
        }
        assertEquals(offered, chosen)
        openChooser()
        assertEquals(offered, rows().keys.toList())
    }
}
