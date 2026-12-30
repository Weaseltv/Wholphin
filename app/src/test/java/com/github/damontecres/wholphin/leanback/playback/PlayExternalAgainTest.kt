package com.github.damontecres.wholphin.leanback.playback

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import androidx.activity.result.ActivityResult
import androidx.core.view.descendants
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.kids.KidContentGuard
import com.github.damontecres.wholphin.leanback.PageTestActivity
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.test.TestTracks
import com.github.damontecres.wholphin.test.movie
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.playback.PlayExternalViewModel
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.playStateApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.operations.PlayStateApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real external player page and view model: a failed start must not keep the next video from starting */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
class PlayExternalAgainTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val first = movie(name = "First")
    private val second = movie(name = "Second")
    private val playState = mockk<PlayStateApi>(relaxed = true)
    private val navigation = mockk<NavigationManager>(relaxed = true)
    private var allowed: () -> Boolean = { true }
    private lateinit var activity: PageTestActivity
    private lateinit var model: PlayExternalViewModel

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        activity = PageTestActivity.open()
        val source =
            TestTracks
                .Builder()
                .addVideo()
                .addAudio()
                .buildMediaSourceInfo()
        val api = mockk<ApiClient>()
        every { api.userLibraryApi } returns
            mockk { for (video in listOf(first, second)) coEvery { getItem(video.id) } returns successResponse(video) }
        every { api.playStateApi } returns playState
        every { api.videosApi } returns
            mockk {
                every { getVideoStreamUrl(itemId = any(), mediaSourceId = any(), static = true) } answers
                    { "http://localhost:8096/${firstArg<Any>()}" }
            }
        model =
            PlayExternalViewModel(
                SavedStateHandle(),
                activity,
                api,
                mockk { every { currentUser } returns null },
                mockk(),
                mockk(),
                mockk {
                    coEvery { chooseSource(any<BaseItemDto>(), any()) } returns source
                    coEvery { getPlaybackLanguageChoice(any()) } returns null
                    coEvery { chooseSubtitleStream(any(), any(), any(), any(), any(), any()) } returns null
                },
                mockk<KidContentGuard> {
                    coEvery { playbackPermit(any(), any()) } answers { KidContentGuard.PlaybackPermit(secondArg(), 0) }
                    every { isCurrent(any()) } answers { allowed() }
                },
                navigation,
                mockk { coEvery { getCurrent() } returns UserPreferences(AppPreferences.getDefaultInstance(), null) },
            ).also { store.put("external", it) }
    }

    @After
    fun tearDown() {
        playersInstalled(true)
        activity.finish()
        store.clear()
        PageTestActivity.reset()
        WholphinDispatchers.reset()
    }

    /** Without one, starting the player throws as it does on a TV */
    private fun playersInstalled(installed: Boolean) =
        shadowOf(ApplicationProvider.getApplicationContext<Context>() as Application).checkActivities(!installed)

    private fun TestScope.open(video: BaseItemDto): PlayExternalFragment {
        val page = PlayExternalFragment()
        activity.show(page, Destination.Playback(video.id, 0L), mapOf("viewModel\$delegate" to lazyOf(model)))
        advanceUntilIdle()
        activity.settle()
        advanceUntilIdle()
        return page
    }

    private fun leave(page: PlayExternalFragment) {
        activity.supportFragmentManager
            .beginTransaction()
            .remove(page)
            .commitNow()
    }

    /** The address handed to the player since the last call, if one was started */
    private fun started(): String? =
        shadowOf(activity).nextStartedActivityForResult?.intent?.let {
            assertEquals(Intent.ACTION_VIEW, it.action)
            it.data.toString()
        }

    private fun PlayExternalFragment.showsError(): Boolean = (requireView() as ViewGroup).descendants.any { it is PlaybackErrorView }

    @Test
    fun `a video starts after the player app was missing for the one before it`() =
        runTest(dispatcher) {
            playersInstalled(false)
            val failed = open(first)
            assertNull(started())
            assertTrue(failed.showsError())
            leave(failed)

            playersInstalled(true)
            open(second)
            assertEquals("http://localhost:8096/${second.id}", started())
        }

    @Test
    fun `a video starts after the one before it was refused`() =
        runTest(dispatcher) {
            // Allowed while the stream is prepared, refused right before the player starts
            var checks = 0
            allowed = { ++checks != 2 }
            val refused = open(first)
            assertNull(started())
            assertTrue(refused.showsError())
            leave(refused)

            open(second)
            assertEquals("http://localhost:8096/${second.id}", started())
        }

    @Test
    fun `a video starts after the result of the one before it could not be saved`() =
        runTest(dispatcher) {
            coEvery { playState.reportPlaybackStopped(any<PlaybackStopInfo>()) } throws
                IllegalStateException("offline")
            val page = open(first)
            assertNotNull(started())
            model.onResult(ActivityResult(Activity.RESULT_OK, Intent("is.xyz.mpv.MPVActivity.result").putExtra("position", 5_000)))
            advanceUntilIdle()
            assertTrue(page.showsError())
            assertNull("The failed video started again by itself", started())
            leave(page)

            open(second)
            assertEquals("http://localhost:8096/${second.id}", started())
        }

    @Test
    fun `a video starts after the page of the one before it went away with the player open`() =
        runTest(dispatcher) {
            // What a stop does without "Sign in automatically": the result has no page to come back to
            leave(open(first))
            assertNotNull(started())
            open(second)
            assertEquals("http://localhost:8096/${second.id}", started())
        }

    @Test
    fun `a video still playing outside is not started a second time`() =
        runTest(dispatcher) {
            val page = open(first)
            assertNotNull(started())
            // The page's view is built again while the player is in front
            activity.supportFragmentManager.run {
                beginTransaction().detach(page).commitNow()
                beginTransaction().attach(page).commitNow()
            }
            advanceUntilIdle()
            assertNull(started())
        }
}
