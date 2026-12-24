package com.github.damontecres.wholphin.util

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stands in for the crash reporter until it starts, so a crash during start-up is still reported.
 *
 * @param system the handler that was set before, which ends the app
 * @param startReporter starts the reporter (or waits for a start in progress), which sets its own default handler
 */
class EarlyCrashHandler(
    private val system: Thread.UncaughtExceptionHandler?,
    private val startReporter: () -> Unit,
) : Thread.UncaughtExceptionHandler {
    private val handedOver = AtomicBoolean(false)

    override fun uncaughtException(
        thread: Thread,
        error: Throwable,
    ) {
        // The reporter hands a crash back here when it is turned off or fails: that one goes on to the system
        if (handedOver.compareAndSet(false, true)) {
            runCatching(startReporter)
            val reporter = Thread.getDefaultUncaughtExceptionHandler()
            if (reporter != null && reporter !== this) {
                reporter.uncaughtException(thread, error)
                return
            }
        }
        system?.uncaughtException(thread, error)
    }
}
