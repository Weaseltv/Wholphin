package com.github.damontecres.wholphin.preferences

import com.github.damontecres.wholphin.BuildConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AppPreferencesSerializerTest {
    @Test
    fun `saved settings retain all fields except the fixed WeaselPlex Home layout`() =
        runBlocking {
            val serializer = AppPreferencesSerializer()
            val stored =
                AppPreferences
                    .newBuilder()
                    .setSignInAutomatically(false)
                    .setCurrentUserId("example")
                    .setPlaybackPreferences(PlaybackPreferences.newBuilder().setSkipBackMs(4321L))
                    .setHomePagePreferences(HomePagePreferences.newBuilder().setMaxItemsPerRow(8).setMaxDaysNextUp(90))
                    .build()
            val read = serializer.readFrom(stored.toByteArray().inputStream())
            val expected =
                if (BuildConfig.FLAVOR == "weaselfin") {
                    stored.update { homePagePreferences = serializer.defaultValue.homePagePreferences }
                } else {
                    stored
                }
            assertEquals(expected, read)
            assertEquals(read, serializer.readFrom(read.toByteArray().inputStream()))
        }

    @Test
    fun `fresh install gets complete defaults and reuses them`() {
        val serializer = AppPreferencesSerializer()
        val defaults = serializer.defaultValue
        assertSame(defaults, serializer.defaultValue)
        assertEquals(AppPreference.HomePageItems.defaultValue.toInt(), defaults.homePagePreferences.maxItemsPerRow)
        assertEquals(AppPreference.MaxDaysNextUp.defaultValue.toInt(), defaults.homePagePreferences.maxDaysNextUp)
        assertEquals(AppPreference.RewatchNextUp.defaultValue, defaults.homePagePreferences.enableRewatchingNextUp)
        assertEquals(AppPreference.SkipBack.defaultValue * 1000, defaults.playbackPreferences.skipBackMs)
        assertEquals(AppPreference.SignInAuto.defaultValue, defaults.signInAutomatically)
    }
}
