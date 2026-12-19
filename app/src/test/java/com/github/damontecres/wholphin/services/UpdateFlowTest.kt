package com.github.damontecres.wholphin.services

import android.app.Application
import android.content.Context
import android.content.Intent
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.preferences.AppPreferences
import com.github.damontecres.wholphin.preferences.UserPreferences
import com.github.damontecres.wholphin.ui.setup.UpdateViewModel
import com.github.damontecres.wholphin.util.LoadingState
import com.github.damontecres.wholphin.util.Version
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class UpdateFlowTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun fakeClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun okJson(
        request: okhttp3.Request,
        json: String,
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(json.toResponseBody("application/json".toMediaType()))
            .build()

    private fun redirectResponse(
        request: okhttp3.Request,
        location: String,
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", location)
            .body("".toResponseBody(null))
            .build()

    @Test
    fun getLatestReleaseFallsBackToReleasePageWhenApiTimesOut() =
        runTest {
            val apiUrl = "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest"
            val checker =
                UpdateChecker(
                    context = context,
                    okHttpClient =
                        fakeClient { req ->
                            when {
                                req.url.toString() == apiUrl -> {
                                    throw SocketTimeoutException("timeout")
                                }

                                req.url.toString().endsWith("/releases/latest") -> {
                                    redirectResponse(req, "https://github.com/${BuildConfig.UPDATE_REPO}/releases/tag/v1.2.60")
                                }

                                else -> {
                                    error("Unexpected request: ${req.url}")
                                }
                            }
                        },
                )

            val release = checker.getLatestRelease(apiUrl, allowFallbackInDebug = true)
            assertNotNull("Expected fallback release on API timeout", release)
            assertEquals(Version(1, 2, 60), release!!.version)
            assertTrue(release.downloadUrl!!.contains("/releases/download/v1.2.60/"))
            assertEquals(release, checker.cachedLatestRelease(apiUrl))
        }

    @Test
    fun getLatestReleaseRethrowsTimeoutWhenApiAndFallbackBothFail() =
        runTest {
            val apiUrl = "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest"
            val checker =
                UpdateChecker(
                    context = context,
                    okHttpClient = fakeClient { _ -> throw SocketTimeoutException("timeout") },
                )

            var caught: Throwable? = null
            try {
                checker.getLatestRelease(apiUrl, allowFallbackInDebug = true)
            } catch (ex: IOException) {
                caught = ex
            }
            assertTrue("Expected SocketTimeoutException to propagate, got $caught", caught is SocketTimeoutException)
        }

    @Test
    fun updateViewModelReusesCachedReleaseFromPromptWithoutSecondApiCall() =
        runTest {
            val apiUrl = "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest"
            val calls = AtomicInteger(0)
            val asset = "${UpdateChecker.ASSET_NAME}-release.apk"
            val bodyJson =
                """
                {
                  "name": "v1.2.60",
                  "body": "Hotfix release",
                  "published_at": "2026-12-19T00:00:00Z",
                  "assets": [
                    {
                      "name": "$asset",
                      "browser_download_url": "https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/v1.2.60/$asset"
                    }
                  ]
                }
                """.trimIndent()
            val checker =
                UpdateChecker(
                    context = context,
                    okHttpClient =
                        fakeClient { req ->
                            calls.incrementAndGet()
                            okJson(req, bodyJson)
                        },
                )
            // Populate cache as maybePromptForUpdate does before showing the popup.
            val prompted = checker.getLatestRelease(apiUrl)
            assertNotNull(prompted)
            assertEquals(1, calls.get())

            val prefsService = mockk<UserPreferencesService>()
            val appPrefs =
                AppPreferences
                    .newBuilder()
                    .setUpdateUrl(apiUrl)
                    .build()
            coEvery { prefsService.getCurrent() } returns UserPreferences(appPrefs, null)
            val nav = mockk<NavigationManager>(relaxed = true)

            val vm = UpdateViewModel(prefsService, checker, nav)
            vm.init(forceRefresh = false)
            advanceUntilIdle()
            // Wait briefly for Dispatchers.IO inside viewModelScope.launchIO
            val deadline = System.currentTimeMillis() + 3_000L
            while (vm.state.value.loading != LoadingState.Success && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            assertEquals(LoadingState.Success, vm.state.value.loading)
            assertEquals(
                Version(1, 2, 60),
                vm.state.value.release
                    ?.version,
            )
            assertEquals("Accepting update prompt must reuse cached release with 0 extra HTTP calls", 1, calls.get())

            // Explicit forceRefresh bypasses cache
            vm.init(forceRefresh = true)
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (calls.get() < 2 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(10)
            }
            assertEquals("forceRefresh=true should hit network", 2, calls.get())
        }

    @Test
    fun installReleaseRetriesOnceAfterTransientTimeoutAndLaunchesInstaller() =
        runTest {
            val downloadUrl = "https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/v1.2.60/WeaselFin-release.apk"
            val attempts = AtomicInteger(0)
            val payload = ByteArray(1024) { 0x5A }
            val checker =
                UpdateChecker(
                    context = context,
                    okHttpClient =
                        fakeClient { req ->
                            if (attempts.incrementAndGet() == 1) {
                                throw SocketTimeoutException("timeout")
                            }
                            Response
                                .Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", payload.size.toString())
                                .body(payload.toResponseBody("application/vnd.android.package-archive".toMediaType()))
                                .build()
                        },
                )
            val release = Release(Version(1, 2, 60), downloadUrl, null, null, emptyList())
            val seenBytes = AtomicInteger(0)
            val callback =
                object : DownloadCallback {
                    override fun contentLength(contentLength: Long) {}

                    override fun bytesDownloaded(bytes: Long) {
                        seenBytes.set(bytes.toInt())
                    }
                }

            checker.installRelease(release, callback)

            assertEquals("Expected automatic retry after first timeout", 2, attempts.get())
            assertEquals(payload.size, seenBytes.get())
            val started: Intent? = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
            assertNotNull("Expected package installer intent after retry succeeded", started)
            assertEquals(Intent.ACTION_INSTALL_PACKAGE, started!!.action)
        }

    @Test
    fun updateViewModelPreservesReleaseOnDownloadTimeoutSoRetryCanReDownload() =
        runTest {
            val checker = mockk<UpdateChecker>(relaxed = true)
            every { checker.getInstalledVersion() } returns Version(1, 2, 58)
            every { checker.canInstallPackages() } returns true
            coEvery { checker.installRelease(any(), any()) } throws SocketTimeoutException("timeout")

            val prefsService = mockk<UserPreferencesService>(relaxed = true)
            val nav = mockk<NavigationManager>(relaxed = true)
            val vm = UpdateViewModel(prefsService, checker, nav)
            val release = Release(Version(1, 2, 60), "https://example.invalid/app.apk", null, "Notes", emptyList())

            vm.installRelease(release)
            val deadline = System.currentTimeMillis() + 3_000L
            while (vm.state.value.loading !is LoadingState.Error && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            assertTrue(vm.state.value.loading is LoadingState.Error)
            assertEquals(
                "Release must be preserved on download failure so Retry re-downloads directly",
                release,
                vm.state.value.release,
            )
            assertEquals(false, vm.state.value.downloading)
        }
}
