package com.github.damontecres.wholphin.leanback.search

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.widget.control.SearchEditTextBox
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.RequestProgressState
import com.github.damontecres.wholphin.services.RequestsState
import com.github.damontecres.wholphin.ui.discover.DiscoverSearchViewModel
import com.github.damontecres.wholphin.ui.discover.RequestsQueueUiState
import com.github.damontecres.wholphin.ui.discover.SeerrRequestsViewModel
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.search.SearchResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class DiscoverSubmitTest {
    @Test
    fun editingCancelsPendingAndDeferredFocusAndResubmitUsesTheDisplayedResult() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Wholphin)
        val state = MutableStateFlow<SearchResult>(SearchResult.Searching)
        val model = mockk<DiscoverSearchViewModel>(relaxed = true)
        every { model.currentQuery } returns "dragon"
        every { model.seerrResults } returns state
        every { model.userPreferencesService.flow } returns flowOf(UserPreferences(AppPreferences.getDefaultInstance(), null))
        val requests = mockk<SeerrRequestsViewModel>(relaxed = true)
        every { requests.requests.state } returns MutableStateFlow(RequestsState())
        every { requests.requests.progress.state } returns MutableStateFlow(RequestProgressState())
        every { requests.actionError } returns MutableStateFlow(null)
        every { requests.queueState } returns MutableStateFlow(RequestsQueueUiState())
        every { requests.currentQueueSnapshot() } returns RequestsQueueUiState()

        val screen = spyk(DiscoverFragment())
        every { screen.requireContext() } returns activity
        every { screen.viewLifecycleOwner } returns activity
        ReflectionHelpers.setField(screen, "searchViewModel\$delegate", lazyOf(model))
        ReflectionHelpers.setField(screen, "requestsViewModel\$delegate", lazyOf(requests))
        ReflectionHelpers.setField(screen, "voice", VoiceSearch(screen, model.voiceInputManager) {})
        screen.destinationOrNull = Destination.Discover()
        screen.isTopScreen = true
        val root = screen.onCreateView(activity.layoutInflater, null, null)
        every { screen.view } returns root
        activity.setContentView(root)
        // Keep Leanback's deferred layout callback under test control.
        val callbacks = mutableListOf<() -> Boolean>()
        val rows = mockk<RequestResultRows>(relaxed = true)
        every { rows.bind(any(), any(), any()) } returns emptyList()
        every { rows.focusFirst(capture(callbacks)) } returns true
        ReflectionHelpers.setField(screen, "results", rows)
        screen.onViewCreated(root, null)
        shadowOf(Looper.getMainLooper()).idle()
        val field = root.findViewById<SearchEditTextBox>(R.id.lb_search_field)
        field.text = "dragon"
        assertTrue(field.editText.requestFocus())

        fun edit() {
            assertTrue(screen.onPreviewKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertTrue(screen.onPreviewKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
            assertFalse(field.readOnly)
        }
        edit()
        field.editText.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
        assertFalse(screen.onPreviewKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertTrue(field.readOnly)
        edit()
        state.value = SearchResult.SuccessSeerr(listOf(mockk()))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(callbacks.isEmpty())
        field.editText.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
        assertFalse(screen.onPreviewKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertTrue(field.readOnly)
        assertTrue(callbacks.single().invoke())
        edit()
        assertFalse(callbacks.single().invoke())
        state.value = SearchResult.SuccessSeerr(emptyList())
        shadowOf(Looper.getMainLooper()).idle()
        field.editText.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
        assertFalse(screen.onPreviewKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertTrue(field.readOnly)
        assertTrue(field.editText.isFocused)
        edit()
        controller.pause().stop().destroy()
    }
}
