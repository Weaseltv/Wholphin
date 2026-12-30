package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import androidx.preference.PreferenceManager
import com.github.damontecres.wholphin.data.JellyfinServerDao
import com.github.damontecres.wholphin.data.RememberedTabDao
import com.github.damontecres.wholphin.data.SeerrServerDao
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.RememberedTab
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.ExperimentalPreference
import com.github.damontecres.wholphin.preferences.resetSubtitles
import com.github.damontecres.wholphin.preferences.update
import com.github.damontecres.wholphin.preferences.updateAdvancedPreferences
import com.github.damontecres.wholphin.preferences.updateExperimentalPreferences
import com.github.damontecres.wholphin.preferences.updateHomePagePreferences
import com.github.damontecres.wholphin.preferences.updateInterfacePreferences
import com.github.damontecres.wholphin.preferences.updateMpvOptions
import com.github.damontecres.wholphin.preferences.updatePhotoPreferences
import com.github.damontecres.wholphin.preferences.updatePlaybackOverrides
import com.github.damontecres.wholphin.preferences.updatePlaybackPreferences
import com.github.damontecres.wholphin.preferences.updateSearchPreferences
import com.github.damontecres.wholphin.preferences.updateSubtitlePreferences
import com.github.damontecres.wholphin.ui.preferences.subtitle.SubtitleSettings
import com.github.damontecres.wholphin.ui.preferences.subtitle.shouldEnableSeparateHdrToggle
import com.github.damontecres.wholphin.ui.setup.seerr.migrateSeerrUrl
import com.github.damontecres.wholphin.util.Version
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles any changes needed when the app in upgraded on the device such as setting new preferences
 */
