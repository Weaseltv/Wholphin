package com.github.damontecres.wholphin.services

import com.github.damontecres.wholphin.ui.nav.Destination
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.acra.ACRA
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages navigating between pages and manages the app's back stack
 *
 * No-Compose UI (2026-11-22): [backStack] is an [ObservableBackStack]; the shell's NavHost follows [backStackFlow].
 */
@Singleton
class NavigationManager
    @Inject
    constructor() {
        private val _backStackFlow = MutableStateFlow<List<Destination>>(listOf(Destination.Home()))

        /** The back stack after every change, for the shell (a copy; never empty in practice) */
        val backStackFlow: StateFlow<List<Destination>> = _backStackFlow.asStateFlow()

        /**
         * The pages, Home first. Assigning a list (eg the restored one in MainActivity) copies it into a new observable
         * back stack.
         */
        var backStack: MutableList<Destination> = observable(listOf(Destination.Home()))
            set(value) {
                val list = observable(value.toList())
                field = list
                publishStack(list.snapshot())
            }

        private fun observable(initial: Collection<Destination>): ObservableBackStack<Destination> =
            ObservableBackStack(initial) { publishStack(it) }

        /**
         * Start [NavTiming] / [PerfTrace] BEFORE publishing to [backStackFlow] so collectors on
         * `Dispatchers.Main.immediate` (like [AppShell]'s `NavHost.apply`) always execute under
         * the new navigation's [NavTiming.Trip] and `PerfTrace` run.
         */
        private fun publishStack(snapshot: List<Destination>) {
            if (snapshot.isNotEmpty() && snapshot != _backStackFlow.value) {
                NavTiming.navigated(snapshot.lastOrNull())
            }
            _backStackFlow.value = snapshot
        }

        /**
         * Goes up each time the app is sent back to Home ([goToHome]): from the side menu, or on the way to another
         * side menu page. Home reads it when it opens: when it has changed since Home was last shown, Home starts at
         * its top row; when it hasn't (coming back from a title opened from one of its rows), Home keeps its place
         * (owner, 2026-11-11)
         */
        var homeVisit = 0
            private set

        init {
            NavTiming.navigated(backStack.lastOrNull())
        }

        /**
         * Go to the specified [com.github.damontecres.wholphin.ui.nav.Destination]
         */
        fun navigateTo(destination: Destination) {
            backStack.add(destination)
            log()
        }

        /**
         * Go to the specified [Destination], but reset the back stack to Home first
         */
        fun navigateToFromDrawer(destination: Destination) {
            // Emit a single drawer move. An intermediate Home visit would start a second
            // refresh and consume the input timestamp intended for the selected page.
            homeVisit++
            val home = backStack.firstOrNull() as? Destination.Home ?: Destination.Home()
            backStack = mutableListOf(home, destination)
            log()
        }

        /**
         * Go to the previous page
         */
        fun goBack() {
            synchronized(this) {
                if (backStack.size > 1) {
                    backStack.removeLastOrNull()
                }
            }
            log()
        }

        /**
         * Go all the way back to the home page
         */
        fun goToHome() {
            homeVisit++
            val home = backStack.firstOrNull() as? Destination.Home ?: Destination.Home()
            backStack = mutableListOf(home)
            log()
        }

        /**
         * Go all the way back to the home page, and reload it from scratch
         */
        fun reloadHome() {
            homeVisit++
            val nextId = ((backStack.firstOrNull() as? Destination.Home)?.id ?: 0) + 1
            backStack = mutableListOf(Destination.Home(nextId))
            log()
        }

        /**
         * Replace the current (top-most) page with the specified [Destination], keeping the rest of the back stack
         */
        fun replaceTop(destination: Destination) {
            synchronized(this) {
                if (backStack.isEmpty()) {
                    backStack.add(destination)
                } else {
                    backStack[backStack.lastIndex] = destination
                }
            }
            log()
        }

        /**
         * Resets the backstack to the specified destination
         */
        fun replace(destination: Destination) {
            backStack = mutableListOf(destination)
            log()
        }

        private fun log() {
            val dest = backStack.lastOrNull().toString()
            Timber.i("Current Destination: %s", dest)
            ACRA.errorReporter.putCustomData("destination", dest)
        }
    }
