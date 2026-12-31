package com.github.damontecres.wholphin.services

import android.content.Context
import androidx.core.content.edit
import com.github.damontecres.wholphin.util.Version
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** One release's What's New pop-up: [version] as major.minor.patch, and its bullets. */
data class WhatsNewEntry(
    val version: String,
    val notes: List<String>,
)

/**
 * What's New bullets for each release, rewritten from its GitHub release notes for everyday
 * viewers: short lines in US English covering only the main changes. The pop-up scrolls when
 * they don't all fit. Add the new version's entry before tagging a release. A version without
 * an entry shows no pop-up.
 */
private val notes1244 =
    listOf(
        "New Home rows: Trending Movies, Trending TV Shows, 90 Days - Recently Released and Movie Roulette.",
        "Recently Added is now two rows, one for movies and one for TV shows.",
        "Requests has one Activity page: see download progress live, what's waiting and what's ready to watch.",
        "A pop-up lets you know when something you requested is ready to watch.",
        "Shows that are still airing tell you when the next episode comes out.",
    )

private val notes1253 =
    listOf(
        "Settings has a new full-page look, and the highlighted option pulses so it's easy to spot.",
        "The official WeaselPlex user guide is in Settings under Help and opens right on your TV.",
        "Home has the same rows for everyone, and Home rows that had gone missing are back.",
        "When a request is ready, its pop-up stays selected until you pick Watch now or Dismiss, and closes after 10 seconds.",
        "Searches that find nothing now say so.",
    )

private val notes1256 =
    listOf(
        "WeaselPlex has a Christmas icon and banner on your TV.",
        "Snow falls while you browse in December and stops when you play a video.",
        "Home, libraries and streaming service pages open faster.",
        "Search results load faster and show movies and TV shows in separate rows.",
        "You can see request progress in search results and on title pages.",
    )

private val notes1259 =
    listOf(
        "Libraries, Collections, and Watchlist open much faster.",
        "Movie and TV show pages appear right away when you pick a title.",
        "Streaming service pages open sooner and switch between movies, shows, and sort lists right away.",
        "Search shows feedback right away and finds library matches faster while you type.",
        "Requests and Home posters load sooner when you open WeaselPlex.",
    )

private val notes1261 =
    listOf(
        "Fixed severe video choppiness and freezing on some movies and TV episodes while keeping original DirectPlay quality.",
        "Fixed a \"Playlist too large\" error when playing with transcoding and video preloading turned on.",
        "Improved automatic refresh rate matching for 24p movies on TVs that report 23.98 Hz.",
        "Accepting an app update is faster and more reliable, with a Retry button if a download gets interrupted.",
    )

private val notes1262 =
    listOf(
        "Libraries, collections, seasons and Watchlist open right away, then check for anything new.",
        "Requests that aren't out yet show when they're coming, like \"Not out until Dec 15, 2027\".",
        "Streaming service lists keep loading as you scroll and try again if something fails.",
        "On a TV with kid profiles, adults can now choose to go without a PIN. A warning explains what that means first.",
        "Fixes for playback, Search, and the Requests list.",
    )

private val notes1263 =
    listOf(
        "The regular WeaselPlex icon is back. If your home screen still shows the Christmas icon, restart your device.",
        "Right after you choose a profile, the side menu shows your libraries and Search looks through them.",
        "Changing audio or subtitles while you watch no longer leaves the video stuck.",
        "Pressing Play on a playlist now plays its videos, starting with the first one.",
        "On shows with many seasons, the season buttons no longer slide over the side menu.",
    )

