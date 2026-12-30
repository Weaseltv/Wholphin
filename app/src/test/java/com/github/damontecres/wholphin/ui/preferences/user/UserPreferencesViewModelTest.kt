package com.github.damontecres.wholphin.ui.preferences.user

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.github.damontecres.wholphin.data.AppDatabase
import com.github.damontecres.wholphin.data.ServerRepository
import com.github.damontecres.wholphin.data.model.JellyfinServer
import com.github.damontecres.wholphin.data.model.JellyfinUser
import com.github.damontecres.wholphin.data.model.JellyfinUserPreferences
import com.github.damontecres.wholphin.data.model.PolicyState
import com.github.damontecres.wholphin.kids.FakePreferencesDataStore
import com.github.damontecres.wholphin.kids.KidProtectionStore
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.SubtitleModePreference
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.successResponse
import com.github.damontecres.wholphin.ui.toServerString
import com.github.damontecres.wholphin.util.WholphinDispatchers
import com.github.damontecres.wholphin.util.configure
import com.github.damontecres.wholphin.util.reset
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.localizationApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Profile settings changed one after another: the real view model and [ServerRepository] on a Room database file */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class UserPreferencesViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val views = ViewModelStore()
    private val server = JellyfinServer(UUID.randomUUID(), "test server", "http://localhost:8096", "10.11.11")
    private lateinit var db: AppDatabase
    private lateinit var profile: JellyfinUser

    @Before
    fun setUp() {
        WholphinDispatchers.configure(dispatcher)
        db = openDatabase()
        db.serverDao().addOrUpdateServer(server)
        profile =
            db.serverDao().addOrUpdateUser(
                JellyfinUser(
                    id = UUID.randomUUID(),
                    name = "parent",
                    serverId = server.id,
                    accessToken = "parent-token",
                    policyState = PolicyState.ADULT,
                ),
            )
    }

    @After
    fun tearDown() {
        views.clear()
        db.close()
        context.deleteDatabase(DATABASE)
        WholphinDispatchers.reset()
    }

    /** Its queries run on the test's thread, so none is still running when the database closes */
    private fun openDatabase() =
        Room
            .databaseBuilder(context, AppDatabase::class.java, DATABASE)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .build()

    /** The app started and signed in to the saved profile */
    private suspend fun signIn(): ServerRepository {
        val api = mockk<ApiClient>()
        every { api.userApi } returns
            mockk {
                coEvery { getCurrentUser() } returns
                    successResponse(
                        UserDto(
                            id = profile.id,
                            name = profile.name,
                            hasPassword = true,
                            hasConfiguredPassword = true,
                            hasConfiguredEasyPassword = false,
                            policy = mockk<UserPolicy> { every { maxParentalRating } returns null },
                        ),
                    )
            }
        every { api.systemApi } returns
            mockk {
                coEvery { getPublicSystemInfo() } returns
                    successResponse(PublicSystemInfo(id = server.id.toServerString(), serverName = server.name, version = server.version))
            }
        val jellyfin = mockk<Jellyfin> { every { createApi(any(), any(), any(), any(), any()) } returns api }
        val repository =
            ServerRepository(
                context,
                jellyfin,
                db.serverDao(),
                mockk(relaxed = true),
                mockk { coEvery { updateData(any()) } returns AppPreferences.getDefaultInstance() },
                dispatcher,
                KidProtectionStore(FakePreferencesDataStore()),
            )
        repository.changeUser(server, db.serverDao().getUser(server.id, profile.id)!!, authorize = {})
        return repository
    }

    private fun settings(repository: ServerRepository): UserPreferencesViewModel {
        val api =
            mockk<ApiClient> {
                every { localizationApi } returns
                    mockk { coEvery { getCultures() } returns successResponse(emptyList()) }
            }
        return UserPreferencesViewModel(context, api, mockk(), mockk(), mockk(), repository).also { views.put("settings", it) }
    }

    private fun saved(): JellyfinUserPreferences = db.serverDao().getUser(server.id, profile.id)!!.appPreferences

    @Test
    fun `changing the subtitle mode keeps the languages chosen before it in the same session`() =
        runTest(dispatcher) {
            val settings = settings(signIn())
            settings.updatePreferences { it.copy(preferredAudioLanguage = "jpn") }
            advanceUntilIdle()
            assertEquals("jpn", saved().preferredAudioLanguage)
            settings.updatePreferences { it.copy(preferredSubtitleLanguage = "eng") }
            advanceUntilIdle()
            settings.updatePreferences { it.copy(subtitleMode = SubtitleModePreference.ALWAYS) }
            advanceUntilIdle()

            val chosen = JellyfinUserPreferences("jpn", "eng", SubtitleModePreference.ALWAYS)
            assertEquals(chosen, saved())

            // The TV restarts: the database is opened again and the profile signs in from it
            views.clear()
            db.close()
            db = openDatabase()
            assertEquals(chosen, saved())
            assertEquals(chosen, signIn().currentUser!!.appPreferences)
        }

    @Test
    fun `two changes made at once are both saved`() =
        runTest(dispatcher) {
            val settings = settings(signIn())
            settings.updatePreferences { it.copy(preferredAudioLanguage = "jpn") }
            settings.updatePreferences { it.copy(subtitleMode = SubtitleModePreference.ALWAYS) }
            advanceUntilIdle()
            assertEquals(JellyfinUserPreferences(preferredAudioLanguage = "jpn", subtitleMode = SubtitleModePreference.ALWAYS), saved())
        }

    @Test
    fun `the next video and page use languages and a subtitle mode changed in the same session`() =
        runTest(dispatcher) {
            val session = signIn()
            val service = UserPreferencesService(session, mockk { every { data } returns flowOf(AppPreferences.getDefaultInstance()) })
            assertEquals(JellyfinUserPreferences(), service.getCurrent().userPreferences)

            val settings = settings(session)
            settings.updatePreferences {
                it.copy(preferredAudioLanguage = "jpn", preferredSubtitleLanguage = "eng", subtitleMode = SubtitleModePreference.ALWAYS)
            }
            advanceUntilIdle()

            val chosen = JellyfinUserPreferences("jpn", "eng", SubtitleModePreference.ALWAYS)
            assertEquals(chosen, saved())
            assertEquals(chosen, service.getCurrent().userPreferences)
        }

    private companion object {
        const val DATABASE = "profile-settings-test"
    }
}
