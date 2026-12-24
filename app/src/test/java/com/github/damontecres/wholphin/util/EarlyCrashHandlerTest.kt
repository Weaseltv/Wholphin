package com.github.damontecres.wholphin.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class EarlyCrashHandlerTest {
    private val before = Thread.getDefaultUncaughtExceptionHandler()
    private val crash = IllegalStateException("crash during start-up")
    private val reported = mutableListOf<Throwable>()
    private val ended = mutableListOf<Throwable>()
    private val system = Thread.UncaughtExceptionHandler { _, error -> ended.add(error) }

    @Before
    fun setUp() = Thread.setDefaultUncaughtExceptionHandler(system)

    @After
    fun tearDown() = Thread.setDefaultUncaughtExceptionHandler(before)

    private fun handler(startReporter: () -> Unit) =
        EarlyCrashHandler(system, startReporter).also(Thread::setDefaultUncaughtExceptionHandler)

    @Test
    fun `a crash before the reporter started starts it and is reported`() {
        var starts = 0
        val handler =
            handler {
                starts++
                Thread.setDefaultUncaughtExceptionHandler { _, error -> reported.add(error) }
            }

        handler.uncaughtException(Thread.currentThread(), crash)

        assertEquals(1, starts)
        assertEquals(listOf<Throwable>(crash), reported)
        assertEquals(emptyList<Throwable>(), ended)
    }

    @Test
    fun `a crash still ends the app when the reporter can't start`() {
        handler { error("no reporter") }.uncaughtException(Thread.currentThread(), crash)

        assertEquals(listOf<Throwable>(crash), ended)
    }

    @Test
    fun `a crash the reporter hands back goes to the system once`() {
        val handler =
            handler {
                // As ACRA does when it is turned off: back to the handler it found
                val found = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                    reported.add(error)
                    found?.uncaughtException(thread, error)
                }
            }

        handler.uncaughtException(Thread.currentThread(), crash)

        assertEquals(listOf<Throwable>(crash), reported)
        assertEquals(listOf<Throwable>(crash), ended)
    }
}
