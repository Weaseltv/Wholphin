package com.github.damontecres.wholphin.leanback.shell

import android.app.Application
import android.view.View
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkRail
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkStep
import com.github.damontecres.wholphin.ui.coachmark.CoachMarkTour
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class CoachMarkOverlayStartTest {
    @Test
    fun `idle shell has no tour children and a second tour reuses both cards`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val tour = CoachMarkTour()
        val overlay = CoachMarkOverlayView(RuntimeEnvironment.getApplication(), tour, NavigationManager())
        tour.rail =
            object : CoachMarkRail {
                override fun has(step: CoachMarkStep) = step == CoachMarkStep.MENU

                override suspend fun bringIntoView(step: CoachMarkStep) = Unit
            }
        try {
            overlay.start(scope)
            assertEquals(View.GONE, overlay.visibility)
            assertEquals(0, overlay.childCount)

            tour.start()
            tour.begin()
            assertEquals(View.VISIBLE, overlay.visibility)
            assertEquals(3, overlay.childCount)
            val full = overlay.getChildAt(1)
            val compact = overlay.getChildAt(2)
            tour.end()
            assertEquals(View.GONE, overlay.visibility)

            tour.start()
            tour.begin()
            assertEquals(3, overlay.childCount)
            assertSame(full, overlay.getChildAt(1))
            assertSame(compact, overlay.getChildAt(2))
        } finally {
            overlay.stop()
            scope.cancel()
        }
    }
}
