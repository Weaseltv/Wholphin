package com.github.damontecres.wholphin.services

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.data.JellyfinServerDao
import com.github.damontecres.wholphin.data.RememberedTabDao
import com.github.damontecres.wholphin.data.SeerrServerDao
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.RememberedTab
import com.github.damontecres.wholphin.data.model.SeerrServer
import com.github.damontecres.wholphin.data.model.SeerrServerUsers
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.AppPreferencesSerializer
import com.github.damontecres.wholphin.preferences.update
import com.github.damontecres.wholphin.preferences.updateExperimentalPreferences
import com.github.damontecres.wholphin.preferences.updateInterfacePreferences
import com.github.damontecres.wholphin.preferences.updatePlaybackPreferences
import com.github.damontecres.wholphin.preferences.updateSearchPreferences
import com.github.damontecres.wholphin.preferences.updateSubtitlePreferences
import com.github.damontecres.wholphin.ui.toServerString
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID

/** Upgrades that are interrupted: the real [AppUpgradeHandler], version record and settings file, started again */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AppUpgradeHandlerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val versions = PreferenceManager.getDefaultSharedPreferences(context)
    private val user = JellyfinUser(7, UUID.randomUUID(), "test", UUID.randomUUID(), "test")
    private val tabKey = "${user.serverId.toServerString()}_${user.id.toServerString()}_library_1"

    /** What the TV has on disk besides the version record */
    private lateinit var file: File
    private var seerrUrl = OLD_SEERR
    private var tabs = emptyList<RememberedTab>()

    /** After this many more writes, the process ends at the next one, or that one fails with [failure] */
    private var writesLeft = Int.MAX_VALUE
    private var failure: Exception? = null
    private var writes = 0

    private suspend fun beforeWrite() {
        if (writesLeft-- == 0) failure?.let { throw it } ?: awaitCancellation()
        writes++
    }

    /** A TV that last ran [version] with these [settings] */
    private suspend fun TestScope.installed(
        version: String?,
        code: Long,
        settings: AppPreferences,
    ) {
        versions.edit(true) {
            clear()
            if (version != null) {
                putString(AppUpgradeHandler.VERSION_NAME_CURRENT_KEY, version)
                putLong(AppUpgradeHandler.VERSION_CODE_CURRENT_KEY, code)
            }
        }
        file = File(folder.newFolder(), "app_preferences.pb")
        seerrUrl = OLD_SEERR
        tabs = emptyList()
        writes = 0
        change { settings }
    }

    private fun install(
        version: String,
        code: Long,
    ) {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionName = version
            longVersionCode = code
        }
    }

    private suspend fun <T> withSettings(block: suspend (DataStore<AppPreferences>) -> T): T {
        val process = CoroutineScope(dispatcher + Job())
        try {
            return block(DataStoreFactory.create(serializer = AppPreferencesSerializer(), scope = process, produceFile = { file }))
        } finally {
            process.cancel()
        }
    }

    private suspend fun settings(): AppPreferences = withSettings { it.data.first() }

    private suspend fun TestScope.change(block: (AppPreferences) -> AppPreferences) {
        withSettings { it.updateData(block) }
        advanceUntilIdle()
    }

    /** Starts the app: checks for an upgrade as MainActivity does. Returns whether there was one to run. */
    private suspend fun TestScope.start(
        writesLeft: Int = Int.MAX_VALUE,
        failure: Exception? = null,
    ): Boolean {
        this@AppUpgradeHandlerTest.writesLeft = writesLeft
        this@AppUpgradeHandlerTest.failure = failure
        return withSettings { saved ->
            val store =
                object : DataStore<AppPreferences> by saved {
                    override suspend fun updateData(transform: suspend (t: AppPreferences) -> AppPreferences): AppPreferences {
                        beforeWrite()
                        return saved.updateData(transform)
                    }
                }
            val seerr =
                mockk<SeerrServerDao> {
                    coEvery { getServers() } answers { listOf(SeerrServerUsers(SeerrServer(1, seerrUrl), emptyList())) }
                    coEvery { updateServer(any()) } coAnswers {
                        beforeWrite()
                        seerrUrl = firstArg<SeerrServer>().url
                        1
                    }
                }
            val rememberedTabs =
                mockk<RememberedTabDao> {
                    coEvery { saveAll(any()) } coAnswers {
                        beforeWrite()
                        tabs = firstArg()
                    }
                }
            val servers = mockk<JellyfinServerDao> { every { getUser(user.serverId, user.id) } returns user }
            val handler = AppUpgradeHandler(context, store, seerr, servers, rememberedTabs)
            val needed = handler.needUpgrade()
            // Never cancelled: a process that ends runs no more code
            if (needed) CoroutineScope(dispatcher).launch { handler.run() }
            advanceUntilIdle()
            needed
        }
    }

    private fun history() =
        listOf(
            AppUpgradeHandler.VERSION_NAME_PREVIOUS_KEY,
            AppUpgradeHandler.VERSION_NAME_CURRENT_KEY,
        ).map { versions.getString(it, null) } to
            listOf(AppUpgradeHandler.VERSION_CODE_PREVIOUS_KEY, AppUpgradeHandler.VERSION_CODE_CURRENT_KEY).map { versions.getLong(it, -1) }

    /** Settings from before every upgrade step, with some choices no step changes */
    private val old =
        AppPreferences
            .getDefaultInstance()
            .update {
                updateUrl = "https://example.com/update"
                currentUserId = "someone"
            }.updateInterfacePreferences { putRememberedTabs(tabKey, 2) }
            .updateExperimentalPreferences { preferAc3Surround = true }

    private data class Result(
        val settings: AppPreferences,
        val seerrUrl: String,
        val tabs: List<RememberedTab>,
        val history: Any,
    )

    private suspend fun result() = Result(settings(), seerrUrl, tabs, history())

    private suspend fun TestScope.upgradeFromOld(writesLeft: Int = Int.MAX_VALUE) {
        installed("0.1.0", 1, old)
        install("1.2.60", 10260)
        assertTrue(start(writesLeft))
    }

    @Test
    fun `an upgrade that stops before any one of its writes is finished by the next start`() =
        runTest(dispatcher) {
            upgradeFromOld()
            val expected = result()
            val steps = writes
            assertTrue("$steps writes", steps > 20)
            assertEquals("http://seerr:5055/", expected.seerrUrl)
            assertEquals(listOf(RememberedTab(7, "library_1", 2)), expected.tabs)
            assertEquals("https://example.com/update", expected.settings.updateUrl)
            assertTrue(expected.settings.playbackPreferences.remoteControlEnabled)
            assertFalse(expected.settings.experimentalPreferences.preferAc3Surround)

            for (stop in 0 until steps) {
                upgradeFromOld(writesLeft = stop)
                start()
                assertEquals("stopped before write ${stop + 1} of $steps", expected, result())
                assertFalse("stopped before write ${stop + 1}: still not finished", start())
            }
        }

    /** A setting an upgrade step turns on */
    private class Switch(
        val name: String,
        val isOn: (AppPreferences) -> Boolean,
        val turnOff: (AppPreferences) -> AppPreferences,
    )

    private val switches =
        listOf(
            Switch("clock", { it.interfacePreferences.showClock }, { it.updateInterfacePreferences { showClock = false } }),
            Switch(
                "subtitle size",
                { it.interfacePreferences.subtitlesPreferences.fontSize != 60 },
                { it.updateSubtitlePreferences { fontSize = 60 } },
            ),
            Switch("automatic sign-in", { it.signInAutomatically }, { it.update { signInAutomatically = false } }),
            Switch("logos", { it.interfacePreferences.showLogos }, { it.updateInterfacePreferences { showLogos = false } }),
            Switch(
                "voice search",
                { it.interfacePreferences.searchPreferences.showVoiceSearchButton },
                { it.updateSearchPreferences { showVoiceSearchButton = false } },
            ),
            Switch(
                "Play On",
                { it.playbackPreferences.remoteControlEnabled },
                { it.updatePlaybackPreferences { remoteControlEnabled = false } },
            ),
        )

    @Test
    fun `an upgrade that resumes keeps what was changed after its finished steps`() =
        runTest(dispatcher) {
            val start = old.updateSubtitlePreferences { fontSize = 60 }
            installed("0.1.0", 1, start)
            install("1.2.60", 10260)
            assertTrue(start())
            val steps = writes
            for (switch in switches) assertTrue(switch.name, switch.isOn(settings()))

            for (stop in 0 until steps) {
                installed("0.1.0", 1, start)
                assertTrue(start(writesLeft = stop))
                val finished = settings().let { now -> switches.filter { it.isOn(now) } }
                change { now -> finished.fold(now) { settings, switch -> switch.turnOff(settings) } }
                start()
                for (switch in switches) {
                    assertEquals(
                        "${switch.name}, stopped before write ${stop + 1} of $steps",
                        switch !in finished,
                        switch.isOn(settings()),
                    )
                }
            }
        }

    @Test
    fun `an upgrade from 1_2_8 that stopped still turns on Play On and keeps the version history`() =
        runTest(dispatcher) {
            installed("1.2.8", 10208, AppPreferences.getDefaultInstance())
            install("1.2.60", 10260)
            assertTrue(start(writesLeft = 0))
            assertFalse(settings().playbackPreferences.remoteControlEnabled)
            val upgraded = listOf("1.2.8", "1.2.60") to listOf(10208L, 10260L)
            assertEquals(upgraded, history())

            start()
            assertTrue(settings().playbackPreferences.remoteControlEnabled)
            assertEquals(upgraded, history())
        }

    @Test
    fun `an upgrade whose write failed is finished by the next start`() =
        runTest(dispatcher) {
            installed("1.2.8", 10208, AppPreferences.getDefaultInstance())
            install("1.2.60", 10260)
            assertTrue(start(writesLeft = 0, failure = IOException("disk full")))
            start()
            assertTrue(settings().playbackPreferences.remoteControlEnabled)
            assertFalse(start())
        }

    @Test
    fun `tabs that could not be saved hold up nothing else and are saved by the next start`() =
        runTest(dispatcher) {
            upgradeFromOld()
            val expected = result()
            // How many writes come before the one that saves the tabs
            val before =
                generateSequence(0) { it + 1 }.first {
                    upgradeFromOld(writesLeft = it + 1)
                    tabs.isNotEmpty()
                }
            installed("0.1.0", 1, old)
            assertTrue(start(writesLeft = before, failure = IOException("database locked")))
            assertTrue(tabs.isEmpty())
            assertTrue(settings().playbackPreferences.remoteControlEnabled)
            start()
            assertEquals(expected.tabs, tabs)
            assertFalse(start())
        }

    @Test
    fun `an update installed over an unfinished one finishes both`() =
        runTest(dispatcher) {
            installed("1.2.8", 10208, AppPreferences.getDefaultInstance())
            install("1.2.60", 10260)
            assertTrue(start(writesLeft = 0))
            install("1.2.61", 10261)
            assertTrue(start())
            assertTrue(settings().playbackPreferences.remoteControlEnabled)
            assertEquals(listOf("1.2.60", "1.2.61") to listOf(10260L, 10261L), history())
            assertFalse(start())
        }

    @Test
    fun `a TV already on this version gets no old steps, now or with its next update`() =
        runTest(dispatcher) {
            // Play On was turned off by its owner
            val chosen = old.updatePlaybackPreferences { remoteControlEnabled = false }
            installed("1.2.60", 10260, chosen)
            install("1.2.60", 10260)
            val before = settings()
            assertFalse(start())
            assertEquals(before, settings())
            install("1.2.61", 10261)
            assertTrue(start())
            assertEquals(before, settings())
            assertEquals(OLD_SEERR, seerrUrl)
            assertFalse(start())
        }

    @Test
    fun `a new Alpha install has nothing to upgrade or finish`() =
        runTest(dispatcher) {
            installed(null, -1, old)
            install("1.2.60-4-gfb7b8a15-alpha", 2)
            val before = settings()
            assertTrue(start())
            assertEquals(before, settings())
            assertFalse(start())
        }

    private companion object {
        const val OLD_SEERR = "http://seerr:5055/api/v1"
    }
}
