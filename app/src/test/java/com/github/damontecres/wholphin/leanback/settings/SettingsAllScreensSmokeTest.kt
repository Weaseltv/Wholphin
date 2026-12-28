package com.github.damontecres.wholphin.leanback.settings

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.WholphinApplication
import com.github.damontecres.wholphin.leanback.shell.UpdatePromptPanel
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppThemeColors
import com.github.damontecres.wholphin.services.Release
import com.github.damontecres.wholphin.ui.components.ViewOptions
import com.github.damontecres.wholphin.ui.detail.collection.CollectionViewOptions
import com.github.damontecres.wholphin.ui.preferences.PreferenceScreenOption
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.Version
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.lang.ref.WeakReference
import java.net.SocketTimeoutException

/**
 * Deterministic UI smoke suite covering every Settings screen, column split, preference type,
 * dialog overlay, view-options panel, settings layout inflation, and update error/prompt view.
 *
 * Catches regressions in untouched settings pages before release (e.g. the v1.2.59 Advanced
 * Settings MultiSelectListPreference NPE and SettingsLayoutInflater XML fallback crash).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsAllScreensSmokeTest {
    class TestHostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Wholphin)
            super.onCreate(savedInstanceState)
            setContentView(
                FrameLayout(this).apply {
                    id = android.R.id.content
                },
            )
        }
    }

    class SettingsHostFragment :
        Fragment(),
        SettingsListHost {
        var option: PreferenceScreenOption = PreferenceScreenOption.ADVANCED
        var appPreferences: AppPreferences = AppPreferences.getDefaultInstance()
        private var sharedContext: Context? = null

        override val accent: Int = RailAccents.SETTINGS
        override val plainHeadings: Boolean = false
        override val wrapAroundRows: Boolean = true
        override val listHorizontalPaddingDp: Int = 16

        override fun preferenceThemeContext(activity: Context): Context =
            sharedContext ?: SettingsThemeContext.forActivity(activity).also { sharedContext = it }

        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View =
            FrameLayout(requireContext()).apply {
                id = R.id.lb_settings_panel
            }

        override fun buildScreen(
            fragment: SettingsListFragment,
            key: String,
            screen: PreferenceScreen,
        ) {
            AppPreferenceBinder<AppPreferences>(
                fragment = fragment,
                accent = accent,
                current = { appPreferences },
                update = {},
                navigate = {},
            ).addGroups(screen, option.groups)
        }

        override fun screenTitle(key: String): CharSequence = getString(option.titleRes)
    }

    @Before
    fun setUp() {
        AppTheme.update(AppThemeColors.WEASELTV)
        val app = RuntimeEnvironment.getApplication()
        val fakeApp =
            mockk<WholphinApplication>(relaxed = true) {
                every { resources } returns app.resources
                every { packageName } returns app.packageName
                every { applicationContext } returns app
                every { getString(any()) } answers { app.getString(firstArg()) }
                every { getString(any(), *anyVararg()) } answers {
                    val resId = firstArg<Int>()
                    val args = secondArg<Array<Any>>()
                    app.getString(resId, *args)
                }
                every { getSharedPreferences(any(), any()) } answers {
                    app.getSharedPreferences(firstArg(), secondArg())
                }
            }
        val field = WholphinApplication::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, fakeApp)
    }

    @Test
    fun everyPreferenceScreenOptionBuildsAndBindsAllRowsInBothThemes() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        for (theme in listOf(AppThemeColors.WEASELTV, AppThemeColors.PURPLE)) {
            AppTheme.update(theme)
            for (option in PreferenceScreenOption.entries) {
                assertTrue("$option must have preference groups", option.groups.isNotEmpty())
                assertTrue("$option title is blank", activity.getString(option.titleRes).isNotBlank())
                val host = SettingsHostFragment().apply { this.option = option }
                activity.supportFragmentManager
                    .beginTransaction()
                    .replace(android.R.id.content, host)
                    .commitNow()

                val split = option.groups.size > 1
                val columns = if (split) listOf(0, 1) else listOf(0)
                for (col in columns) {
                    val listFragment = SettingsListFragment.newInstance(AppSettingsFragment.ROOT, column = col, split = split)
                    host.childFragmentManager
                        .beginTransaction()
                        .replace(R.id.lb_settings_panel, listFragment)
                        .commitNow()
                    shadowOf(Looper.getMainLooper()).idle()

                    val recycler = listFragment.listView
                    assertNotNull("RecyclerView missing for $option ($theme) col=$col", recycler)
                    val adapter = recycler.adapter as PreferenceGroupAdapter
                    assertTrue("Expected rows for $option ($theme) col=$col", adapter.itemCount > 0)
                    for (i in 0 until adapter.itemCount) {
                        val viewType = adapter.getItemViewType(i)
                        val holder = adapter.createViewHolder(recycler, viewType)
                        adapter.bindViewHolder(holder, i)
                    }
                }
            }
        }
    }

    @Test
    fun advancedSettingsDialogsOpenForMultiSelectListAndEditTextRows() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        val host = SettingsHostFragment().apply { option = PreferenceScreenOption.ADVANCED }
        activity.supportFragmentManager
            .beginTransaction()
            .replace(android.R.id.content, host)
            .commitNow()

        val listFragment = SettingsListFragment.newInstance(AppSettingsFragment.ROOT, column = -1, split = false)
        host.childFragmentManager
            .beginTransaction()
            .replace(R.id.lb_settings_panel, listFragment)
            .commitNow()
        shadowOf(Looper.getMainLooper()).idle()

        val allPrefs = collectPreferences(listFragment.preferenceScreen)
        val multi = allPrefs.filterIsInstance<MultiSelectListPreference>().firstOrNull()
        val single = allPrefs.filterIsInstance<ListPreference>().firstOrNull()
        val edit = allPrefs.filterIsInstance<EditTextPreference>().firstOrNull()
        assertNotNull("Advanced settings must include MultiSelectListPreference (Display Toggles)", multi)
        assertNotNull("Advanced settings must include ListPreference", single)
        assertNotNull("Advanced settings must include EditTextPreference", edit)

        for (pref in listOf(multi!!, single!!)) {
            val dialog = SettingsListDialogFragment.newInstance(pref.key)
            @Suppress("DEPRECATION")
            dialog.setTargetFragment(listFragment, 0)
            host.childFragmentManager
                .beginTransaction()
                .add(R.id.lb_settings_panel, dialog)
                .commitNow()
            assertNotNull("Dialog view missing for ${pref.key}", dialog.view)
            host.childFragmentManager
                .beginTransaction()
                .remove(dialog)
                .commitNow()
        }

        val editDialog = SettingsEditTextFragment.newInstance(edit!!.key)
        @Suppress("DEPRECATION")
        editDialog.setTargetFragment(listFragment, 0)
        host.childFragmentManager
            .beginTransaction()
            .add(R.id.lb_settings_panel, editDialog)
            .commitNow()
        assertNotNull("Edit dialog view missing for ${edit.key}", editDialog.view)
    }

    @Test
    fun multiSelectPreferenceNeverCrashesWhenDataStoreTriggersNullInitialValue() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        val themed = SettingsThemeContext.forActivity(activity)
        val manager = PreferenceManager(themed)
        manager.preferenceDataStore = object : PreferenceDataStore() {}
        val screen = manager.createPreferenceScreen(themed).apply { isPersistent = false }

        val multi =
            SettingsMultiListPreference(themed).apply {
                key = "display_toggles"
                title = "Display toggles"
                entries = arrayOf("One", "Two")
                entryValues = arrayOf("0", "1")
            }
        screen.addPreference(multi)

        assertEquals(emptySet<String>(), multi.values)
    }

    @Test
    fun settingsThemeContextDoesNotKeepAClosedActivityInMemory() {
        fun closedActivity(): WeakReference<Context> {
            val activity = ContextWrapper(RuntimeEnvironment.getApplication())
            LayoutInflater.from(SettingsThemeContext.forActivity(activity))
            return WeakReference(activity)
        }
        val closed = closedActivity()
        repeat(50) {
            if (closed.get() != null) {
                System.gc()
                Thread.sleep(20)
            }
        }
        assertNull(closed.get())
    }

    @Test
    fun settingsLayoutInflaterHandlesAllProgrammaticAndXmlFallbackLayouts() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        val themed = SettingsThemeContext.forActivity(activity)
        val inflater = LayoutInflater.from(themed)
        val cloned = inflater.cloneInContext(themed)
        val parent = LinearLayout(themed)

        val layouts =
            listOf(
                R.layout.lb_settings_row_card,
                R.layout.lb_settings_category,
                R.layout.settings_standalone_card,
                R.layout.lb_settings_widget_switch,
                R.layout.lb_settings_slider_row_card,
                R.layout.lb_settings_slider_row,
                R.layout.lb_settings_row,
                R.layout.lb_settings_divider,
                R.layout.lb_settings_group_spacer,
                R.layout.lb_settings_search_row,
            )

        for (layoutRes in layouts) {
            assertNotNull("Failed to inflate layout $layoutRes", inflater.inflate(layoutRes, parent, false))
            assertNotNull("Failed to inflate layout $layoutRes via cloned inflater", cloned.inflate(layoutRes, parent, false))
        }
        val switchContainer = LinearLayout(themed)
        inflater.inflate(R.layout.lb_settings_widget_switch, switchContainer, true)
        assertEquals(1, switchContainer.childCount)
    }

    @Test
    fun viewOptionsAndCollectionViewOptionsPanelsBuildAndBind() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        val panels =
            listOf(
                viewOptionsPanel(ViewOptions(), ViewOptions(), RailAccents.SETTINGS) {},
                collectionViewOptionsPanel(CollectionViewOptions(), RailAccents.SETTINGS, {}),
            )
        for (panel in panels) {
            panel.show(activity.supportFragmentManager)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Expected panel to be showing", panel.isShowing)
            panel.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun updateErrorCardShowsTimeoutDetailsAndWorkingRetryCancelButtons() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        val release =
            Release(
                version = Version(1, 2, 60),
                downloadUrl = "https://github.com/Weaseltv/Wholphin/releases/download/v1.2.60/WeaselFin-release-arm64-v8a.apk",
                publishedAt = null,
                body = "Fix",
                notes = emptyList(),
            )
        var retried = false
        var cancelled = false
        val views =
            buildUpdateErrorView(
                ctx = activity,
                accent = RailAccents.SETTINGS,
                error = LoadingState.Error(SocketTimeoutException("timeout")),
                release = release,
                onRetry = { retried = true },
                onCancel = { cancelled = true },
            )
        val texts = collectTexts(views.root)
        assertTrue("Expected timeout heading, got $texts", texts.any { it.contains("timed out", ignoreCase = true) })
        assertTrue("Expected version in timeout detail, got $texts", texts.any { it.contains("1.2.60") })
        assertTrue("Retry button must be focusable on TV", views.retryButton.isFocusable)
        assertTrue("Cancel button must be focusable on TV", views.cancelButton.isFocusable)

        views.retryButton.performClick()
        views.cancelButton.performClick()
        assertTrue("Retry click callback not invoked", retried)
        assertTrue("Cancel click callback not invoked", cancelled)
    }

    @Test
    fun updatePromptPanelRendersAndWiresBothActions() {
        val activity = Robolectric.buildActivity(TestHostActivity::class.java).setup().get()
        var accepted = false
        var dismissed = false
        val (panel, content) =
            UpdatePromptPanel.panel(
                context = activity,
                version = Version(1, 2, 60),
                picture = false,
                onUpdate = { accepted = true },
                onNotNow = { dismissed = true },
            )
        assertSame(panel, content.parent)
        assertTrue(content.updateButton.isFocusable)
        val notNow = content.children.single { it.isFocusable && it !== content.updateButton }
        content.updateButton.performClick()
        assertTrue("Update should only accept", accepted && !dismissed)
        accepted = false
        notNow.performClick()
        assertTrue("Not now should only dismiss", dismissed && !accepted)
    }

    private fun collectPreferences(group: androidx.preference.PreferenceGroup): List<Preference> {
        val out = mutableListOf<Preference>()
        for (i in 0 until group.preferenceCount) {
            val pref = group.getPreference(i)
            out += pref
            if (pref is androidx.preference.PreferenceGroup) out += collectPreferences(pref)
        }
        return out
    }

    private fun collectTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView && !view.text.isNullOrBlank()) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += collectTexts(view.getChildAt(i))
        }
        return out
    }
}
