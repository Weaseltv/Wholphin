package com.github.damontecres.wholphin.leanback.widget

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.descendants
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.setup.RingSpinner
import com.github.damontecres.wholphin.leanback.setup.SetupButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AttachedViewsTest {
    @Test
    fun focusObserversRegisteredBeforeAndAfterAttachmentFollowOnlyTheAttachedView() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = FrameLayout(activity)
        val a = View(activity).apply { isFocusableInTouchMode = true }
        val b = View(activity).apply { isFocusableInTouchMode = true }
        host.addView(a)
        host.addView(b)
        activity.setContentView(host)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(a.requestFocus())

        val page = View(activity)
        var early = 0
        var late = 0
        page.observeGlobalFocusWhileAttached { _, _ -> early++ }
        host.addView(page)
        assertTrue(page.isAttachedToWindow)
        page.observeGlobalFocusWhileAttached { _, _ -> late++ }
        repeat(3) { cycle ->
            if (cycle > 0) host.addView(page)
            assertTrue(b.requestFocus())
            assertEquals(cycle + 1, early)
            assertEquals(cycle + 1, late)
            host.removeView(page)
            assertTrue(a.requestFocus())
            assertEquals(cycle + 1, early)
            assertEquals(cycle + 1, late)
        }
    }

    @Test
    fun setupButtonAnimatesOnlyWhileItsSpinnerIsShown() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Wholphin)
        val button = SetupButton(activity, "Login")
        val spinner = button.descendants.filterIsInstance<RingSpinner>().single()

        fun animator() = ReflectionHelpers.getField<ValueAnimator?>(spinner, "animator")
        val host = FrameLayout(activity)
        host.addView(button)
        activity.setContentView(host)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertTrue(spinner.isAttachedToWindow)

        // Robolectric can attach the activity with its window still GONE. Model both steps
        // of ViewRootImpl's visibility change so later child visibility checks agree with it.
        fun showWindow(visibility: Int) {
            ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(host, "mAttachInfo"), "mWindowVisibility", visibility)
            host.dispatchWindowVisibilityChanged(visibility)
        }
        showWindow(View.VISIBLE)
        assertEquals(View.VISIBLE, spinner.windowVisibility)
        assertNull(animator())
        button.showProgress = true
        assertTrue(spinner.isShown)
        val active = requireNotNull(animator())
        host.visibility = View.INVISIBLE
        assertFalse(active.isStarted)
        assertNull(animator())
        host.visibility = View.VISIBLE
        assertNotNull(animator())
        button.showProgress = false
        assertNull(animator())
        button.showProgress = true
        assertNotNull(animator())
        showWindow(View.GONE)
        assertNull(animator())
        button.showProgress = false
        button.showProgress = true
        assertNull(animator())
        showWindow(View.VISIBLE)
        assertNotNull(animator())
        host.removeView(button)
        assertNull(animator())
    }
}
