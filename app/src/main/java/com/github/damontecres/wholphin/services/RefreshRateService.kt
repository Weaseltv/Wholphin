package com.github.damontecres.wholphin.services

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import com.github.damontecres.wholphin.MainActivity
import com.github.damontecres.wholphin.ui.showToast
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/**
 * Handles determining whether the refresh rate and/or resolution of the display need to changed when playing media
 */
@Singleton
class RefreshRateService
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val diagnosticsRecorder: PlaybackDiagnosticsRecorder,
    ) {
        /**
         * Find the best display mode for the given stream and signal to change to it
         */
        suspend fun changeRefreshRate(
            stream: MediaStream,
            switchRefreshRate: Boolean,
            switchResolution: Boolean,
        ) = withContext(WholphinDispatchers.IO) {
            val displayManager =
                MainActivity.instance.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            val currentDisplayMode = display.mode
            val beforeDesc = formatDisplayMode(currentDisplayMode)
            if (!switchRefreshRate && !switchResolution) {
                Timber.v("Not switching either refresh rate nor resolution")
                diagnosticsRecorder.recordDisplaySwitch(beforeDesc, beforeDesc, "disabled")
                return@withContext
            }
            val displayModes =
                display.supportedModes
                    .orEmpty()
                    .map { DisplayMode(it) }
                    .sortedWith(
                        compareByDescending<DisplayMode>({ it.physicalWidth * it.physicalHeight })
                            .thenBy { it.refreshRateRounded },
                    )

            require(stream.type == MediaStreamType.VIDEO) { "Stream is not video" }
            val width = stream.width
            val height = stream.height
            val frameRate =
                if (switchRefreshRate) stream.realFrameRate else currentDisplayMode.refreshRate
            if (width == null || height == null || frameRate == null) {
                Timber.w("Video stream missing required info: width=%s, height=%s, frameRate=%s", width, height, frameRate)
                diagnosticsRecorder.recordDisplaySwitch(beforeDesc, beforeDesc, "missing_stream_info")
                return@withContext
            }
            Timber.d("Getting refresh rate for: width=%s, height=%s, frameRate=%s", width, height, frameRate)
            val targetMode =
                findDisplayMode(
                    displayModes = displayModes,
                    streamWidth = width,
                    streamHeight = height,
                    targetFrameRate = frameRate,
                    refreshRateSwitch = switchRefreshRate,
                    resolutionSwitch = switchResolution,
                )
            Timber.i("Found display mode: %s, current=%s", targetMode, currentDisplayMode)
            if (targetMode == null) {
                diagnosticsRecorder.recordDisplaySwitch(beforeDesc, beforeDesc, "no_match")
                return@withContext
            }
            if (targetMode.modeId == currentDisplayMode.modeId) {
                diagnosticsRecorder.recordDisplaySwitch(beforeDesc, beforeDesc, "already_matched")
                return@withContext
            }
            val listener = Listener(display.displayId)
            displayManager.registerDisplayListener(
                listener,
                Handler(Looper.myLooper() ?: Looper.getMainLooper()),
            )
            var switchResult = "switched"
            try {
                MainActivity.instance.changeDisplayMode(targetMode.modeId)
                val result =
                    withTimeoutOrNull(5.seconds) {
                        listener.deferred.await()
                    }
                if (result == null) {
                    switchResult = "timed_out"
                    Timber.w("Timed out waiting for display change")
                    showToast(context, "Refresh rate switch is taking a long time")
                }
            } catch (ex: Exception) {
                switchResult = "error:${ex.javaClass.simpleName}"
                Timber.w(ex, "Exception waiting for refresh rate switch")
            } finally {
                displayManager.unregisterDisplayListener(listener)
            }
            val afterDesc = formatDisplayMode(display.mode)
            Timber.i("Display mode after switch (%s): %s", switchResult, afterDesc)
            diagnosticsRecorder.recordDisplaySwitch(beforeDesc, afterDesc, switchResult)
            val targetRate = (targetMode.refreshRate * 1000).roundToInt()
            val isSeamless =
                targetRate == (currentDisplayMode.refreshRate * 1000).roundToInt() ||
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        currentDisplayMode.alternativeRefreshRates
                            .map { (it * 1000).roundToInt() }
                            .any { it % targetRate == 0 }
                    } else {
                        false
                    }
            if (!isSeamless) {
                Timber.v("Waiting for non-seamless switch")
                // Wait the recommended 2 seconds (https://developer.android.com/media/optimize/performance/frame-rate)
                delay(2.seconds)
            }
        }

        private fun formatDisplayMode(mode: Display.Mode?): String? =
            mode?.let {
                "${it.physicalWidth}x${it.physicalHeight}@${String.format(
                    java.util.Locale.US,
                    "%.3f",
                    it.refreshRate,
                )}Hz(id=${it.modeId})"
            }

        /**
         * Reset the display mode to the original
         */
        fun resetRefreshRate() {
            MainActivity.instance.changeDisplayMode(0)
        }

        /**
         * Listens for the display to change so we known the refresh rate or resolution is updated
         */
        private class Listener(
            val displayId: Int,
        ) : DisplayManager.DisplayListener {
            val deferred = CompletableDeferred<Unit>()

            override fun onDisplayAdded(displayId: Int) {
            }

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == this.displayId) {
                    Timber.v("Got display change for $displayId")
                    deferred.complete(Unit)
                }
            }

            override fun onDisplayRemoved(displayId: Int) {
            }
        }

        companion object {
            /**
             * Find the best display mode for the given stream & preferences
             *
             * @param displayModes candidates that are sorted by resolution and frame rate descending
             */
            fun findDisplayMode(
                displayModes: List<DisplayMode>,
                streamWidth: Int,
                streamHeight: Int,
                targetFrameRate: Float,
                refreshRateSwitch: Boolean,
                resolutionSwitch: Boolean,
            ): DisplayMode? {
                val streamRate = targetFrameRate.times(1000).roundToInt()
//                Timber.v("display modes: %s", displayModes.joinToString("\n"))
                val candidates =
                    if (refreshRateSwitch) {
                        displayModes
                            .filterNot { it.physicalHeight < streamHeight || it.physicalWidth < streamWidth }
                            .filter { frameRateMatches(it.refreshRateRounded, streamRate) }
                    } else {
                        displayModes
                            .filterNot { it.physicalHeight < streamHeight || it.physicalWidth < streamWidth }
                    }
//                Timber.v("display modes candidates: %s", candidates.joinToString("\n"))
                return if (!resolutionSwitch) {
                    // Stay at the highest resolution and take its best rate; only an exact rate is worth a lower one
                    val highest = candidates.maxOfOrNull { it.physicalWidth * it.physicalHeight }
                    candidates
                        .filter {
                            isNativeFrameRateMatch(it.refreshRateRounded, streamRate) &&
                                (it.refreshRateRounded == streamRate || it.physicalWidth * it.physicalHeight == highest)
                        }.minWithOrNull(
                            compareByDescending<DisplayMode> { it.physicalWidth * it.physicalHeight }
                                .thenBy { abs(it.refreshRateRounded - streamRate) },
                        )
                        ?: candidates.maxWithOrNull(
                            compareBy<DisplayMode> { it.physicalWidth * it.physicalHeight }
                                .thenBy { isIntegerMultipleMatch(it.refreshRateRounded, streamRate) },
                        )
                } else {
                    // Exact (within tolerance) resolution & frame rate
                    candidates
                        .filter {
                            it.physicalWidth == streamWidth &&
                                it.physicalHeight == streamHeight &&
                                isNativeFrameRateMatch(it.refreshRateRounded, streamRate)
                        }.minByOrNull { abs(it.refreshRateRounded - streamRate) }
                        // Next highest resolution, native frame rate
                        ?: candidates
                            .filter {
                                it.physicalWidth >= streamWidth &&
                                    it.physicalHeight >= streamHeight &&
                                    isNativeFrameRateMatch(it.refreshRateRounded, streamRate)
                            }.minWithOrNull(
                                compareBy<DisplayMode> { it.physicalWidth * it.physicalHeight }
                                    .thenBy { abs(it.refreshRateRounded - streamRate) },
                            )
                        // Exact resolution, acceptable frame rate
                        ?: candidates.lastOrNull {
                            it.physicalWidth == streamWidth &&
                                it.physicalHeight == streamHeight &&
                                frameRateMatches(it.refreshRateRounded, streamRate)
                        }
                        // Next highest resolution, acceptable frame rate
                        ?: candidates.lastOrNull {
                            it.physicalWidth >= streamWidth &&
                                it.physicalHeight >= streamHeight &&
                                frameRateMatches(it.refreshRateRounded, streamRate)
                        }
                        // Fall back to largest resolution, native frame rate
                        ?: candidates
                            .filter { isNativeFrameRateMatch(it.refreshRateRounded, streamRate) }
                            .minWithOrNull(
                                compareByDescending<DisplayMode> { it.physicalWidth * it.physicalHeight }
                                    .thenBy { abs(it.refreshRateRounded - streamRate) },
                            )
                        // Finally, just the highest resolution
                        ?: candidates.maxByOrNull { it.physicalWidth * it.physicalHeight }
                }
            }

            /** Tolerance in milli-Hz (±0.05 Hz) so 23.976 matches 23.98 Hz displays rather than missing them. */
            private const val FRAME_RATE_TOLERANCE_MILLI_HZ = 50

            private fun isNativeFrameRateMatch(
                refreshRateRounded: Int,
                streamRate: Int,
            ): Boolean = abs(refreshRateRounded - streamRate) <= FRAME_RATE_TOLERANCE_MILLI_HZ

            private fun isIntegerMultipleMatch(
                refreshRateRounded: Int,
                streamRate: Int,
            ): Boolean {
                if (streamRate <= 0) return false
                val multiple = (refreshRateRounded.toDouble() / streamRate).roundToInt()
                return multiple >= 1 && abs(refreshRateRounded - multiple * streamRate) <= FRAME_RATE_TOLERANCE_MILLI_HZ
            }

            fun frameRateMatches(
                refreshRateRounded: Int,
                streamRate: Int,
            ): Boolean {
                if (streamRate <= 0) return false
                return isIntegerMultipleMatch(refreshRateRounded, streamRate) ||
                    abs(refreshRateRounded - (streamRate * 2.5).roundToInt()) <= FRAME_RATE_TOLERANCE_MILLI_HZ // eg 23.976 & 59.94, 24 & 60
            }
        }
    }

/**
 * Wrapper for a [Display.Mode]
 */
data class DisplayMode(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRate: Float,
) {
    val refreshRateRounded: Int = (refreshRate * 1000).roundToInt()

    constructor(mode: Display.Mode) : this(
        mode.modeId,
        mode.physicalWidth,
        mode.physicalHeight,
        mode.refreshRate,
    )
}