internal val WhatsNewNotes: Map<String, List<String>> =
    mapOf(
        "1.2.63" to notes1263,
        "1.2.62" to notes1262,
        "1.2.61" to notes1261,
        // v1.2.60 (Advanced Settings crash fix) shipped the same day as v1.2.59, so most viewers
        // jump straight to v1.2.60; both show v1.2.59's notes, like v1.2.54 did for v1.2.53.
        "1.2.60" to notes1259,
        "1.2.59" to notes1259,
        "1.2.58" to notes1256,
        "1.2.57" to notes1256,
        "1.2.56" to notes1256,
        "1.2.55" to
            listOf(
                "Recently Added TV Shows shows how many episodes just arrived, like \"S4 · 26 New\" on a season or \"79 New\" on a show.",
                "Season cards name their show, like \"Mia and Me\" over \"Season 4\".",
                "A highlighted season's banner names the show and describes it when the season has no description.",
                "Streaming service pages show their current titles every time you open them.",
                "The CATEGORIES heading in Settings is no longer cut in half when you scroll.",
            ),
        // v1.2.54 (a Settings fix) shipped the same day as v1.2.53, so most viewers skip
        // v1.2.53; both show its notes, as v1.2.45 did for v1.2.44.
        "1.2.54" to notes1253,
        "1.2.53" to notes1253,
        "1.2.52" to
            listOf(
                "Fixed a crash on a show's season and episode page.",
                "Picking an episode from Next Up or Continue Watching opens the show with that episode selected, so you no longer have to scroll to it.",
            ),
        "1.2.51" to
            listOf(
                "Streaming service pages scroll smoothly again, and the top row of posters is no longer cut off.",
                "Going up to the buttons and back down returns you to the same title.",
                "Watched marks on streaming service pages stay up to date, including right after you mark a title watched or unwatched.",
                "Sort and filter menus no longer cover their button.",
            ),
        "1.2.50" to
            listOf(
                "WeaselPlex has been rebuilt for Android TV, and scrolling is smoother, even when you hold a button down.",
                "New \"Remove all filters\" button at the top of every filter list.",
                "The playlist page has a cleaner layout.",
                "After watching episodes back to back, the show's page opens on the episode you got to.",
                "Collections open much faster on kids' profiles.",
                "Movies start sooner, and the Cinema mode setting has been removed.",
                "WeaselPlex no longer has its own screensaver. Your TV's screensaver and sleep timer work as normal.",
                "Requests no longer offer 4K.",
            ),
        "1.2.49" to
            listOf(
                "Home appears right away when you open WeaselPlex, then its rows update.",
                "Your profiles show up right away when the app starts.",
                "The Genres and Studios tabs stay as you left them when you switch tabs.",
                "The WeaselPlex tour no longer starts by itself. Run it anytime from Settings → Help.",
            ),
        "1.2.48" to
            listOf(
                "Faster all around: pages change quicker, and movie, show and episode pages appear sooner.",
                "Home always opens at the top row, and coming back to Home no longer reloads everything.",
                "Posters you've seen before appear right away, and backdrops load faster.",
                "Streaming service pages open faster.",
                "Streaming service tiles no longer show a heart or watched mark.",
            ),
        "1.2.47" to
            listOf(
                "Fixed playback that kept stopping to load on some TVs while video was downloading ahead.",
                "Your TV keeps downloading ahead for the whole show, even after its storage space fills up.",
                "After a pause to load, playback now waits until there's enough video to keep going.",
                "If downloading ahead isn't keeping up, your TV switches to normal streaming automatically.",
            ),
        "1.2.46" to
            listOf(
                "On supported servers, your TV downloads video ahead to help avoid buffering when your connection gets busy.",
                "Seek within pre-loaded video without downloading that part again.",
                "Stored video stays available when the pre-load limit is reached, then clears when you finish or leave the player.",
                "Continue Watching removals now share your account's list across TV, Alpha and updated phone apps.",
            ),
        // Owner 2026-11-04: v1.2.45 keeps v1.2.44's notes, since most viewers had not updated to v1.2.44 yet.
        "1.2.45" to notes1244,
        "1.2.44" to notes1244,
        "1.2.43" to
            listOf(
                "New: a one-minute tour that shows you around Home, the side menu, your Watchlist, Requests and Settings.",
                "Press OK to move on, BACK to go back, or Skip tour to leave.",
                "Every account on your TV sees the tour once, including accounts you add later.",
                "Watch it again anytime from Settings → Help → WeaselPlex tour.",
            ),
    )

/**
 * Shows What's New once after the app is updated. An install counts once: it is remembered by
 * the package's update time, so the next update (or Alpha install) shows it again. A fresh
 * install is not an update and shows nothing; new viewers get the tour instead.
 */
@Singleton
class WhatsNewService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) {
        private val prefs by lazy { context.getSharedPreferences("whats_new", Context.MODE_PRIVATE) }
        private val _entry = MutableStateFlow<WhatsNewEntry?>(null)

        /** The pop-up waiting to be shown, if any */
        val entry: StateFlow<WhatsNewEntry?> = _entry.asStateFlow()

        @Volatile private var installedAt = NEVER

        /** Activity recreation can overlap an earlier check on IO. Only one may publish at a time. */
        @Synchronized
        fun check() {
            // Dismiss records the install before clearing the entry. A pending popup needs no reread.
            if (_entry.value != null) return
            val info =
                try {
                    context.packageManager.getPackageInfo(context.packageName, 0)
                } catch (ex: Exception) {
                    Timber.w(ex, "What's New: package info unavailable")
                    return
                }
            installedAt = info.lastUpdateTime
            val seen = prefs.getLong(SEEN_KEY, NEVER)
            if (seen == installedAt) return
            if (seen == NEVER && info.firstInstallTime == info.lastUpdateTime) {
                markSeen()
                return
            }
            val version = Version.fromStringLenient(info.versionName)?.let { "${it.major}.${it.minor}.${it.patch}" }
            val notes = version?.let { WhatsNewNotes[it] }
            if (version == null || notes.isNullOrEmpty()) {
                Timber.i("What's New: nothing written for %s", info.versionName)
                markSeen()
                return
            }
            Timber.i("What's New: showing %s after an update", version)
            _entry.value = WhatsNewEntry(version, notes)
        }

        /** OK (or BACK): not again until the next update. */
        fun dismiss() {
            markSeen()
            _entry.value = null
        }

        private fun markSeen() = prefs.edit { putLong(SEEN_KEY, installedAt) }

        private companion object {
            const val SEEN_KEY = "seen_install_time"
            const val NEVER = -1L
        }
    }
