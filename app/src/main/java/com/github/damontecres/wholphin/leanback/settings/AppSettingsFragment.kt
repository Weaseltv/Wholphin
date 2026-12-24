package com.github.damontecres.wholphin.leanback.settings

import android.app.Dialog
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.datastore.core.DataStore
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import coil3.SingletonImageLoader
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.kids.KidSessionGateImpl
import com.github.damontecres.wholphin.kids.PinCheckResult
import com.github.damontecres.wholphin.kids.PinRules
import com.github.damontecres.wholphin.leanback.theme.dp
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppSwitchPreference
import com.github.damontecres.wholphin.preferences.ExoPlayerPreferences
import com.github.damontecres.wholphin.preferences.ExperimentalPreference
import com.github.damontecres.wholphin.preferences.MpvPreferences
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.preferences.SkipSegmentPreferences
import com.github.damontecres.wholphin.preferences.advancedPreferences
import com.github.damontecres.wholphin.preferences.basicPreferences
import com.github.damontecres.wholphin.preferences.experimentalPreferences
import com.github.damontecres.wholphin.preferences.kidHiddenPreferences
import com.github.damontecres.wholphin.preferences.updatePlaybackPreferences
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.Release
import com.github.damontecres.wholphin.services.RequestStatusRepository
import com.github.damontecres.wholphin.services.SeerrConnectionStatus
import com.github.damontecres.wholphin.services.SeerrServerRepository
import com.github.damontecres.wholphin.services.UpdateChecker
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkTour
import com.github.damontecres.wholphin.ui.nav.Destination
import com.github.damontecres.wholphin.ui.preferences.LocaleChoiceViewModel
import com.github.damontecres.wholphin.ui.preferences.PreferenceGroup
import com.github.damontecres.wholphin.ui.preferences.PreferenceScreenOption
import com.github.damontecres.wholphin.ui.preferences.PreferencesViewModel
import com.github.damontecres.wholphin.ui.setup.UpdateViewModel
import com.github.damontecres.wholphin.ui.setup.seerr.SwitchSeerrViewModel
import com.github.damontecres.wholphin.ui.setup.userGuideUrl
import com.github.damontecres.wholphin.util.DataLoadingState
import com.github.damontecres.wholphin.util.ExceptionHandler
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.Version
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Locale
import javax.inject.Inject

/**
 * Settings (`Destination.Settings`) on Leanback Preference (no-Compose UI, 2026-11-22): every
 * [PreferenceScreenOption] (basic, advanced, ExoPlayer, MPV, skip segments, experimental), built from
 * the definitions in `preferences/AppPreference.kt` with the special rows the old `PreferencesContent` had: install
 * update, installed version (release notes; long press opens Debug), the tour, image cache, side menu pins, profile
 * protection and the kid-protection switch-off, sign-in, request notifications, Seerr, Quick Connect,
 * external player, interface language, experimental features and mpv.conf.
 *
 * The panel sits on the right 40%; while an "Install update" row has focus the release notes show beside it.
 *
 * In the WeaselPlex settings look the page is a whole page in the phone app's design (Option B, 2026-12-03): the main
 * Settings page shows the Status card and Help in its start column and the Categories hub (Interface, Playback,
 * Profile, About, Advanced settings) and Requests in its end column; each category opens a level of its own with the
 * same rows the basic screen had, in two columns (About: its rows, and the release notes beside them).
 */
@AndroidEntryPoint
class AppSettingsFragment : SettingsPageFragment() {
    private val viewModel: PreferencesViewModel by viewModels()
    private val updateViewModel: UpdateViewModel by viewModels()
    private val seerrViewModel: SwitchSeerrViewModel by viewModels()
    private val localeViewModel: LocaleChoiceViewModel by viewModels()

    @Inject lateinit var kidSessionGate: KidSessionGateImpl

    @Inject lateinit var requestStatus: RequestStatusRepository

    @Inject lateinit var coachMarkTour: dagger.Lazy<CoachMarkTour>

    @Inject lateinit var userGuideLinkApi: dagger.Lazy<UserGuideLinkApi>

    @Inject lateinit var serverRepository: ServerRepository

    @Inject lateinit var navigationManager: NavigationManager

    @Inject lateinit var preferenceDataStore: DataStore<AppPreferences>

    @Inject lateinit var updateChecker: UpdateChecker

    @Inject lateinit var seerrServerRepository: SeerrServerRepository

    private val option: PreferenceScreenOption get() = requireDestination<Destination.Settings>().screen

    private var prefs: AppPreferences? = null
    private var kidSession = false
    private var cacheSummary: String = ""
    private var lastBackend: PlayerBackend? = null
    private var lastUpdateKey: Pair<String, Boolean>? = null
    private var updateRowsFocused = 0
    private var notesPane: View? = null
    private var notesText: TextView? = null
    private val dialogs = mutableListOf<Dialog>()
    private var refreshPosted = false
    private var initialSideEffectsPosted = false
    private var wantExternalPlayersCollector = false
    private var collectingExternalPlayers = false
    private var wantLocaleCollector = false
    private var collectingLocale = false
    private var wantProfileCollectors = false
    private var collectingProfile = false
    private var wantReleaseNotesCollector = false
    private var collectingReleaseNotes = false
    private var wantSeerrConnectionCollector = false
    private var collectingSeerrConnection = false
    private var wantSeerrLoginCollector = false
    private var collectingSeerrLogin = false
    private var wantQuickConnectCollector = false
    private var collectingQuickConnect = false
    private var wantUpdateCollector = false
    private var collectingUpdate = false
    private var updateVmReady = false
    private val runRefreshScreens =
        Runnable {
            refreshPosted = false
            if (isAdded && view != null) refreshScreens()
        }
    private val runInitialSideEffects =
        Runnable {
            initialSideEffectsPosted = false
            if (isAdded && view != null) prefs?.let(::onPreferences)
        }

    private fun scheduleRefreshScreens() {
        val v = view ?: return
        if (refreshPosted) return
        refreshPosted = true
        v.post(runRefreshScreens)
    }

    override val rootScreenKey: String = ROOT
    override val wrapAroundRows: Boolean = true
    override val fullScreen: Boolean = true

    override fun screenTitle(key: String): CharSequence =
        getString(
            when (key) {
                NAV_PINS -> R.string.nav_drawer_pins
                SEERR_LOGIN -> R.string.seerr_login
                CAT_INTERFACE -> R.string.ui_interface
                CAT_PLAYBACK -> R.string.playback
                CAT_PROFILE -> R.string.profile
                CAT_ABOUT -> R.string.about
                else -> option.titleRes
            },
        )

    /** The main page's hub (the basic screen in the full page) */
    private val showsHub: Boolean get() = isFullScreen && option == PreferenceScreenOption.BASIC

