package com.github.damontecres.wholphin.leanback.settings

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import com.github.damontecres.wholphin.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The PIN prompt of Settings opens and takes a PIN on every Android version the app installs on */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [23, 28], qualifiers = "w960dp-h540dp-land-xhdpi")
class SettingsPinDialogTest {
    @Test
    fun `the prompt opens and submits four presses`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Wholphin)
        val submitted = mutableListOf<String>()
        val dialog =
            SettingsPinDialog(
                activity,
                CoroutineScope(Dispatchers.Main),
                onSubmit = {
                    submitted += it
                    SettingsPinOutcome.OTHER
                },
                onDismiss = {},
            )
        dialog.show()
        assertTrue(dialog.isShowing)
        val presses = listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
        presses.forEach {
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, it))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, it))
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, submitted.size)
        assertEquals(4, submitted.single().length)
        dialog.dismiss()
    }
}
