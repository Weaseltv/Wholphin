package com.github.damontecres.wholphin.preferences

import com.github.damontecres.wholphin.BuildConfig

/*
 * Kept out of AppPreference.kt on purpose: `AppPreference`'s companion reads these while it initializes, and a
 * top-level value in AppPreference.kt would first run that file's other top-level lists, which read the half-built
 * companion and crash the app at start (Alpha, 2026-11-30).
 */

/**
 * WeaselPlex offers only its own theme for now (owner, 2026-11-30: new themes will come later). The other themes stay
 * in the code; a profile that picked one before shows WeaselPlex (`AppShell.onPreferences`).
 */
val WEASELPLEX_ONLY_THEME = BuildConfig.FLAVOR == "weaselfin"

/**
 * Hidden from WeaselPlex Settings (owner, 2026-11-30), not deleted: Customize home page, Customize Navigation Drawer
 * Items and Requests connection. Nothing else opens them, so members can't reach them.
 */
val HIDE_OWNER_REMOVED_ROWS = BuildConfig.FLAVOR == "weaselfin"
