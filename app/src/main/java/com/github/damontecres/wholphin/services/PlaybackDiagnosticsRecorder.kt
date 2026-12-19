package com.github.damontecres.wholphin.services

import android.os.Build
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bounded, privacy-safe in-memory playback telemetry that survives repetitive Android logcat
 * warnings (such as VideoRenderQualityTracker / CCodecBufferChannel spam) and is prepended to
 * support reports sent via [ServerReportService.sendAppLogs].
 *
 * Privacy contract: never record access tokens, API keys, URLs, usernames, or media titles.
 */
@Singleton
class PlaybackDiagnosticsRecorder
    @Inject
    constructor() {
        private val lock = Any()

        private var sessionHeader: SessionHeader? = null
        private val events = ArrayDeque<String>(MAX_EVENTS)
        private val snapshots = ArrayDeque<String>(MAX_SNAPSHOTS)

        private val nonMonotonicPtsCount = AtomicLong(0)
        private val maxBackwardPtsJumpUs = AtomicLong(0)
        private val relabeledFramesCount = AtomicLong(0)

        @Volatile
        private var relabelingActivated = false

        @Volatile
        private var relabelingCodec: String? = null

        data class SessionHeader(
            val backend: String,
            val playMethod: String,
            val container: String?,
            val videoCodec: String?,
            val videoProfile: String?,
            val videoLevel: Int?,
            val videoBitDepth: Int?,
            val videoResolution: String?,
            val videoFrameRate: Float?,
            val audioCodec: String?,
            val audioChannels: Int?,
            val tunnelingEnabled: Boolean,
            val audioOffloadEnabled: Boolean,
            val assPlaybackMode: String,
            val preloadEnabled: Boolean,
            val refreshRateSwitching: Boolean,
            val resolutionSwitching: Boolean,
            val downmixStereo: Boolean,
            val mpvHardwareDecoding: Boolean,
            val mpvUseGpuNext: Boolean,
            val displayModeBefore: String?,
            val displayModeAfter: String?,
            val refreshSwitchResult: String?,
            val audioOutputs: String?,
        )

        fun startSession(header: SessionHeader) {
            synchronized(lock) {
                sessionHeader = header
                events.clear()
                snapshots.clear()
                nonMonotonicPtsCount.set(0)
                maxBackwardPtsJumpUs.set(0)
                relabeledFramesCount.set(0)
                relabelingActivated = false
                relabelingCodec = null
                addEventLocked("session_start backend=${header.backend} method=${header.playMethod}")
            }
        }

        fun recordDisplaySwitch(
            before: String?,
            after: String?,
            result: String,
        ) {
            synchronized(lock) {
                sessionHeader =
                    sessionHeader?.copy(
                        displayModeBefore = before,
                        displayModeAfter = after,
                        refreshSwitchResult = result,
                    )
                addEventLocked("display_switch result=$result before=$before after=$after")
            }
        }

        fun recordEvent(event: String) {
            synchronized(lock) {
                addEventLocked(event)
            }
        }

        fun recordSnapshot(
            positionSec: Long,
            bufferedSec: Long,
            preloadAheadSec: Long?,
            playbackState: Int,
            renderedFrames: Int,
            skippedFrames: Int,
            droppedFrames: Int,
            droppedInputFrames: Int,
            maxConsecutiveDropped: Int,
            avgProcessingOffsetUs: Long?,
        ) {
            val line =
                buildString {
                    append("pos=").append(positionSec).append("s")
                    append(" buf=").append(bufferedSec).append("s")
                    if (preloadAheadSec != null) append(" preload=").append(preloadAheadSec).append("s")
                    append(" state=").append(playbackState)
                    append(" rendered=").append(renderedFrames)
                    append(" skipped=").append(skippedFrames)
                    append(" dropped=").append(droppedFrames)
                    append(" droppedIn=").append(droppedInputFrames)
                    append(" maxConsecDrop=").append(maxConsecutiveDropped)
                    if (avgProcessingOffsetUs != null) append(" avgProcOffsetUs=").append(avgProcessingOffsetUs)
                    append(" ptsRelabel=").append(relabelingActivated)
                    append(" relabeled=").append(relabeledFramesCount.get())
                }
            synchronized(lock) {
                if (snapshots.size >= MAX_SNAPSHOTS) snapshots.removeFirst()
                snapshots.addLast(line)
            }
        }

        fun onNonMonotonicVideoPts(
            codecName: String,
            backJumpUs: Long,
        ) {
            nonMonotonicPtsCount.incrementAndGet()
            var prev = maxBackwardPtsJumpUs.get()
            while (backJumpUs > prev && !maxBackwardPtsJumpUs.compareAndSet(prev, backJumpUs)) {
                prev = maxBackwardPtsJumpUs.get()
            }
            if (nonMonotonicPtsCount.get() == 1L) {
                recordEvent("non_monotonic_pts_detected codec=$codecName firstBackJumpMs=${backJumpUs / 1000}")
            }
        }

        fun onPtsRelabelingActivated(
            codecName: String,
            backJumpUs: Long,
            maxNumReorderSamples: Int,
        ) {
            relabelingActivated = true
            relabelingCodec = codecName
            Timber.w(
                "Activated arrival-order PTS relabeling for %s (backJumpMs=%d, maxReorder=%d)",
                codecName,
                backJumpUs / 1000,
                maxNumReorderSamples,
            )
            recordEvent(
                "pts_relabeling_activated codec=$codecName backJumpMs=${backJumpUs / 1000} maxReorder=$maxNumReorderSamples",
            )
        }

        fun onPtsRelabeledFrame() {
            relabeledFramesCount.incrementAndGet()
        }

        fun formatReport(): String =
            synchronized(lock) {
                val h = sessionHeader
                buildString {
                    appendLine("=== Playback Diagnostics ===")
                    appendLine(
                        "device=${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, hw=${Build.HARDWARE}, api=${Build.VERSION.SDK_INT})",
                    )
                    appendLine("fingerprint=${Build.FINGERPRINT}")
                    if (h == null) {
                        appendLine("session=none")
                    } else {
                        appendLine(
                            "session backend=${h.backend} playMethod=${h.playMethod} container=${h.container} " +
                                "video=${h.videoCodec}/${h.videoProfile}/L${h.videoLevel}/${h.videoBitDepth}bit " +
                                "${h.videoResolution}@${h.videoFrameRate} audio=${h.audioCodec}/${h.audioChannels}ch",
                        )
                        appendLine(
                            "config tunneling=${h.tunnelingEnabled} audioOffload=${h.audioOffloadEnabled} " +
                                "assMode=${h.assPlaybackMode} preload=${h.preloadEnabled} " +
                                "refreshSwitch=${h.refreshRateSwitching} resSwitch=${h.resolutionSwitching} " +
                                "downmixStereo=${h.downmixStereo} mpvHw=${h.mpvHardwareDecoding} mpvGpuNext=${h.mpvUseGpuNext}",
                        )
                        appendLine(
                            "display before=${h.displayModeBefore} after=${h.displayModeAfter} switchResult=${h.refreshSwitchResult}",
                        )
                        if (!h.audioOutputs.isNullOrBlank()) {
                            appendLine("audioOutputs=${h.audioOutputs}")
                        }
                    }
                    appendLine(
                        "ptsReorder activated=$relabelingActivated codec=$relabelingCodec " +
                            "nonMonotonicCount=${nonMonotonicPtsCount.get()} " +
                            "maxBackJumpMs=${maxBackwardPtsJumpUs.get() / 1000} " +
                            "relabeledFrames=${relabeledFramesCount.get()}",
                    )
                    if (events.isNotEmpty()) {
                        appendLine("-- Recent Events (${events.size}) --")
                        events.forEach { appendLine(it) }
                    }
                    if (snapshots.isNotEmpty()) {
                        appendLine("-- Periodic Snapshots (${snapshots.size}) --")
                        snapshots.forEach { appendLine(it) }
                    }
                }
            }

        private fun addEventLocked(event: String) {
            if (events.size >= MAX_EVENTS) events.removeFirst()
            events.addLast(event)
        }

        private companion object {
            const val MAX_EVENTS = 60
            const val MAX_SNAPSHOTS = 60
        }
    }
