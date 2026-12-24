package com.github.damontecres.wholphin.leanback.setup

import android.app.Application
import android.app.Dialog
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.kids.testServer
import com.github.damontecres.wholphin.kids.testUser
import com.github.damontecres.wholphin.ui.kids.AddKidStep
import com.github.damontecres.wholphin.ui.kids.AddKidViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** The panels that let a grown-up go without a PIN on a TV with kids (owner 2026-12-24) */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoPinPanelTest {
    class Host : Fragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View = FrameLayout(inflater.context)
    }

    private lateinit var activity: FragmentActivity
    private val fragment = Host()
    private val step = MutableStateFlow<AddKidStep>(AddKidStep.Loading)
    private val viewModel = mockk<AddKidViewModel>(relaxed = true) { every { step } returns this@NoPinPanelTest.step }

    @Before
    fun setup() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.Theme_Wholphin)
        activity = controller.setup().get()
        activity.supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

    private val dialog: Dialog get() = ShadowDialog.getShownDialogs().last { it.isShowing }

    private fun texts() =
        dialog.window!!
            .decorView
            .let { it as ViewGroup }
            .descendants
            .filterIsInstance<TextView>()
            .filter { it.isShown }

    /** The button or row that shows [text] */
    private fun button(text: Int): View {
        var view: View = texts().first { it.text.toString() == activity.getString(text) }
        while (!view.isFocusable) view = view.parent as View
        return view
    }

    /** What the panel focuses as it opens (nothing takes focus here: these tests run in touch mode) */
    private val firstFocus get() = (dialog as SetupDialog).initialFocus

    private fun show(adults: AddKidStep) {
        AddKidFlowUi(fragment, testServer, emptyList<JellyfinUser>(), emptyMap(), viewModel) {}
        step.value = adults
        idle()
    }

    @Test
    fun theWarningOpensOnCancelAndIsAcceptedOnce() {
        var accepted = 0
        var left = 0
        activity.noPinWarning("Alex", activity.getString(R.string.remove_pin), { accepted++ }, { left++ }).show()
        idle()
        assertSame(button(R.string.cancel), firstFocus)
        button(R.string.cancel).performClick()
        assertEquals(1, left)
        button(R.string.remove_pin).performClick()
        button(R.string.remove_pin).performClick()
        assertEquals(1, accepted)
    }

    @Test
    fun theFirstPinCanBeSkippedAfterTheWarning() {
        show(AddKidStep.CreateFirstPin(testUser("Alex")))
        assertSame(button(R.string.set_pin_button), firstFocus)
        button(R.string.continue_without_pin).performClick()
        idle()
        verify(exactly = 0) { viewModel.continueWithoutPin() }
        assertSame(button(R.string.cancel), firstFocus)
        button(R.string.continue_without_pin).performClick()
        verify(exactly = 1) { viewModel.continueWithoutPin() }
    }

    @Test
    fun anotherGrownUpHasRoomForAllThreeChoices() {
        show(AddKidStep.AdultPins(listOf(testUser("Alexandria Montgomery"), testUser("Sam"))))
        val choices = listOf(R.string.create_pin, R.string.continue_without_pin)
        choices.forEach { choice ->
            val label = texts().first { it.text.toString() == activity.getString(choice) }
            assertEquals("one line, whole", 1, label.lineCount)
            assertEquals(0, label.layout.getEllipsisCount(0))
        }
        button(R.string.continue_without_pin).performClick()
        idle()
        button(R.string.continue_without_pin).performClick()
        verify(exactly = 1) { viewModel.allowAdultWithoutPin(match { it.name == "Alexandria Montgomery" }) }
    }
}
