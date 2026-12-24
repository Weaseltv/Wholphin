package com.github.damontecres.wholphin.util

import android.app.ActivityManager
import android.content.Context

/**
 * How much this box can afford to keep in memory for faster navigation.
 *
 * Customers use the Nvidia Shield (2-3 GB), onn 4K Pro (3 GB) and Xiaomi TV Box (2 GB). None of
 * them reports [ActivityManager.isLowRamDevice], so that flag alone never protects the 2 GB ones.
 */
enum class DeviceMemory(
    /** Menu pages kept for the next menu switch, and for how long */
    val drawerPages: Int,
    val drawerKeepMs: Long,
    /** Collection and movie pages kept after Back */
    val detailPages: Int,
    /** Streaming services' whole title lists: up to about 2,000 titles each, an estimated 8 MB */
    val streamingLists: Int,
) {
    /** The system asked apps to stay small. Keep nothing extra. */
    LOW(drawerPages = 0, drawerKeepMs = 0L, detailPages = 0, streamingLists = 1),

    /** 2 GB boxes. */
    COMPACT(drawerPages = 2, drawerKeepMs = 60_000L, detailPages = 1, streamingLists = 3),

    /** 3 GB and up. */
    ROOMY(drawerPages = 6, drawerKeepMs = 300_000L, detailPages = 2, streamingLists = 5),
    ;

    companion object {
        // A 2 GB box reports a little under 2 GiB and a 3 GB box about 2.8 GiB.
        internal const val ROOMY_BYTES = 2_500L * 1024 * 1024

        fun of(context: Context): DeviceMemory {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return COMPACT
            val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            return of(manager.isLowRamDevice, info.totalMem)
        }

        internal fun of(
            lowRamDevice: Boolean,
            totalBytes: Long,
        ): DeviceMemory =
            when {
                lowRamDevice -> LOW
                totalBytes < ROOMY_BYTES -> COMPACT
                else -> ROOMY
            }
    }
}