@Singleton
class AppUpgradeHandler
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val appPreferences: DataStore<AppPreferences>,
        private val seerrServerDao: SeerrServerDao,
        private val serverDao: JellyfinServerDao,
        private val rememberedTabDao: RememberedTabDao,
    ) {
        val pkgInfo: PackageInfo get() = context.packageManager.getPackageInfo(context.packageName, 0)

        // Lenient for the same reason as UpdateChecker.getInstalledVersion(): a
        // versionName that carries a doubled `-<n>-g<sha>` suffix must not throw.
        val currentVersion: Version
            get() = Version.fromStringLenient(pkgInfo.versionName) ?: Version(0, 0, 0)

        /** Whether [run] has something to do: this version is new here, or the upgrade to it was interrupted */
        fun needUpgrade(): Boolean = isNewVersion() || PreferenceManager.getDefaultSharedPreferences(context).contains(UNFINISHED_FROM_KEY)

        /** Whether this version runs here for the first time, as [run] hasn't recorded it yet */
        fun isNewVersion(): Boolean {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val previousVersion = prefs.getString(VERSION_NAME_CURRENT_KEY, null)
            val previousVersionCode = prefs.getLong(VERSION_CODE_CURRENT_KEY, -1)

            val newVersion = pkgInfo.versionName!!
            val newVersionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    pkgInfo.versionCode.toLong()
                }
            Timber.i(
                "App versions: $previousVersion=>$newVersion, $previousVersionCode=>$newVersionCode",
            )
            return newVersion != previousVersion || newVersionCode != previousVersionCode
        }

        suspend fun run() {
            Timber.i("App upgrade started")
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val previousVersion = prefs.getString(VERSION_NAME_CURRENT_KEY, null)
            val previousVersionCode = prefs.getLong(VERSION_CODE_CURRENT_KEY, -1)

            val newVersion = pkgInfo.versionName!!
            val newVersionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    pkgInfo.versionCode.toLong()
                }
            // An earlier upgrade that was interrupted is finished too, from the version it started from
            val upgradeFrom = prefs.getString(UNFINISHED_FROM_KEY, previousVersion)
            if (newVersion != previousVersion || newVersionCode != previousVersionCode) {
                // Store the previous and new version info, and with it that the upgrade isn't finished yet
                prefs.edit(true) {
                    putString(VERSION_NAME_PREVIOUS_KEY, previousVersion)
                    putLong(VERSION_CODE_PREVIOUS_KEY, previousVersionCode)
                    putString(VERSION_NAME_CURRENT_KEY, newVersion)
                    putLong(VERSION_CODE_CURRENT_KEY, newVersionCode)
                    if (upgradeVersions(upgradeFrom, newVersion) != null) {
                        putString(UNFINISHED_FROM_KEY, upgradeFrom ?: "0.0.0")
                    }
                }
            }
            try {
                copySubfont(true)
                upgradeVersions(upgradeFrom, newVersion)?.let { (previous, current) ->
                    upgradeApp(previous, current, appPreferences)
                    prefs.edit(true) { remove(UNFINISHED_FROM_KEY) }
                }
                Timber.i("App upgrade complete")
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Timber.e(ex, "Exception during app upgrade, the next start continues it")
            }
        }

        /**
         * Copies the font file used by MPV subtitles to the app's files directory
         */
        fun copySubfont(overwrite: Boolean) {
            try {
                val fontFileName = "subfont.ttf"
                val outputFile = File(context.filesDir, fontFileName)
                if (!outputFile.exists() || overwrite) {
                    context.assets.open(fontFileName).use { input ->
                        outputFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    Timber.i("Wrote font %s to local", fontFileName)
                }
//                val oldFontDir = File(context.filesDir, "fonts")
//                if (oldFontDir.exists()) {
//                    oldFontDir.deleteRecursively()
//                }
            } catch (ex: Exception) {
                Timber.e(ex, "Exception copying subfont.tff")
            }
        }

        companion object {
            const val VERSION_NAME_PREVIOUS_KEY = "version.previous.name"
            const val VERSION_CODE_PREVIOUS_KEY = "version.previous.code"
            const val VERSION_NAME_CURRENT_KEY = "version.current.name"
            const val VERSION_CODE_CURRENT_KEY = "version.current.code"

            /** The version an upgrade started from, kept until all of its steps are saved */
            private const val UNFINISHED_FROM_KEY = "version.unfinished.from"

            // Alpha and the isolated fixture carry an extra suffix. A fresh install of either
            // already uses the serializer defaults and has no old settings to migrate.
            internal fun upgradeVersions(
                previous: String?,
                current: String,
            ): Pair<Version, Version>? {
                fun base(name: String) = name.removeSuffix("-alpha").removeSuffix("-benchmark")
                if (previous == null && base(current) != current) return null
                val from = Version.tryFromString(base(previous ?: "0.0.0")) ?: return null
                val target = Version.tryFromString(base(current)) ?: return null
                return from to target
            }
        }

        /**
         * Perform any needed upgrades. If this is interrupted or a write fails, calling it again with the same [previous]
         * takes only the steps that weren't finished.
         */
        suspend fun upgradeApp(
            previous: Version,
            current: Version,
            appPreferences: DataStore<AppPreferences>,
        ) {
            suspend fun isDue(step: String) =
                previous.isEqualOrBefore(Version.fromString(step)) &&
                    step !in appPreferences.data.first().finishedUpgradeStepsList

            // [step] is the last version that needs the change and also the step's name, so each has its own. The change
            // and the mark that it was made are one write.
            suspend fun upgrade(
                step: String,
                change: (AppPreferences) -> AppPreferences,
            ) {
                if (!isDue(step)) return
                appPreferences.updateData {
                    if (step in it.finishedUpgradeStepsList) it else change(it).update { addFinishedUpgradeSteps(step) }
                }
            }

            var tabsNotSaved: Exception? = null

            upgrade("0.1.0-2-g0") {
                it.updatePlaybackOverrides {
                    ac3Supported = AppPreference.Ac3Supported.defaultValue
                    downmixStereo = AppPreference.DownMixStereo.defaultValue
//                        directPlayAss = AppPreference.DirectPlayAss.defaultValue
                    directPlayPgs = AppPreference.DirectPlayPgs.defaultValue
                }
            }
            upgrade("0.2.3-6-g0") {
                it.updateInterfacePreferences {
                    navDrawerSwitchOnFocus = AppPreference.NavDrawerSwitchOnFocus.defaultValue
                }
            }
            upgrade("0.2.5-11-g0") {
                it.updateInterfacePreferences {
                    showClock = AppPreference.ShowClock.defaultValue
                }
            }
            upgrade("0.2.7-1-g0") {
                it.updateSubtitlePreferences { resetSubtitles() }
            }
            upgrade("0.3.2-4-g0") {
                it.updateSubtitlePreferences {
                    margin = SubtitleSettings.Margin.defaultValue.toInt()
                }
            }

            upgrade("0.3.4") {
                it.updateAdvancedPreferences {
                    if (imageDiskCacheSizeBytes < (AppPreference.ImageDiskCacheSize.min * AppPreference.MEGA_BIT)) {
                        imageDiskCacheSizeBytes =
                            AppPreference.ImageDiskCacheSize.defaultValue * AppPreference.MEGA_BIT
                    }
                }
            }

            upgrade("0.3.4-2-g0") {
                it.updateMpvOptions {
                    useGpuNext = AppPreference.MpvGpuNext.defaultValue
                }
            }

            upgrade("0.3.4-4-g0") {
                it.update {
                    signInAutomatically = AppPreference.SignInAuto.defaultValue
                }
            }

            upgrade("0.3.5-0-g0") {
                it.updateSubtitlePreferences {
                    if (edgeThickness < 1) {
                        edgeThickness = SubtitleSettings.EdgeThickness.defaultValue.toInt()
                    }
                }
            }
            if (Build.MODEL.equals("shield android tv", ignoreCase = true)) {
                upgrade("0.3.6-52-g0") {
                    it.updateMpvOptions {
                        useGpuNext = false
                    }
                }
            }

            // TODO temporarily disabled until some MPV bugs are fixed
//    if (previous.isEqualOrBefore(Version.fromString("0.4.0-1-g0"))) {
//        appPreferences.updateData {
//            it.updatePlaybackPreferences { playerBackend = PlayerBackend.PREFER_MPV }
//        }
//        showToast(context, context.getString(R.string.upgrade_mpv_toast), Toast.LENGTH_LONG)
//    }

            upgrade("0.4.0-2-g0") {
                it.updateMpvOptions {
                    useGpuNext = false
                }
            }

            upgrade("0.4.1-6-g0") {
                it.updateInterfacePreferences {
                    subtitlesPreferences =
                        subtitlesPreferences
                            .toBuilder()
                            .apply {
                                imageSubtitleOpacity =
                                    SubtitleSettings.ImageOpacity.defaultValue.toInt()
                            }.build()
                    // Copy current subtitle prefs as HDR ones
                    hdrSubtitlesPreferences = subtitlesPreferences.toBuilder().build()
                }
            }

            upgrade("0.4.1-7-g0") {
                it.updatePhotoPreferences {
                    slideshowDuration = AppPreference.SlideshowDuration.defaultValue
                }
            }

            upgrade("0.4.1-14-g0") {
                it.updateHomePagePreferences {
                    maxDaysNextUp = AppPreference.MaxDaysNextUp.defaultValue.toInt()
                }
            }

            if (isDue("0.5.4-0-g0")) {
                seerrServerDao.getServers().forEach {
                    val server = it.server
                    seerrServerDao.updateServer(
                        server.copy(url = migrateSeerrUrl(server.url)),
                    )
                }
                // Migrating a URL again doesn't change it, so it can be marked separately
                upgrade("0.5.4-0-g0") { it }
            }

            upgrade("0.5.4-15-g0") {
                it.updateInterfacePreferences {
                    showLogos = AppPreference.ShowLogos.defaultValue
                }
            }

            upgrade("0.6.2-1-g0") {
                it.updatePlaybackOverrides {
                    assPlaybackMode = AppPreference.AssSubtitleMode.defaultValue
                }
            }

            upgrade("0.6.4-8-g0") {
                it.updateSearchPreferences { showVoiceSearchButton = true }
            }

            upgrade("0.6.4-26-g0") {
                it.updateInterfacePreferences {
                    clearDisplayToggles()
                    addAllDisplayToggles(AppPreference.DisplayTogglesPref.defaultValue)
                }
            }

            if (isDue("1.0.1-2-g0")) {
                Timber.i("Starting tab migration")
                val users = mutableMapOf<UUID, JellyfinUser?>()
                val tabs =
                    appPreferences.data.first().interfacePreferences.rememberedTabsMap.mapNotNull { (key, tabIndex) ->
                        // "serverId_userId_itemId", itemId can have underscores
                        try {
                            val firstUnderScore = key.indexOf("_").takeIf { it >= 1 }
                            if (firstUnderScore != null) {
                                val secondUnderscore =
                                    key
                                        .indexOf("_", startIndex = firstUnderScore + 1)
                                        .takeIf { it >= 1 }
                                if (secondUnderscore != null) {
                                    val serverId = key.substring(0, firstUnderScore).toUUIDOrNull()
                                    val userId =
                                        key
                                            .substring(firstUnderScore + 1, secondUnderscore)
                                            .toUUIDOrNull()
                                    val itemId = key.substring(secondUnderscore + 1, key.length)
                                    if (userId != null && serverId != null) {
                                        return@mapNotNull users
                                            .getOrPut(userId) {
                                                serverDao.getUser(serverId, userId)
                                            }?.let {
                                                RememberedTab(it.rowId, itemId, tabIndex)
                                            }
                                    }
                                }
                            }
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error parsing '%s'", key)
                        }
                        null
                    }
                Timber.v("Migrating %s tabs", tabs.size)
                try {
                    if (tabs.isNotEmpty()) {
                        rememberedTabDao.saveAll(tabs)
                    }
                    upgrade("1.0.1-2-g0") {
                        it.updateInterfacePreferences {
                            clearRememberedTabs()
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    // Nothing below depends on the tabs
                    tabsNotSaved = ex
                }
            }

            upgrade("1.0.2-8-g0") {
                it.updateSubtitlePreferences {
                    useSeparateHdr = it.interfacePreferences.shouldEnableSeparateHdrToggle()
                }
            }

            // New boolean, so existing installs need the default (proto3 booleans default to false)
            upgrade("1.2.9-0-g0") {
                it.updatePlaybackPreferences {
                    remoteControlEnabled = AppPreference.RemoteControl.defaultValue
                }
            }

            // preferAc3Surround was mistaken enabled by default, reset it only if the user hasn't enabled experimental settings
            // WeaselPlex: our shipped builds were v1.0.6-18 through v1.1.1, all carrying the
            // bad preferAc3Surround default from upstream v1.0.6, so upstream's 1.0.6-7 cutoff
            // would skip every installed device. Clear the stale flag for anything up to
            // and including v1.1.1 instead.
            upgrade("1.1.1-0-g0") {
                if (!it.experimentalPreferences.enabled) {
                    it.updateExperimentalPreferences {
                        preferAc3Surround =
                            ExperimentalPreference.PreferAc3ForSurround.defaultValue
                    }
                } else {
                    it
                }
            }

            tabsNotSaved?.let { throw it }
        }
    }
