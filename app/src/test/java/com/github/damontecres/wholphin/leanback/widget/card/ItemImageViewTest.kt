package com.github.damontecres.wholphin.leanback.widget.card

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.preferences.AppThemeColors
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "mdpi")
class ItemImageViewTest {
    private val originalTheme = AppTheme.theme
    private val requests = mutableListOf<ImageRequest>()
    private lateinit var card: ItemImageView
    private var deferred = false
    private val style = PageStyle(posterCountAppearance = HomeCardAppearance(badgeHorizontalInsetDp = 9, badgeVerticalInsetDp = 6))
    private val plain =
        ItemImageState(
            imageUrl = "https://example.invalid/poster",
            name = "Title",
            showOverlay = true,
            favorite = false,
            watched = false,
            unwatchedCount = 0,
            watchedPercent = null,
            numberOfVersions = 1,
            accent = 0xff00ffff.toInt(),
        )

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        // Exercise CardImageView.load and its real listener without attaching the view or fetching artwork.
        val loader = mockk<ImageLoader>()
        every { loader.enqueue(capture(requests)) } returns mockk(relaxed = true)
        SingletonImageLoader.setUnsafe(loader)
    }

    private fun eachMode(block: () -> Unit) {
        for (defer in listOf(true, false)) {
            deferred = defer
            requests.clear()
            AppTheme.update(AppThemeColors.WEASELTV)
            card = ItemImageView(ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Wholphin), defer)
            block()
        }
    }

    @After
    fun cleanup() {
        SingletonImageLoader.reset()
        AppTheme.update(originalTheme)
    }

    private fun ImageRequest.fail() {
        requireNotNull(listener).onError(this, ErrorResult(null, this, IllegalStateException("Missing poster")))
    }

    // Include GONE children: hiding the original 15 descendants must not pass as deferring their construction.
    private fun assertViews(lazyCount: Int) {
        assertEquals(if (deferred) lazyCount else 15, card.descendants.count())
    }

    @Test
    fun plainAndSuppressedOverlaysNeedOnlyTheImage() =
        eachMode {
            assertViews(1)
            card.bind(plain, style)
            card.bind(plain.copy(typeBadge = "Movie"), style.copy(hidePosterTypeBadge = true))
            card.bind(plain.copy(showOverlay = false, favorite = true, watched = true, unwatchedCount = 3), style)
            assertViews(1)
            assertSame(card.image, card.getChildAt(0))
            assertEquals("Title", card.image.contentDescription)
            assertEquals(plain.imageUrl, card.image.url)
            assertEquals(1, requests.size)

            card.bind(plain.copy(typeBadge = "Movie"), style)
            assertViews(7) // Image, overlay, row with two groups and a spacer, and the type badge.
            val type = card.descendants.filterIsInstance<NeonBadgeView>().single()
            assertEquals("MOVIE", type.text.toString())
            assertEquals(plain.accent, type.currentTextColor)
            assertFalse(card.hasFocusable())
        }

    @Test
    fun idlePreparationOnlyCreatesTheNormalTypeBadgeOnce() =
        eachMode {
            card.prepareTypeBadge()
            val badge = card.descendants.filterIsInstance<NeonBadgeView>().single()
            assertViews(7)
            card.prepareTypeBadge()
            card.bind(plain.copy(typeBadge = "Show"), style)
            assertViews(7)
            assertSame(badge, card.descendants.filterIsInstance<NeonBadgeView>().single())
            assertEquals("SHOW", badge.text.toString())
            card.bind(plain, style)
            assertEquals(View.GONE, (badge.parent.parent.parent as View).visibility)
        }

    @Test
    fun laterBadgesInsertInDrawOrderAndResetSpacingWhenNeighborsDisappear() =
        eachMode {
            card.bind(plain.copy(watched = true, watchedPercent = 40.0), style)
            assertViews(3)
            val bar = card.descendants.filterIsInstance<CardProgressView>().single()
            val overlay = bar.parent as FrameLayout
            assertEquals(View.VISIBLE, bar.visibility)
            card.bind(plain.copy(favorite = true), style)
            assertViews(4)
            val heart = card.descendants.filterIsInstance<FavoriteView>().single()
            assertEquals(View.GONE, bar.visibility)
            assertEquals(9, (heart.layoutParams as FrameLayout.LayoutParams).marginEnd)
            assertEquals(6, (heart.layoutParams as FrameLayout.LayoutParams).bottomMargin)

            val counts = plain.copy(numberOfVersions = 2, unwatchedCount = 8)
            card.bind(counts, style)
            assertViews(10)
            val row = overlay.getChildAt(0) as LinearLayout
            val left = row.getChildAt(0) as LinearLayout
            val right = row.getChildAt(2) as LinearLayout
            val versions = left.descendants.filterIsInstance<CountBadgeView>().single()
            val count = right.descendants.filterIsInstance<CountBadgeView>().single()
            assertSame(heart, overlay.getChildAt(1))
            assertSame(bar, overlay.getChildAt(2))
            assertFalse(overlay.clipChildren)
            for (group in listOf(row, left, right)) {
                assertFalse(group.clipChildren)
                assertFalse(group.clipToPadding)
            }
            assertEquals(9, row.paddingStart)
            assertEquals(6, row.paddingTop)
            assertEquals(View.GONE, heart.visibility)
            assertEquals("2", versions.text.toString())
            assertEquals("8", count.text.toString())

            val full = counts.copy(watched = true, watchedPercent = 100.0, typeBadge = "Show", countText = "S4 · 26 New")
            card.bind(full, style)
            assertViews(12)
            val type = left.getChildAt(0) as NeonBadgeView
            val check = right.getChildAt(0) as WatchedIconView
            assertSame(versions, left.getChildAt(1))
            assertSame(count, right.getChildAt(1))
            assertEquals(View.VISIBLE, check.visibility)
            assertEquals("S4 · 26 New", count.text.toString())
            for (badge in listOf(versions, count)) assertEquals(4, (badge.layoutParams as LinearLayout.LayoutParams).marginStart)

            card.bind(full.copy(showOverlay = false), style)
            assertEquals(View.GONE, overlay.visibility)
            AppTheme.update(AppThemeColors.PURPLE)
            card.bind(counts.copy(typeBadge = "Show", watched = true, watchedPercent = 25.0, favorite = true), style)
            assertEquals(View.VISIBLE, overlay.visibility)
            assertEquals(View.GONE, type.visibility)
            assertEquals(View.GONE, check.visibility)
            assertEquals(View.VISIBLE, bar.visibility)
            assertEquals(View.VISIBLE, heart.visibility)
            assertEquals(4, row.paddingStart)
            assertEquals(4, (heart.layoutParams as FrameLayout.LayoutParams).marginEnd)
            assertEquals("8", count.text.toString())
            for (badge in listOf(versions, count)) assertEquals(0, (badge.layoutParams as LinearLayout.LayoutParams).marginStart)

            AppTheme.update(AppThemeColors.WEASELTV)
            card.bind(plain.copy(typeBadge = "Movie"), style)
            assertEquals("MOVIE", type.text.toString())
            assertEquals(View.VISIBLE, type.visibility)
            for (old in listOf(versions, count, check, bar, heart)) assertEquals(View.GONE, old.visibility)
            card.bind(plain, style)
            assertEquals(View.GONE, overlay.visibility)
            assertViews(12)
        }

    @Test
    fun lateFailureUsesCurrentNameBelowTheOverlayAndRecyclingDropsObsoleteFailures() =
        eachMode {
            card.bind(plain.copy(favorite = true), style)
            assertViews(3)
            val overlay =
                card.descendants
                    .filterIsInstance<FavoriteView>()
                    .single()
                    .parent
            card.bind(plain.copy(favorite = true, name = "Current"), style)
            requests.single().fail()
            assertViews(6)
            val fallback = card.getChildAt(1) as ViewGroup
            val text = fallback.descendants.filterIsInstance<TextView>().single()
            val icon = fallback.descendants.filterIsInstance<ImageView>().single()
            assertSame(overlay, card.getChildAt(2))
            assertEquals(View.INVISIBLE, card.image.visibility)
            assertEquals(View.VISIBLE, fallback.visibility)
            assertEquals("Current", text.text.toString())

            card.bind(plain.copy(imageUrl = null, fallback = ItemImageFallback.PERSON), style)
            assertEquals(card.context.getString(R.string.fa_user), text.text.toString())
            card.bind(plain.copy(imageUrl = " ", useFallbackText = false), style)
            assertEquals(View.GONE, text.visibility)
            assertEquals(View.VISIBLE, icon.visibility)
            card.bind(plain, style)
            assertEquals(View.GONE, fallback.visibility)
            val stale = requests.last()
            val next = plain.copy(imageUrl = "https://example.invalid/new", name = "Next")
            card.bind(next, style)
            stale.fail()
            assertEquals(View.VISIBLE, card.image.visibility)
            assertEquals("Next", card.image.contentDescription)
            val beforeRecycle = requests.last()
            card.recycle()
            assertNull(card.image.url)
            card.bind(next, style)
            beforeRecycle.fail()
            assertEquals(View.GONE, fallback.visibility)
            assertSame(fallback, card.getChildAt(1))
            assertEquals(View.VISIBLE, card.image.visibility)
            assertEquals(View.GONE, card.getChildAt(2).visibility)
            assertViews(6)
        }
}
