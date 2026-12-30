package com.github.damontecres.wholphin.leanback

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.fragment.app.FragmentActivity
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.shell.ScreenHost
import com.github.damontecres.wholphin.leanback.widget.card.CardImages
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.services.showOverviews
import com.github.damontecres.wholphin.ui.nav.Destination
import dagger.hilt.android.flags.FragmentGetContextFix
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** Shows the app's own pages without a Hilt application: it answers what a page asks of MainActivity */
class PageTestActivity :
    FragmentActivity(),
    ScreenHost {
    override val userPreferences = MutableStateFlow<UserPreferences?>(UserPreferences(AppPreferences.getDefaultInstance(), null))

    override fun clearBackdrop() {}

    override fun focusNavDrawer(): Boolean = false

    /** Shows [page] as the shell does. [injected] is what Hilt would supply, by field name. */
    fun show(
        page: DestinationFragment,
        destination: Destination,
        injected: Map<String, Any>,
    ) {
        page.destinationOrNull = destination
        page.isTopScreen = true
        injected.forEach { (field, value) -> ReflectionHelpers.setField(page, field, value) }
        ReflectionHelpers.setField(page, "injected", true)
        supportFragmentManager.beginTransaction().add(android.R.id.content, page).commitNow()
        settle()
        page.onScreenFocus(false)
        settle()
    }

    fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))

    companion object {
        /** Call [reset] after the test */
        fun open(): PageTestActivity {
            mockkStatic(FragmentGetContextFix::class)
            every { FragmentGetContextFix.isFragmentGetContextFixDisabled(any()) } returns false
            mockkObject(CardImages)
            every { CardImages.imageUrlService(any()) } returns mockk(relaxed = true)
            mockkStatic(::showOverviews)
            every { showOverviews(any()) } returns mockk(relaxed = true)
            val controller = Robolectric.buildActivity(PageTestActivity::class.java)
            controller.get().setTheme(R.style.Theme_Wholphin)
            return controller.setup().get()
        }

        fun reset() {
            unmockkStatic(::showOverviews)
            unmockkObject(CardImages)
            unmockkStatic(FragmentGetContextFix::class)
        }
    }
}

/** The shown view whose text or description is [label], whatever its case */
fun View.shown(label: String): View? =
    (this as ViewGroup).descendants.firstOrNull { view ->
        view.isShown && listOf(view.contentDescription, (view as? TextView)?.text).any { it?.toString().equals(label, ignoreCase = true) }
    }