    override fun columnCount(key: String): Int =
        when (key) {
            ROOT -> if (showsHub || option.groups.size > 1) 2 else 1
            CAT_PLAYBACK, CAT_ABOUT -> 2
            else -> 1
        }

    override fun placesColumns(key: String): Boolean = isFullScreen && ((key == ROOT && showsHub) || key == CAT_ABOUT)

    override fun onListViewCreated(
        fragment: SettingsListFragment,
        grid: androidx.leanback.widget.VerticalGridView,
    ) {
        super.onListViewCreated(fragment, grid)
        // The hub's columns move only when they must, and never leave CATEGORIES half under the rule
        if (showsHub && fragment.screenKey == ROOT) SettingsHubScroll.install(grid)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = initialAppPreferences
        kidSession = kidSessionGate.isKidSession.value
    }

    private val installedVersion: Version get() = cachedInstalledVersion

    private val release: Release?
        get() =
            (if (updateVmReady) updateViewModel.state.value.release else null)
                ?: updateChecker.prompt.value
                ?: cachedUpdateCheck
                    ?.takeIf {
                        it.updateUrl == prefs?.updateUrl.orEmpty() &&
                            System.currentTimeMillis() - it.checkedAtMs in 0 until UPDATE_CACHE_TTL_MS
                    }?.release

    private val updateAvailable: Boolean
        get() = release?.version?.isGreaterThan(installedVersion) ?: false

    private val showUpdate: Boolean
        get() =
            UpdateChecker.ACTIVE &&
                option == PreferenceScreenOption.BASIC &&
                prefs?.autoCheckForUpdates == true &&
                updateAvailable

    override fun buildScreen(
        fragment: SettingsListFragment,
        key: String,
        screen: PreferenceScreen,
    ) {
        when (key) {
            NAV_PINS -> NavDrawerPinsScreen.build(this, fragment, screen)
            SEERR_LOGIN -> buildSeerrLogin(fragment, screen)
            CAT_INTERFACE, CAT_PLAYBACK, CAT_PROFILE -> buildCategory(fragment, key, screen)
            CAT_ABOUT -> buildAbout(fragment, screen)
            else -> if (showsHub) buildHub(fragment, screen) else buildRoot(fragment, screen)
        }
    }

    /** The binder of a level's rows, with this page's special rows */
    private fun newBinder(fragment: SettingsListFragment): AppPreferenceBinder<AppPreferences> {
        val binder =
            AppPreferenceBinder<AppPreferences>(
                fragment = fragment,
                accent = accent,
                current = { prefs },
                update = { transform ->
                    pageScope.launch(ExceptionHandler()) { preferenceDataStore.updateData { transform(it) } }
                },
                navigate = navigationManager::navigateTo,
                onClickable = {},
                hidden = ::hidden,
            )
        binder.special = { pref -> special(fragment, binder, pref) }
        binder.afterAdd = { pref, _, parent -> afterAdd(fragment, pref, parent) }
        return binder
    }

    private fun buildRoot(
        fragment: SettingsListFragment,
        screen: PreferenceScreen,
    ) {
        ensureProfileCollectors()
        val ctx = fragment.preferenceManager.context
        val binder = newBinder(fragment)
        if (option == PreferenceScreenOption.BASIC && UpdateChecker.ACTIVE) {
            ensureUpdateCollector()
            // The release found by the update check, above the groups
            val install =
                SettingsClickPreference(ctx).apply {
                    key = INSTALL_ROW
                    accent = this@AppSettingsFragment.accent
                    title = getString(R.string.install_update)
                    onClick = { navigationManager.navigateTo(Destination.UpdateApp()) }
                    onFocusChange = ::onUpdateRowFocus
                }
            screen.addPreference(install)
            fragment.onRefresh {
                install.isVisible = showUpdate
                install.summary = release?.version?.toString()
            }
        }
        binder.addGroups(screen, option.groups)
    }

    /** The basic screen's group titled [title], if it is there */
    private fun basicGroup(title: Int): PreferenceGroup<AppPreferences>? = basicPreferences.firstOrNull { it.title == title }

    /** A section label with its card ([SettingsCards]) */
    private fun section(
        fragment: SettingsListFragment,
        key: String,
        title: CharSequence,
    ): SettingsCategory =
        SettingsCategory(fragment.preferenceManager.context).apply {
            this.key = key
            this.title = title
            accent = this@AppSettingsFragment.accent
        }

