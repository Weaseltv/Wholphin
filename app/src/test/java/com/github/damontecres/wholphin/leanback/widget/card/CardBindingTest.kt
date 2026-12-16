package com.github.damontecres.wholphin.leanback.widget.card

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewPropertyAnimator
import androidx.core.view.descendants
import androidx.core.widget.doAfterTextChanged
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.BaseItem
import com.github.damontecres.wholphin.data.model.HomeCardAppearance
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.PageStyle
import com.github.damontecres.wholphin.leanback.theme.cardFocusLook
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.PerfFeatures
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CardBindingTest {
    private val originalTheme = AppTheme.theme
    private lateinit var context: ContextThemeWrapper
    private val style = PageStyle(homeCardAppearance = HomeCardAppearance())

    @Before
    fun setup() {
        AppTheme.update(AppThemeColors.WEASELTV)
        context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Wholphin)
    }

    @After
    fun cleanup() {
        AppTheme.update(originalTheme)
    }

    @Test
    fun switchingFromMoviesToShowsKeepsTheYearButRefreshesTheTitleBadgeAndLook() {
        val movie = BaseItem(BaseItemDto(id = UUID(0, 1), type = BaseItemKind.MOVIE, name = "First", productionYear = 2025))
        val show = BaseItem(BaseItemDto(id = UUID(0, 2), type = BaseItemKind.SERIES, name = "Next", productionYear = 2025))
        val card = GridCardView(context)
        card.bind(movie, style, 160, fillWidth = null)
        val badge =
            card.image.descendants
                .filterIsInstance<NeonBadgeView>()
                .single()
        assertEquals("MOVIE", badge.text.toString())
        assertEquals(style.accentFor(movie), badge.currentTextColor)
        val subtitle = card.caption.subtitle
        assertEquals("2025", subtitle.text.toString())
        var changes = 0
        subtitle.doAfterTextChanged { changes++ }

        card.recycle()
        card.bind(show, style, 160, fillWidth = null)
        assertEquals(
            "Next",
            card.caption.title.text
                .toString(),
        )
        assertEquals("Next", card.frame.contentDescription)
        assertEquals("2025", subtitle.text.toString())
        assertEquals(if (PerfFeatures.cards) 0 else 1, changes)
        assertSame(
            badge,
            card.image.descendants
                .filterIsInstance<NeonBadgeView>()
                .single(),
        )
        assertEquals("SHOW", badge.text.toString())
        assertEquals(style.accentFor(show), badge.currentTextColor)
        assertEquals(cardFocusLook(context, style, style.accentFor(show)), card.frame.look)

        card.caption.bind("Next", null)
        assertEquals(View.GONE, subtitle.visibility)
        assertEquals("", subtitle.text.toString())
        card.caption.bind("Next", "2026")
        assertEquals(View.VISIBLE, subtitle.visibility)
        assertEquals("2026", subtitle.text.toString())
    }

    @Test
    fun sameCaptionReactsToFocusThemeAndFontScale() {
        val caption = PosterCaptionView(context)
        caption.bind("Title", "2025")
        assertEquals(NeonColors.MID, caption.title.currentTextColor)
        caption.setCardFocused(true, animate = false)
        assertEquals(NeonColors.TEXT, caption.title.currentTextColor)
        assertEquals(NeonColors.LOW, caption.subtitle.currentTextColor)
        val originalTypeface = caption.title.typeface
        caption.title.typeface = android.graphics.Typeface.MONOSPACE
        caption.subtitle.setPadding(0, 0, 0, 0)
        caption.bind("Title", "2025")
        assertEquals(originalTypeface, caption.title.typeface)
        if (PerfFeatures.cards) assertEquals(4, caption.subtitle.paddingLeft)
        AppTheme.update(AppThemeColors.PURPLE)
        caption.bind("Title", "2025")
        assertEquals(AppTheme.palette.onSurface, caption.title.currentTextColor)
        assertEquals(AppTheme.palette.onSurface, caption.subtitle.currentTextColor)
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(1.3f)
            caption.bind("Title", "2025")
            assertEquals(context.spPx(CardTextStyles.posterTitle().sizeSp), caption.title.textSize, .01f)
            assertEquals(context.spPx(CardTextStyles.posterSubtitle().sizeSp), caption.subtitle.textSize, .01f)
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun badgePaddingDoesNotAccumulateAndChangesIndependentlyOfSizeFillAndText() {
        val badge = NeonBadgeView(context)
        val appearance = HomeCardAppearance(badgeTextSizeSp = 15, badgeHorizontalPaddingDp = 7, badgeVerticalPaddingDp = 3)
        badge.bind("Movie", NeonColors.CYAN, appearance)
        val top = badge.paddingTop
        val bottom = badge.paddingBottom
        badge.bind("Available", NeonColors.GREEN, appearance, filled = true)
        assertEquals("AVAILABLE", badge.text.toString())
        assertEquals(NeonColors.ON_ACCENT, badge.currentTextColor)
        assertEquals(top, badge.paddingTop)
        assertEquals(bottom, badge.paddingBottom)
        badge.bind("Show", NeonColors.RED, appearance.copy(badgeVerticalPaddingDp = 6))
        assertEquals(top + 3, badge.paddingTop)
        assertEquals(bottom + 3, badge.paddingBottom)
        assertEquals(NeonColors.RED, badge.currentTextColor)
        badge.bind("Show", NeonColors.RED, appearance.copy(badgeHorizontalPaddingDp = 2, badgeTextSizeSp = 12))
        assertEquals(2, badge.paddingLeft)
        assertEquals(2, badge.paddingRight)
        assertEquals(context.spPx(12f), badge.textSize, .01f)

        val count = CountBadgeView(context)
        val spec = CardTextStyles.posterSubtitle()
        count.bind("2", spec, 1f, 0, 25, 4, 4)
        count.bind("9", spec.copy(trackingEm = .1f), .5f, NeonColors.CARD, 10, 4, 4)
        assertEquals("9", count.text.toString())
        assertEquals(.1f, count.letterSpacing, .001f)
        assertEquals(withAlpha(AppTheme.palette.onSurface, .5f), count.currentTextColor)
    }

    @Test
    fun idleBindsAvoidAnimatorsButRebindingDuringMotionSnapsToTheCurrentState() {
        var calls = 0
        val frame =
            object : CardFrameView(context) {
                override fun animate(): ViewPropertyAnimator {
                    calls++
                    return super.animate()
                }
            }
        val caption =
            object : CardCaptionView(context) {
                override fun animate(): ViewPropertyAnimator {
                    calls++
                    return super.animate()
                }
            }
        frame.addFocusListener { caption.setCardFocused(it) }
        val look = cardFocusLook(context, style, NeonColors.CYAN)
        frame.setLook(look)
        caption.setCardFocused(false, animate = false)
        if (PerfFeatures.cards) assertEquals(0, calls)

        frame.isFocusableInTouchMode = true
        frame.layout(0, 0, 160, 240)
        assertTrue(frame.requestFocus())
        frame.isPressed = true
        frame.setLook(look)
        caption.setCardFocused(true, animate = false)
        assertEquals(look.pressedScale, frame.scaleX, 0f)
        assertEquals(8f, caption.translationY, 0f)
        frame.isPressed = false
        val updated = look.copy(focusedScale = 1.2f, borderColor = NeonColors.RED)
        frame.setLook(updated)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        assertEquals(updated.focusedScale, frame.scaleX, 0f)
        assertEquals(NeonColors.RED, frame.look.borderColor)
        frame.clearFocus()
        frame.setLook(updated)
        caption.setCardFocused(false, animate = false)
        assertEquals(1f, frame.scaleX, 0f)
        assertEquals(1f, frame.scaleY, 0f)
        assertEquals(0f, caption.translationY, 0f)
    }
}
