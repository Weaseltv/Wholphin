package com.github.damontecres.wholphin.services

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The chooser and Home create it on start, on every Android version the app installs on */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [23, 28])
class NetworkAvailabilityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private fun callback() = shadowOf(connectivity).networkCallbacks.single()

    @Test
    fun `starts and follows the network being lost and coming back`() {
        val network: Network = requireNotNull(connectivity.activeNetwork)
        val internet = ShadowNetworkCapabilities.newInstance()
        shadowOf(internet).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(network, internet)
        val availability = NetworkAvailability(context)
        assertTrue(availability.isConnected())
        val mark = availability.mark()

        shadowOf(connectivity).setDefaultNetworkActive(false)
        shadowOf(connectivity).setActiveNetworkInfo(null)
        callback().onLost(network)
        assertFalse(availability.isConnected())
        assertEquals(mark, availability.mark())

        callback().onAvailable(network)
        assertTrue(availability.isConnected())
        assertEquals(mark + 1, availability.mark())
    }
}
