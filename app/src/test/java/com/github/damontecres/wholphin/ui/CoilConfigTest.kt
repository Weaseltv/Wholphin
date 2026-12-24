package com.github.damontecres.wholphin.ui

import android.app.Application
import android.content.Context
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import com.github.damontecres.wholphin.preferences.AdvancedPreferences
import com.github.damontecres.wholphin.preferences.AppPreference
import com.github.damontecres.wholphin.preferences.AppPreferences
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [30])
class CoilConfigTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val chosenBytes = 2_000 * AppPreference.MEGA_BIT
    private val prefs =
        AppPreferences
            .newBuilder()
            .setAdvancedPreferences(AdvancedPreferences.newBuilder().setImageDiskCacheSizeBytes(chosenBytes))
            .build()

    @Before
    @After
    fun startAppAgain() {
        CoilConfig::class.java
            .getDeclaredField("installed")
            .apply { isAccessible = true }
            .setBoolean(null, false)
        SingletonImageLoader.reset()
    }

    private fun diskCacheSize() = SingletonImageLoader.get(context).diskCache?.maxSize

    @Test
    fun `the first start after an update keeps the picture cache size the user chose`() {
        CoilConfig.installEarly(context, { OkHttpClient() })
        assertFalse(CoilConfig.isInstalled)

        CoilConfig.install(context, prefs, { OkHttpClient() }, debugLogging = false)
        assertEquals(chosenBytes, diskCacheSize())

        // From the next start on, the saved size is there early
        startAppAgain()
        CoilConfig.installEarly(context, { OkHttpClient() })
        assertEquals(chosenBytes, diskCacheSize())
    }
}
