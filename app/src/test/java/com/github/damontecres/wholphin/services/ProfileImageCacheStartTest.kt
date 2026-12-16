package com.github.damontecres.wholphin.services

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.UUID

class ProfileImageCacheStartTest {
    @Test
    fun `injecting the cache does not wait for a preferences snapshot`() {
        val id = UUID.randomUUID()
        val prefs =
            mockk<SharedPreferences> {
                every { all } returns mapOf("version.$id" to 7, "version.bad" to 4, "avatar.$id" to "example")
            }
        val context =
            mockk<Context> {
                every { packageName } returns "test"
                every { getSharedPreferences("test_profile_pictures", Context.MODE_PRIVATE) } returns prefs
            }
        val cache = SharedPrefsProfileImageCache(context)
        verify(exactly = 0) { prefs.all }
        val versions = cache.versions
        assertEquals(mapOf(id to 7), versions.value)
        assertSame(versions, cache.versions)
        verify(exactly = 1) { prefs.all }
    }
}