    /**
     * The main Settings page in the full page (Option B): the start column has the release found by the update check
     * (while there is one), the Status card and Help; the end column the Categories hub and Requests. Every row of the
     * basic screen stays reachable: the hub rows open the groups as levels ([buildCategory], [buildAbout]).
     */
    private fun buildHub(
        fragment: SettingsListFragment,
        screen: PreferenceScreen,
    ) {
        val ctx = fragment.preferenceManager.context
        val binder = newBinder(fragment)
        if (fragment.column == 0) {
            if (UpdateChecker.ACTIVE) {
                val updates = section(fragment, "hub.updates", getString(R.string.updates))
                screen.addPreference(updates)
                val install =
                    SettingsClickPreference(ctx).apply {
                        key = INSTALL_ROW
                        accent = this@AppSettingsFragment.accent
                        title = getString(R.string.install_update)
                        hubIcon = SettingsIcons.REFRESH
                        chevron = true
                        onClick = { navigationManager.navigateTo(Destination.UpdateApp()) }
                    }
                updates.addPreference(install)
                fragment.onRefresh {
                    updates.isVisible = showUpdate
                    install.isVisible = showUpdate
                    install.trailingText = release?.version?.toString()
                }
            }
            val status = section(fragment, "hub.status", getString(R.string.settings_status))
            screen.addPreference(status)
            val card =
                SettingsStatusCardPreference(ctx).apply {
                    key = "hub.status.card"
                    accent = this@AppSettingsFragment.accent
                }
            status.addPreference(card)
            fragment.onRefresh {
                val current = serverRepository.current.value
                card.connected = current != null
                card.profileName = current?.user?.shownName
                card.serverHost =
                    current?.server?.url?.let { url ->
                        android.net.Uri
                            .parse(url)
                            .host ?: url
                    }
            }
            basicGroup(R.string.coach_help)?.let { group ->
                val help = section(fragment, "hub.help", getString(group.title))
                screen.addPreference(help)
                group.preferences.forEachIndexed { index, pref ->
                    val row = binder.add(help, pref, "$HUB_HELP_ROW$index") { !hidden(pref) }
                    (row as? SettingsClickPreference)?.apply {
                        hubIcon = if (pref == AppPreference.CoachMarkTour) SettingsIcons.TOUR else SettingsIcons.HELP
                        summary = null
                    }
                }
            }
        } else {
            val categories = section(fragment, "hub.categories", getString(R.string.settings_categories))
            screen.addPreference(categories)

            fun hubRow(
                key: String,
                title: CharSequence,
                icon: Int,
                trailing: CharSequence? = null,
                onClick: () -> Unit,
            ) = SettingsClickPreference(ctx).also { row ->
                row.key = key
                row.accent = accent
                row.title = title
                row.hubIcon = icon
                row.trailingText = trailing
                row.chevron = true
                row.onClick = onClick
                categories.addPreference(row)
            }
            if (basicGroup(R.string.ui_interface) != null) {
                hubRow("hub.interface", getString(R.string.ui_interface), SettingsIcons.INTERFACE) { openScreen(CAT_INTERFACE) }
            }
            if (basicGroup(R.string.playback) != null || basicGroup(R.string.next_up) != null) {
                hubRow("hub.playback", getString(R.string.playback), SettingsIcons.PLAYBACK) { openScreen(CAT_PLAYBACK) }
            }
            if (basicGroup(R.string.profile_specific_settings) != null) {
                hubRow("hub.profile", getString(R.string.profile), SettingsIcons.PROFILE) { openScreen(CAT_PROFILE) }
            }
            if (basicGroup(R.string.about) != null) {
                hubRow(
                    "hub.about",
                    getString(R.string.about),
                    SettingsIcons.ABOUT,
                    trailing = installedVersion.toString(),
                ) { openScreen(CAT_ABOUT) }
            }
            val more = basicGroup(R.string.more)?.preferences.orEmpty()
            if (AppPreference.AdvancedSettings in more) {
                hubRow("hub.advanced", getString(R.string.settings_advanced), SettingsIcons.ADVANCED) {
                    navigationManager.navigateTo(AppPreference.AdvancedSettings.destination)
                }
            }
            // Request notifications (and, where it shows, the Seerr server)
            val requestRows = more.filter { it != AppPreference.AdvancedSettings }
            if (requestRows.isNotEmpty()) {
                val requests = section(fragment, "hub.requests", getString(R.string.settings_requests))
                screen.addPreference(requests)
                val rows =
                    requestRows.mapIndexed { index, pref ->
                        binder.add(requests, pref, "hub.requests.$index") { !hidden(pref) }.also { row ->
                            if (pref == AppPreference.RequestNotifications) row.summary = null
                        }
                    }
                fragment.onRefresh { requests.isVisible = rows.any { it.isVisible } }
            }
        }
    }

    /** Definitions this page hides (kid sessions, the always-on sign-in) */
    private fun hidden(pref: AppPreference<AppPreferences, *>): Boolean =
        (kidSession && BuildConfig.KID_PROFILES_ENABLED && pref in kidHiddenPreferences) ||
            (pref == AppPreference.SignInAuto && signInAlwaysOn)

    /** A category of the hub as a level: its groups of the basic screen, split over the two columns */
    private fun buildCategory(
        fragment: SettingsListFragment,
        key: String,
        screen: PreferenceScreen,
    ) {
        if (key == CAT_INTERFACE || key == CAT_PROFILE) ensureProfileCollectors()
        val groups =
            when (key) {
                CAT_INTERFACE -> {
                    listOfNotNull(basicGroup(R.string.ui_interface))
                }

                // Playback's rows are the skip buttons' steps (the "Skip" card), next to Next Up
                CAT_PLAYBACK -> {
                    listOfNotNull(basicGroup(R.string.playback)?.copy(title = R.string.skip), basicGroup(R.string.next_up))
                }

                else -> {
                    listOfNotNull(basicGroup(R.string.profile_specific_settings))
                }
            }
        newBinder(fragment).addGroups(screen, groups, keyPrefix = "$key.")
    }

    /**
     * About as a level: the installed version and the update row in the start column, the release notes in the end
     * column (the update's notes while there is one, which showed beside a focused "Install update" row; otherwise the
     * installed version's)
     */
    private fun buildAbout(
        fragment: SettingsListFragment,
        screen: PreferenceScreen,
    ) {
        ensureReleaseNotesCollector()
        if (UpdateChecker.ACTIVE) ensureUpdateCollector()
        if (fragment.column == 0) {
            newBinder(fragment).addGroups(screen, listOfNotNull(basicGroup(R.string.about)), keyPrefix = "$CAT_ABOUT.")
            return
        }
        val ctx = fragment.preferenceManager.context
        val section = section(fragment, "about.notes", getString(R.string.settings_release_notes))
        screen.addPreference(section)
        val notes =
            SettingsNotesPreference(ctx).apply {
                key = "about.notes.card"
                accent = this@AppSettingsFragment.accent
            }
        section.addPreference(notes)
        if (!(release != null && updateAvailable) && viewModel.releaseNotes.value == DataLoadingState.Pending) {
            viewModel.fetchReleaseNotes()
        }
        fragment.onRefresh {
            val update = release?.takeIf { updateAvailable }
            if (update != null) {
                notes.notes = SettingsMarkdown.render(ctx, update.content)
                return@onRefresh
            }
            notes.notes =
                when (val state = viewModel.releaseNotes.value) {
                    is DataLoadingState.Error -> "Error: ${state.message ?: state.exception?.localizedMessage}"
                    DataLoadingState.Pending, DataLoadingState.Loading -> getString(R.string.loading)
                    is DataLoadingState.Success -> SettingsMarkdown.render(ctx, state.data.content)
                }
        }
    }

    private val signInAlwaysOn: Boolean
        get() = BuildConfig.KID_PROFILES_ENABLED && viewModel.multiProfile.value

    /** Rows added right after a definition's row (the kid-protection switch-off, the always-on sign-in) */
    private fun afterAdd(
        fragment: SettingsListFragment,
        pref: AppPreference<AppPreferences, *>,
        parent: androidx.preference.PreferenceGroup,
    ) {
        val ctx = fragment.preferenceManager.context
        when (pref) {
            AppPreference.ProtectProfilePreference -> {
                val row =
                    SettingsClickPreference(ctx).apply {
                        key = "turnOffProtection"
                        accent = this@AppSettingsFragment.accent
                        title = getString(R.string.kid_turn_off_protection)
                        summary = getString(R.string.kid_turn_off_protection_summary)
                        onClick = ::onTurnOffProtection
                    }
                parent.addPreference(row)
                fragment.onRefresh { row.isVisible = viewModel.canTurnOffProtection.value }
            }

            AppPreference.SignInAuto -> {
                // Plan 4.5: with more than one profile the profile screen always shows
                val row =
                    SettingsClickPreference(ctx).apply {
                        key = "signInAlwaysOn"
                        accent = this@AppSettingsFragment.accent
                        title = getString(pref.title)
                        summary = getString(R.string.kid_sign_in_auto_always_on)
                    }
                parent.addPreference(row)
                fragment.onRefresh { row.isVisible = signInAlwaysOn }
            }

            else -> {}
        }
    }

