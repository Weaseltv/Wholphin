package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceMemoryTest {
    private fun gib(value: Double) = (value * 1024 * 1024 * 1024).toLong()

    @Test
    fun `the tier follows the memory the box reports`() {
        assertEquals(DeviceMemory.COMPACT, DeviceMemory.of(false, gib(0.95)))
        assertEquals(DeviceMemory.COMPACT, DeviceMemory.of(false, gib(1.9)))
        assertEquals(DeviceMemory.ROOMY, DeviceMemory.of(false, gib(2.8)))
    }

    @Test
    fun `a low-RAM device keeps nothing whatever it reports`() {
        listOf(0.95, 1.9, 2.8).forEach { assertEquals(DeviceMemory.LOW, DeviceMemory.of(true, gib(it))) }
        assertEquals(0, DeviceMemory.LOW.drawerPages)
        assertEquals(0, DeviceMemory.LOW.detailPages)
    }

    @Test
    fun `a 2 GB box keeps fewer pages for a shorter time`() {
        assertEquals(2, DeviceMemory.COMPACT.drawerPages)
        assertEquals(1, DeviceMemory.COMPACT.detailPages)
        assertTrue(DeviceMemory.COMPACT.drawerKeepMs < DeviceMemory.ROOMY.drawerKeepMs)
    }
}
