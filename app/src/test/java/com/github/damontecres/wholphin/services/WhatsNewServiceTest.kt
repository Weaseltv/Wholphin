package com.github.damontecres.wholphin.services

import android.app.Application
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [33])
class WhatsNewServiceTest {
    @Test
    fun `recreation keeps one pending popup and dismissal survives a restart`() =
        runBlocking {
            val manager = mockk<PackageManager>()
            val context =
                object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                    override fun getPackageManager() = manager
                }
            val info =
                PackageInfo().apply {
                    versionName = "v1.2.55-alpha"
                    firstInstallTime = 1L
                    lastUpdateTime = 2L
                }
            every { manager.getPackageInfo(any<String>(), 0) } returns info

            val service = WhatsNewService(context)
            List(2) { launch(Dispatchers.IO) { service.check() } }.joinAll()
            assertEquals("1.2.55", service.entry.value?.version)
            verify(exactly = 1) { manager.getPackageInfo(any<String>(), 0) }

            service.dismiss()
            assertNull(service.entry.value)
            val restarted = WhatsNewService(context)
            restarted.check()
            assertNull(restarted.entry.value)
            info.lastUpdateTime = 3L
            restarted.check()
            assertEquals("1.2.55", restarted.entry.value?.version)
        }
}