    /** The rows the old PreferencesContent handled itself; null uses the generic row */
    private fun special(
        fragment: SettingsListFragment,
        binder: AppPreferenceBinder<AppPreferences>,
        pref: AppPreference<AppPreferences, *>,
    ): Preference? {
        val ctx = fragment.preferenceManager.context
        return when (pref) {
            AppPreference.InstalledVersion -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(R.string.installed_version)
                    summary = installedVersion.toString()
                    onClick = ::showVersionDialog
                    onLongClick = { navigationManager.navigateTo(Destination.Debug) }
                }
            }

            AppPreference.Update -> {
                ensureUpdateCollector()
                SettingsClickPreference(ctx).also { row ->
                    row.onClick = {
                        if (release != null && updateAvailable) {
                            navigationManager.navigateTo(Destination.UpdateApp())
                        } else {
                            cachedUpdateCheck = null
                            ensureUpdateCollector()
                            updateViewModel.init(forceRefresh = true)
                        }
                    }
                    row.onLongClick = { navigationManager.navigateTo(Destination.UpdateApp()) }
                    row.onFocusChange = ::onUpdateRowFocus
                    fragment.onRefresh {
                        row.title =
                            getString(
                                when {
                                    release != null && updateAvailable -> R.string.install_update
                                    prefs?.autoCheckForUpdates == false && release == null -> R.string.check_for_updates
                                    else -> R.string.no_update_available
                                },
                            )
                        row.summary = if (updateAvailable) release?.version?.toString() else null
                    }
                }
            }

