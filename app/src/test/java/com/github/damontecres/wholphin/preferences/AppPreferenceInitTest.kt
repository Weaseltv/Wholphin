package com.github.damontecres.wholphin.preferences

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App start loads `AppPreference`'s companion first (through `AppPreferencesSerializer`). The 2026-11-30 Alpha crashed
 * there: the companion read a flag declared in AppPreference.kt, which ran that file's lists against the half-built
 * companion and left a null in them. Run this class on its own (`--tests`) so no earlier test has loaded the classes.
 */
class AppPreferenceInitTest {
    @Test
    fun companionFirstLeavesNoNullSettings() {
        assertNotNull(AppPreference.ThemeColors)
        assertTrue(kidHiddenPreferences.all { it != null })
        assertTrue(basicPreferences.all { group -> group.preferences.all { it != null } })
    }
}
