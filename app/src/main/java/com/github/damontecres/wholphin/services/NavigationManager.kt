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
                _backStackFlow.value = list.snapshot()
            }

        private fun observable(initial: Collection<Destination>): ObservableBackStack<Destination> =
            ObservableBackStack(initial) { _backStackFlow.value = it }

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
            while (backStack.size > 1) {
                backStack.removeLastOrNull()
            }
            if (backStack[0] !is Destination.Home) {
                backStack[0] = Destination.Home()
            }
            log()
        }

        /**
         * Go all the way back to the home page, and reload it from scratch
         */
        fun reloadHome() {
            goToHome()
            val id = (backStack[0] as Destination.Home).id + 1
            backStack[0] = Destination.Home(id)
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
            while (backStack.size > 1) {
                backStack.removeLastOrNull()
            }
            if (backStack.isEmpty()) {
                backStack.add(0, destination)
            } else {
                backStack[0] = destination
            }
            log()
        }

        private fun log() {
            val dest = backStack.lastOrNull().toString()
            NavTiming.navigated(backStack.lastOrNull())
            Timber.i("Current Destination: %s", dest)
            ACRA.errorReporter.putCustomData("destination", dest)
        }
    }