            AppPreference.UserGuide -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(pref.title)
                    summary = pref.summary(ctx, null)
                    onClick = { userGuideUrl()?.let(::openUserGuide) }
                }
            }

            AppPreference.CoachMarkTour -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(pref.title)
                    summary = pref.summary(ctx, null)
                    onClick = {
                        coachMarkTour.get().start()
                        navigationManager.goToHome()
                    }
                }
            }

            AppPreference.ClearImageCache -> {
                updateCacheUsage()
                SettingsClickPreference(ctx).also { row ->
                    row.title = getString(pref.title)
                    row.onClick = {
                        val appContext = requireContext().applicationContext
                        viewLifecycleOwner.lifecycleScope.launch {
                            val loader = SingletonImageLoader.get(appContext)
                            loader.memoryCache?.clear()
                            withContext(WholphinDispatchers.IO) {
                                loader.diskCache?.clear()
                            }
                            updateCacheUsage()
                        }
                    }
                    fragment.onRefresh { row.summary = cacheSummary }
                }
            }

            AppPreference.UserPinnedNavDrawerItems -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(pref.title)
                    summary = pref.summary(ctx, null)
                    onClick = { openScreen(NAV_PINS) }
                }
            }

            AppPreference.SendAppLogs -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(pref.title)
                    summary = pref.summary(ctx, null)
                    onClick = { viewModel.sendAppLogs() }
                }
            }

            AppPreference.ProtectProfilePreference -> {
                protectionRow(fragment, pref)
            }

            AppPreference.RequestNotifications -> {
                SettingsSwitchPreference(ctx).also { row ->
                    row.title = getString(R.string.request_notifications)
                    row.summary = REQUEST_NOTIFICATIONS_SUMMARY
                    row.setOnPreferenceChangeListener { _, newValue ->
                        requestStatus.setNotificationsEnabled(newValue as Boolean)
                        true
                    }
                    fragment.onRefresh { row.isChecked = requestStatus.state.value.notifications.enabled }
                }
            }

            AppPreference.SeerrIntegration -> {
                ensureSeerrConnectionCollector()
                SettingsClickPreference(ctx).also { row ->
                    row.title = getString(pref.title)
                    row.onClick = ::onSeerrClick
                    fragment.onRefresh {
                        row.summary =
                            getString(
                                when (seerrServerRepository.connection.value) {
                                    is SeerrConnectionStatus.Error -> R.string.voice_error_server
                                    SeerrConnectionStatus.NotConfigured -> R.string.requests_not_connected
                                    is SeerrConnectionStatus.Expired -> R.string.pending
                                    is SeerrConnectionStatus.Success -> R.string.enabled
                                },
                            )
                    }
                }
            }

            AppPreference.QuickConnect -> {
                SettingsClickPreference(ctx).apply {
                    title = getString(pref.title)
                    summary = pref.summary(ctx, null)
                    onClick = {
                        if (serverRepository.currentUser != null) {
                            ensureQuickConnectCollector()
                            viewModel.resetQuickConnectStatus()
                            openOverlay(QuickConnectPage())
                        }
                    }
                }
            }

            AppPreference.ExternalPlayerApp -> {
                externalPlayerRow(fragment, binder, pref)
            }

            AppPreference.UserInterfaceLanguage -> {
                languageRow(fragment)
            }

            ExperimentalPreference.Enable -> {
                experimentalRow(fragment, binder, pref as AppSwitchPreference<AppPreferences>)
            }

            AppPreference.MpvConfFile -> {
                mpvConfRow(fragment, pref)
            }

            else -> {
                null
            }
        }
    }

    /** None / Require PIN / Require login, with the kid-profile rules (plan 4.2) and the account PIN (contract 11.2) */
    private fun protectionRow(
        fragment: SettingsListFragment,
        pref: AppPreference<AppPreferences, *>,
    ): Preference {
        val ctx = fragment.preferenceManager.context
        val labels = listOf(R.string.none, R.string.require_pin_code, R.string.require_login).map(ctx::getString)
        return SettingsListPreference(ctx).also { row ->
            row.title = getString(pref.title)
            row.dialogTitle = row.title
            row.entries = Array<CharSequence>(labels.size) { labels[it] }
            row.entryValues = arrayOf<CharSequence>("0", "1", "2")
            fragment.onRefresh {
                val user = viewModel.currentUser.value
                val index =
                    when {
                        user?.requireLogin == true -> 2
                        user?.hasPin == true -> 1
                        else -> 0
                    }
                row.value = index.toString()
                row.summary = labels[index]
            }
            row.setOnPreferenceChangeListener { _, newValue ->
                val user = viewModel.currentUser.value ?: return@setOnPreferenceChangeListener false
                val choice = (newValue as String).toInt()
                if (BuildConfig.KID_PROFILES_ENABLED && viewModel.deviceProtected.value && user.isProtected && choice != 1) {
                    // Owner 2026-12-24: on a TV with kids the PIN goes only after a warning (none for signing in every
                    // time, which keeps kids out too) and the PIN itself
                    if (choice == 2) {
                        // Already so without a PIN: nothing to change
                        if (user.hasPin) viewModel.refreshAccountPin { showRemovePinFlow(requireLogin = true) }
                    } else {
                        showConfirmDialog(
                            requireContext(),
                            accent,
                            getString(R.string.no_pin_warning_title, user.shownName.orEmpty()),
                            getString(R.string.no_pin_warning),
                            focusCancel = true,
                        ) { viewModel.refreshAccountPin { showRemovePinFlow(requireLogin = false) } }
                    }
                    return@setOnPreferenceChangeListener false
                }
                when (choice) {
                    0 -> {
                        viewModel.removeLoginAndPin(user)
                    }

                    1 -> {
                        // Contract 11.2: the account's PIN first, so the flow asks for the PIN that is current
                        viewModel.refreshAccountPin { showSetPinFlow() }
                    }

                    else -> {
                        viewModel.setRequireLogin(user)
                    }
                }
                // The row shows the saved state when the profile changes
                false
            }
        }
    }

    private fun showSetPinFlow() {
        if (view == null) return
        val user = viewModel.currentUser.value ?: return
        SettingsSetPinFlow(
            context = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            currentPin = user.pin,
            onAddPin = {
                // Saved in the background, the account first; a failure says so and changes nothing
                viewModel.setPin(user, it)
                true
            },
            onRemovePin = { viewModel.setPin(user, null) },
            onDismiss = {},
            allowRemove = !(BuildConfig.KID_PROFILES_ENABLED && viewModel.deviceProtected.value),
            checkCurrentPin = { viewModel.checkOwnPin(user, it) },
        ).show()
    }

    /** The current PIN, then it is removed on a TV with kids (owner 2026-12-24) */
    private fun showRemovePinFlow(requireLogin: Boolean) {
        if (view == null) return
        val user = viewModel.currentUser.value ?: return
        if (!user.hasPin) {
            // They signed in every time instead of a PIN, or the PIN was removed elsewhere: none to enter
            viewModel.removePinOnKidTv(user, requireLogin)
            return
        }
        SettingsSetPinFlow(
            context = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            currentPin = user.pin,
            onAddPin = { true },
            onRemovePin = { viewModel.removePinOnKidTv(user, requireLogin) },
            onDismiss = {},
            checkCurrentPin = { viewModel.checkOwnPin(user, it) },
        ).show()
    }

    /** "Turn off kid protection on this TV": the adult's PIN, checked by the gate (review round 5) */
    private fun onTurnOffProtection() {
        val user = viewModel.currentUser.value ?: return
        if (!user.hasPin) {
            viewLifecycleOwner.lifecycleScope.launch {
                if (viewModel.goesWithoutPin(user)) {
                    confirmTurnOffProtection(user)
                } else {
                    toast(getString(R.string.kid_protection_needs_pin), long = true)
                }
            }
            return
        }
        viewModel.refreshAccountPin { showTurnOffProtectionPin() }
    }

    /** The same for a grown-up who goes without a PIN by choice: just a question */
    private fun confirmTurnOffProtection(user: JellyfinUser) {
        val failed = { toast(getString(R.string.kid_protection_not_turned_off), long = true) }
        showConfirmDialog(requireContext(), accent, getString(R.string.kid_turn_off_protection), null) {
            viewModel.turnOffKidProtection(user, pin = null, onError = failed) { _, turnedOff ->
                if (turnedOff) toast(getString(R.string.kid_protection_turned_off), long = true) else failed()
            }
        }
    }

    private fun showTurnOffProtectionPin() {
        if (view == null) return
        val user = viewModel.currentUser.value ?: return
        val ctx = requireContext()
        var dialog: SettingsPinDialog? = null
        var wrong = false
        var lockedUntil = 0L
        val pinDialog =
            SettingsPinDialog(
                ctx,
                viewLifecycleOwner.lifecycleScope,
                onSubmit = { pin ->
                    wrong = false
                    viewModel
                        .turnOffKidProtection(
                            user,
                            pin,
                            onError = { dialog?.message = ctx.getString(R.string.kids_error_generic) },
                        ) { result, turnedOff ->
                            when {
                                turnedOff -> {
                                    dialog?.dismiss()
                                    toast(ctx.getString(R.string.kid_protection_turned_off), long = true)
                                }

                                result is PinCheckResult.Wrong -> {
                                    wrong = true
                                    dialog?.message = ctx.getString(R.string.kid_pin_wrong, result.attemptsBeforeLockout)
                                }

                                result is PinCheckResult.LockedOut -> {
                                    wrong = true
                                    val seconds = ((result.retryAtMillis - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
                                    dialog?.message = ctx.getString(R.string.kid_pin_locked_out, seconds)
                                    lockedUntil = result.retryAtMillis
                                    dialog?.lockedUntilMillis = lockedUntil
                                }

                                else -> {
                                    dialog?.dismiss()
                                    toast(ctx.getString(R.string.kid_protection_not_turned_off), long = true)
                                }
                            }
                        }.join()
                    if (wrong) SettingsPinOutcome.WRONG else SettingsPinOutcome.OTHER
                },
                // Dismissed (or Settings closed with it up): a PIN still being checked turns nothing off
                onDismiss = { viewModel.cancelTurnOffKidProtection() },
            ).apply {
                pinTitle = ctx.getString(R.string.kid_turn_off_protection)
                prompt = pinPromptFor(ctx, user.shownName)
                length = PinRules.entryLength(user.pin)
            }
        dialog = pinDialog
        track(pinDialog).show()
    }

    private fun externalPlayerRow(
        fragment: SettingsListFragment,
        binder: AppPreferenceBinder<AppPreferences>,
        pref: AppPreference<AppPreferences, *>,
    ): Preference {
        viewModel.loadExternalPlayersIfNeeded()
        ensureExternalPlayersCollector()
        val ctx = fragment.preferenceManager.context

        @Suppress("UNCHECKED_CAST")
        val stringPref = pref as AppPreference<AppPreferences, String>
        return SettingsListPreference(ctx).also { row ->
            row.title = getString(pref.title)
            row.dialogTitle = row.title
            row.setOnPreferenceChangeListener { _, newValue ->
                val players = viewModel.externalPlayers.value
                val identifier = players.getOrNull((newValue as String).toInt())?.identifier ?: ""
                binder.save(stringPref, identifier)
            }
            fragment.onRefresh {
                val players = viewModel.externalPlayers.value
                val iconSize = ctx.dp(40)
                // Each app with its icon, 40dp wide, as the old choice dialog showed them
                row.entries =
                    players
                        .map<_, CharSequence> { player ->
                            val icon = player.icon
                            if (icon == null) {
                                player.name
                            } else {
                                SpannableStringBuilder("  ${player.name}").apply {
                                    val drawable = BitmapDrawable(ctx.resources, icon)
                                    val height = (iconSize * icon.height.toFloat() / icon.width.coerceAtLeast(1)).toInt()
                                    drawable.setBounds(0, 0, iconSize, height)
                                    setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                }
                            }
                        }.toTypedArray()
                row.entryValues = Array<CharSequence>(players.size) { it.toString() }
                val value = prefs?.let { stringPref.getter(it) }
                val index = players.indexOfFirst { it.identifier == value }.takeIf { it >= 0 } ?: 0
                if (players.isNotEmpty()) row.value = index.toString()
                row.summary = players.getOrNull(index)?.name
            }
        }
    }

    /** The interface language: the app's locales by their own name, with the English name below */
    private fun languageRow(fragment: SettingsListFragment): Preference {
        localeViewModel.loadAvailableLocalesIfNeeded()
        ensureLocaleCollector()
        val ctx = fragment.preferenceManager.context
        return SettingsListPreference(ctx).also { row ->
            row.title = getString(R.string.user_interface_language)
            row.dialogTitle = row.title
            row.setOnPreferenceChangeListener { _, newValue ->
                localeViewModel.changeLocale(Locale.forLanguageTag(newValue as String))
                false
            }
            fragment.onRefresh {
                val state = localeViewModel.state.value
                row.entries =
                    state.availableLocales
                        .map { AppPreferenceBinder.withSubtitle(it.getDisplayName(it), it.getDisplayName(Locale.ENGLISH)) }
                        .toTypedArray()
                row.entryValues = Array<CharSequence>(state.availableLocales.size) { state.availableLocales[it].toLanguageTag() }
                if (state.availableLocales.isNotEmpty()) row.value = state.userLocale.toLanguageTag()
                val locale =
                    viewModel.currentUser.value
                        ?.uiLanguage
                        ?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
                row.summary = locale.getDisplayName(locale)
            }
        }
    }

    /** Turning experimental features on asks first */
    private fun experimentalRow(
        fragment: SettingsListFragment,
        binder: AppPreferenceBinder<AppPreferences>,
        pref: AppSwitchPreference<AppPreferences>,
    ): Preference =
        SettingsSwitchPreference(fragment.preferenceManager.context).also { row ->
            row.title = getString(pref.title)
            fragment.onRefresh {
                prefs?.let {
                    row.isChecked = pref.getter(it)
                    row.summary = pref.summary(fragment.preferenceManager.context, row.isChecked)
                }
            }
            row.setOnPreferenceChangeListener { _, newValue ->
                if (newValue == false) {
                    binder.save(pref, false)
                } else {
                    track(
                        showConfirmDialog(
                            requireContext(),
                            accent,
                            getString(R.string.confirm_enable_experimental_title),
                            getString(R.string.confirm_enable_experimental_body),
                            onConfirm = { binder.save(pref, true) },
                        ),
                    )
                    false
                }
            }
        }

    /** mpv.conf in the app's files, edited as text (10 lines, asks before discarding changes) */
    private fun mpvConfRow(
        fragment: SettingsListFragment,
        pref: AppPreference<AppPreferences, *>,
    ): Preference {
        val ctx = fragment.preferenceManager.context
        val file = File(ctx.filesDir, "mpv.conf")
        return SettingsEditTextPreference(ctx).apply {
            title = getString(pref.title)
            dialogTitle = title
            maxLines = 10
            confirmDiscard = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            beforeOpen = { text = if (file.exists()) file.readText() else "" }
            setOnPreferenceChangeListener { _, newValue ->
                file.writeText(newValue as String)
                true
            }
        }
    }

    private fun onSeerrClick() {
        ensureSeerrLoginCollector()
        val ctx = requireContext()
        when (val conn = seerrServerRepository.connection.value) {
            is SeerrConnectionStatus.Error -> {
                val body = "${conn.server.url}\n\n${ctx.getString(R.string.voice_error_server)}: ${conn.ex.localizedMessage}"
                track(
                    showConfirmDialog(ctx, accent, getString(R.string.remove_seerr_server), body, bodyColor = errorColor()) {
                        seerrViewModel.removeServer()
                    },
                )
            }

            SeerrConnectionStatus.NotConfigured -> {
                openScreen(SEERR_LOGIN)
            }

            is SeerrConnectionStatus.Expired -> {
                track(
                    showConfirmDialog(ctx, accent, getString(R.string.remove_seerr_server), conn.current.server.url) {
                        seerrViewModel.removeServer()
                    },
                )
            }

            is SeerrConnectionStatus.Success -> {
                track(
                    showConfirmDialog(ctx, accent, getString(R.string.remove_seerr_server), conn.current.server.url) {
                        seerrViewModel.removeServer()
                    },
                )
            }
        }
    }

    private fun errorColor(): Int = com.github.damontecres.wholphin.leanback.theme.AppTheme.palette.error

    /** The Seerr sign-in choice (the old `ChooseSeerrLoginType`); Quick Connect is never offered here */
    private fun buildSeerrLogin(
        fragment: SettingsListFragment,
        screen: PreferenceScreen,
    ) {
        ensureSeerrLoginCollector()
        val ctx = fragment.preferenceManager.context
        listOf(
            R.string.api_key to SeerrServerPage.METHOD_API_KEY,
            R.string.seerr_jellyfin_user to SeerrServerPage.METHOD_JELLYFIN,
            R.string.seerr_local_user to SeerrServerPage.METHOD_LOCAL,
        ).forEach { (title, method) ->
            screen.addPreference(
                SettingsClickPreference(ctx).apply {
                    key = "seerr.$method"
                    accent = this@AppSettingsFragment.accent
                    this.title = getString(title)
                    onClick = {
                        seerrViewModel.resetStatus()
                        openOverlay(SeerrServerPage.newInstance(method))
                    }
                },
            )
        }
    }

    /** Release notes of the installed version (the old version dialog) */
    private fun showVersionDialog() {
        viewModel.fetchReleaseNotes()
        val ctx = requireContext()
        val dialog = SettingsDialog(ctx, widthDp = 640, accent = accent)
        val text = scrollingText(ctx, "")
        SettingsMarkdown.styleNotes(text)
        text.maxHeight = (resources.displayMetrics.heightPixels * .7f).toInt()
        dialog.column.addView(text)
        track(dialog).show()
        text.requestFocus()
        val job =
            launchWhileStarted {
                viewModel.releaseNotes.collect { state ->
                    text.text =
                        when (state) {
                            is DataLoadingState.Error -> "Error: ${state.message ?: state.exception?.localizedMessage}"
                            DataLoadingState.Pending, DataLoadingState.Loading -> ctx.getString(R.string.loading)
                            is DataLoadingState.Success -> SettingsMarkdown.render(ctx, state.data.content)
                        }
                }
            }
        dialog.setOnDismissListener { job.cancel() }
    }

    /**
     * The official user guide, full screen in the app (UserGuide.kt). It opens at once on a loading screen. The web
     * view component loads in the background meanwhile ([warmUpWebView]), and then the one-time signed-in link loads
     * when the website answers, or the guide's own address (its sign-in page) when it doesn't.
     */
    private fun openUserGuide(guideUrl: String) {
        val dialog = UserGuideDialog(requireContext())
        track(dialog).show()
        val token = serverRepository.currentUser?.accessToken
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val warmUp = async(WholphinDispatchers.IO) { warmUpWebView(appContext) }
            val link = token?.let { userGuideLinkApi.get().signedInLink(it) }
            warmUp.await()
            if (dialog.isShowing) dialog.load(link ?: guideUrl)
        }
    }

    private fun track(dialog: Dialog): Dialog {
        dialogs += dialog
        return dialog
    }

    private fun track(dialog: SettingsPinDialog): SettingsPinDialog {
        dialogs += dialog
        return dialog
    }

    private fun onUpdateRowFocus(focused: Boolean) {
        updateRowsFocused = (updateRowsFocused + if (focused) 1 else -1).coerceAtLeast(0)
        renderNotes()
    }

    /** The release notes beside a focused "Install update" row, styled like the notes column on the update page */
    private fun renderNotes() {
        val pane = notesPane ?: return
        val notes = release?.takeIf { updateAvailable && updateRowsFocused > 0 }
        if (notes != null) {
            notesText?.text = SettingsMarkdown.render(requireContext(), notes.content)
            pane.animate().cancel()
            pane.visibility = View.VISIBLE
            pane
                .animate()
                .alpha(1f)
                .setDuration(CROSSFADE_MS)
                .start()
        } else if (pane.visibility == View.VISIBLE) {
            pane
                .animate()
                .alpha(0f)
                .setDuration(CROSSFADE_MS)
                .withEndAction { pane.visibility = View.GONE }
                .start()
        }
    }

    private fun ensureExternalPlayersCollector() {
        wantExternalPlayersCollector = true
        if (collectingExternalPlayers || view == null) return
        collectingExternalPlayers = true
        viewModel.externalPlayers.collectWhileStarted { scheduleRefreshScreens() }
    }

    private fun ensureLocaleCollector() {
        wantLocaleCollector = true
        if (collectingLocale || view == null) return
        collectingLocale = true
        localeViewModel.state.collectWhileStarted { scheduleRefreshScreens() }
    }

    private fun ensureProfileCollectors() {
        wantProfileCollectors = true
        if (collectingProfile || view == null) return
        collectingProfile = true
        viewModel.currentUser.collectWhileStarted {
            viewModel.refreshKidProtection()
            scheduleRefreshScreens()
        }
        viewModel.multiProfile.collectWhileStarted { scheduleRefreshScreens() }
        viewModel.deviceProtected.collectWhileStarted { scheduleRefreshScreens() }
        viewModel.canTurnOffProtection.collectWhileStarted { scheduleRefreshScreens() }
    }

    private fun ensureReleaseNotesCollector() {
        wantReleaseNotesCollector = true
        if (collectingReleaseNotes || view == null) return
        collectingReleaseNotes = true
        viewModel.releaseNotes.collectWhileStarted { scheduleRefreshScreens() }
    }

    private fun ensureSeerrConnectionCollector() {
        wantSeerrConnectionCollector = true
        if (collectingSeerrConnection || view == null) return
        collectingSeerrConnection = true
        seerrServerRepository.connection.drop(1).collectWhileStarted { scheduleRefreshScreens() }
    }

    private fun ensureSeerrLoginCollector() {
        wantSeerrLoginCollector = true
        if (collectingSeerrLogin || view == null) return
        collectingSeerrLogin = true
        seerrViewModel.serverConnectionStatus.collectWhileStarted { status ->
            (topFragment as? SeerrServerPage)?.onStatus(status)
            if (status == LoadingState.Success && topFragment is SeerrServerPage) {
                toast(getString(R.string.seerr_server_added))
                // Back to the settings list: the form and the sign-in choice close
                closePanel()
                closePanel()
            }
        }
    }

    private fun ensureQuickConnectCollector() {
        wantQuickConnectCollector = true
        if (collectingQuickConnect || view == null) return
        collectingQuickConnect = true
        viewModel.quickConnectStatus.collectWhileStarted { status ->
            when (status) {
                LoadingState.Success -> {
                    toast(getString(R.string.quick_connect_success))
                    (topFragment as? QuickConnectPage)?.close()
                }

                is LoadingState.Error -> {
                    toast(status.message ?: "Authorization failed")
                }

                else -> {}
            }
        }
    }

    private fun ensureUpdateCollector() {
        if (!UpdateChecker.ACTIVE) return
        wantUpdateCollector = true
        if (collectingUpdate || view == null) return
        collectingUpdate = true
        updateVmReady = true
        updateViewModel.state.collectWhileStarted { updateState ->
            if (updateState.loading == LoadingState.Success) {
                cachedUpdateCheck =
                    CachedUpdateCheck(
                        updateUrl = prefs?.updateUrl.orEmpty(),
                        checkedAtMs = System.currentTimeMillis(),
                        release = updateState.release,
                    )
            }
            val before = topList?.selectedKey
            scheduleRefreshScreens()
            renderNotes()
            // The update row appeared: take focus only if the user hasn't moved from the first row
            if (showUpdate && before == firstRowKey) {
                // After the list has added the row (Preference visibility changes apply on the next frame)
                view?.post { listWith(INSTALL_ROW)?.selectPreference(INSTALL_ROW) }
            }
        }
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        // The full page has no side pane: About shows the notes beside its rows
        if (!isFullScreen) addNotesPane(ctx)

        preferenceDataStore.data.collectWhileStarted { latest ->
            val changed = latest != prefs
            prefs = latest
            if (changed) scheduleRefreshScreens()
            if (lastBackend == null && lastUpdateKey == null) {
                if (!initialSideEffectsPosted) {
                    initialSideEffectsPosted = true
                    view.post(runInitialSideEffects)
                }
            } else {
                onPreferences(latest)
            }
        }
        if (isFullScreen) {
            serverRepository.current.drop(1).collectWhileStarted { scheduleRefreshScreens() }
        }
        kidSessionGate.isKidSession.collectWhileStarted {
            if (it != kidSession) {
                kidSession = it
                scheduleRefreshScreens()
            }
        }
        requestStatus.state.drop(1).collectWhileStarted { scheduleRefreshScreens() }

        if (wantExternalPlayersCollector) ensureExternalPlayersCollector()
        if (wantLocaleCollector) ensureLocaleCollector()
        if (wantProfileCollectors) ensureProfileCollectors()
        if (wantReleaseNotesCollector) ensureReleaseNotesCollector()
        if (wantSeerrConnectionCollector) ensureSeerrConnectionCollector()
        if (wantSeerrLoginCollector) ensureSeerrLoginCollector()
        if (wantQuickConnectCollector) ensureQuickConnectCollector()
        if (wantUpdateCollector) ensureUpdateCollector()
    }

    /** The side pane's release notes, shown beside a focused "Install update" row */
    private fun addNotesPane(ctx: android.content.Context) {
        val card =
            AppCompatTextView(ctx).apply {
                SettingsMarkdown.styleNotes(this)
                background = SettingsLook.surface(ctx, SettingsLook.tonalSurface(1f, accent), radiusDp = 16f)
                val pad = ctx.dp(16)
                setPadding(pad, pad, pad, pad)
            }
        notesText = card
        notesPane =
            FrameLayout(ctx)
                .apply {
                    val pad = ctx.dp(24)
                    setPadding(pad, pad, pad, pad)
                    visibility = View.GONE
                    alpha = 0f
                    addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                }.also {
                    sidePane.addView(
                        it,
                        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
                    )
                }
    }

    /** The first regular row of the groups (the update row takes focus only if the user is still there) */
    private val firstRowKey: String get() = if (showsHub) "${HUB_HELP_ROW}0" else "g0.p0"

    /** Side effects of a new preference value (the old LaunchedEffects) */
    private fun onPreferences(latest: AppPreferences) {
        val backend = latest.playbackPreferences.playerBackend
        if (backend != lastBackend) {
            lastBackend = backend
            if (backend == PlayerBackend.MPV) checkMpv()
        }
        val updateKey = latest.updateUrl to latest.autoCheckForUpdates
        if (updateKey != lastUpdateKey) {
            lastUpdateKey = updateKey
            if (UpdateChecker.ACTIVE && latest.autoCheckForUpdates) {
                val prompted = updateChecker.prompt.value
                val cached = cachedUpdateCheck
                val freshCache =
                    cached != null &&
                        cached.updateUrl == latest.updateUrl &&
                        System.currentTimeMillis() - cached.checkedAtMs in 0 until UPDATE_CACHE_TTL_MS
                if (prompted == null && !freshCache) {
                    ensureUpdateCollector()
                    updateViewModel.init()
                }
            }
        }
    }

    private fun checkMpv() {
        Timber.d("Checking for libmpv")
        try {
            System.loadLibrary("mpv")
            System.loadLibrary("player")
        } catch (ex: UnsatisfiedLinkError) {
            Timber.w(ex, "Could not load libmpv")
            toast("MPV is not supported on this device")
            pageScope.launch(ExceptionHandler()) {
                preferenceDataStore.updateData {
                    it.updatePlaybackPreferences { playerBackend = PlayerBackend.EXO_PLAYER }
                }
            }
        }
    }

    private fun updateCacheUsage() {
        val appContext = context?.applicationContext ?: return
        // The page's scope: a restored page builds its rows before it has a view
        pageScope.launch {
            val summary =
                withContext(WholphinDispatchers.IO) {
                    val loader = SingletonImageLoader.get(appContext)
                    val disk = (loader.diskCache?.size ?: 0L) / AppPreference.MEGA_BIT
                    val used = (loader.memoryCache?.size ?: 0L) / AppPreference.MEGA_BIT
                    val max = (loader.memoryCache?.maxSize ?: 0L) / AppPreference.MEGA_BIT
                    "Disk: ${disk}mb, Memory: ${used}mb/${max}mb"
                }
            cacheSummary = summary
            scheduleRefreshScreens()
        }
    }

    override fun onDestroyView() {
        view?.removeCallbacks(runRefreshScreens)
        view?.removeCallbacks(runInitialSideEffects)
        refreshPosted = false
        initialSideEffectsPosted = false
        collectingExternalPlayers = false
        collectingLocale = false
        collectingProfile = false
        collectingReleaseNotes = false
        collectingSeerrConnection = false
        collectingSeerrLogin = false
        collectingQuickConnect = false
        collectingUpdate = false
        dialogs.forEach { if (it.isShowing) it.dismiss() }
        dialogs.clear()
        notesPane = null
        notesText = null
        updateRowsFocused = 0
        super.onDestroyView()
    }

    private class CachedUpdateCheck(
        val updateUrl: String,
        val checkedAtMs: Long,
        val release: Release?,
    )

    companion object {
        const val ROOT = "root"
        const val NAV_PINS = "navpins"
        const val SEERR_LOGIN = "seerr.login"

        /** The full page's category levels (Option B) */
        const val CAT_INTERFACE = "cat.interface"
        const val CAT_PLAYBACK = "cat.playback"
        const val CAT_PROFILE = "cat.profile"
        const val CAT_ABOUT = "cat.about"
        private const val HUB_HELP_ROW = "hub.help."
        private const val INSTALL_ROW = "installUpdate"
        private const val CROSSFADE_MS = 300L
        private const val UPDATE_CACHE_TTL_MS = 15L * 60L * 1000L

        @Volatile
        private var cachedUpdateCheck: CachedUpdateCheck? = null

        private val cachedInstalledVersion: Version by lazy {
            Version.fromStringLenient(BuildConfig.VERSION_NAME) ?: Version(0, 0, 0)
        }

        /** The old literal summary of the request notifications switch */
        private const val REQUEST_NOTIFICATIONS_SUMMARY = "Show request updates while browsing"
    }
}

/** The groups of each settings screen */
internal val PreferenceScreenOption.groups
    get() =
        when (this) {
            PreferenceScreenOption.BASIC -> basicPreferences
            PreferenceScreenOption.ADVANCED -> advancedPreferences
            PreferenceScreenOption.EXO_PLAYER -> ExoPlayerPreferences
            PreferenceScreenOption.MPV -> MpvPreferences
            PreferenceScreenOption.SKIP_SEGMENTS -> SkipSegmentPreferences
            PreferenceScreenOption.EXPERIMENTAL -> experimentalPreferences
        }

/** The panel title of each settings screen */
internal val PreferenceScreenOption.titleRes: Int
    get() =
        when (this) {
            PreferenceScreenOption.BASIC -> R.string.settings
            PreferenceScreenOption.ADVANCED -> R.string.advanced_settings
            PreferenceScreenOption.EXO_PLAYER -> R.string.exoplayer_options
            PreferenceScreenOption.MPV -> R.string.mpv_options
            PreferenceScreenOption.SKIP_SEGMENTS -> R.string.skip_behavior
            PreferenceScreenOption.EXPERIMENTAL -> R.string.experimental_settings
        }
