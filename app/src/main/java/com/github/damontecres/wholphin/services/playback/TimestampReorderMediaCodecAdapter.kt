@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.services.playback

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoInfo
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import com.github.damontecres.wholphin.services.PlaybackDiagnosticsRecorder

/**
 * Wraps a [MediaCodecAdapter.Factory] for non-tunneled video decoders to recover smoothly from
 * MP4/container files that omit composition offsets (`ctts`), where every video sample carries
 * decode-order timestamps (`PTS == DTS`) despite B-frame reordering.
 *
 * When a strict hardware Codec2 decoder (e.g. `c2.amlogic.hevc.decoder`, `c2.mtk.hevc.decoder`)
 * outputs frames in display order while echoing their decode-order input timestamps, reference
 * frames emerge 1–3 frame periods behind the previous output frame (-41/-83/-125 ms at 23.976 fps),
 * causing Media3's `MediaCodecVideoRenderer` to drop ~30–37% of frames as late.
 *
 * This adapter mirrors VLC's `timestamp_fifo` and `androidx/media#3352`:
 * - Completely dormant on healthy streams (where input PTS is already reordered or output PTS is
 *   monotonic); zero timestamps are modified unless repeated backward output jumps matching queued
 *   monotonic input timestamps are observed.
 * - Once activated for that codec instance, relabels output `BufferInfo.presentationTimeUs` in
 *   arrival order using the recorded queue of queued input timestamps, pruning entries beyond
 *   `maxNumReorderSamples` when a codec discards frames without output (e.g. RASL pictures after
 *   an open-GOP seek).
 * - Stops when an input timestamp steps back: the file does carry composition offsets, so arrival order would be wrong.
 *   While inputs only go up, arrival order is display order, so relabeling is harmless even if it wasn't needed.
 *   That is why a flush leaves it on: switching it off on every seek would judder until it was detected again.
 */
class TimestampReorderMediaCodecAdapterFactory(
    private val delegate: MediaCodecAdapter.Factory,
    private val diagnostics: PlaybackDiagnosticsRecorder? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : MediaCodecAdapter.Factory {
    override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        val adapter = delegate.createAdapter(configuration)
        if (!MimeTypes.isVideo(configuration.format.sampleMimeType)) {
            return adapter
        }
        val tunneled =
            runCatching {
                configuration.mediaFormat.getFeatureEnabled(
                    MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback,
                )
            }.getOrDefault(false)
        if (tunneled) {
            return adapter
        }
        return TimestampReorderMediaCodecAdapter(
            delegate = adapter,
            codecName = configuration.codecInfo.name ?: "unknown",
            maxNumReorderSamples = configuration.format.maxNumReorderSamples,
            diagnostics = diagnostics,
            clockMs = clockMs,
        )
    }
}

// Not `MediaCodecAdapter by delegate`: Kotlin leaves out Java default methods (useBuffer, registerOnBufferAvailableListener)
class TimestampReorderMediaCodecAdapter(
    private val delegate: MediaCodecAdapter,
    private val codecName: String,
    private val maxNumReorderSamples: Int,
    private val diagnostics: PlaybackDiagnosticsRecorder? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : ForwardingMediaCodecAdapter(delegate) {
    private data class PendingSample(
        val ptsUs: Long,
        val inputSeq: Long,
    )

    private val lock = Any()
    private val arrivalOrderPtsQueue = ArrayDeque<Long>(MAX_QUEUE_SIZE)
    private val pendingCodecPtsQueue = ArrayDeque<PendingSample>(MAX_QUEUE_SIZE)
    private val recentBackJumpMs = ArrayDeque<Long>(BACK_JUMPS_TO_ACTIVATE + 1)

    private var nextInputSeq: Long = 0L
    private var lastQueuedInputPtsUs: Long = C.TIME_UNSET
    private var consecutiveMonotonicInputs: Int = 0
    private var maxRawOutputPtsUs: Long = C.TIME_UNSET

    @Volatile
    var isRelabelingActive: Boolean = false
        private set

    override fun queueInputBuffer(
        index: Int,
        offset: Int,
        size: Int,
        presentationTimeUs: Long,
        flags: Int,
    ) {
        if (shouldRecordInput(size, flags)) {
            recordQueuedInput(presentationTimeUs)
        }
        delegate.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
    }

    override fun queueSecureInputBuffer(
        index: Int,
        offset: Int,
        info: CryptoInfo,
        presentationTimeUs: Long,
        flags: Int,
    ) {
        val isEmptyEos =
            (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 &&
                info.numSubSamples == 0
        if (!isEmptyEos && shouldRecordInput(size = 1, flags = flags)) {
            recordQueuedInput(presentationTimeUs)
        }
        delegate.queueSecureInputBuffer(index, offset, info, presentationTimeUs, flags)
    }

    override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int {
        val index = delegate.dequeueOutputBufferIndex(bufferInfo)
        if (index < 0) return index
        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && bufferInfo.size == 0) {
            return index
        }
        processOutputTimestamp(bufferInfo)
        return index
    }

    override fun flush() {
        synchronized(lock) {
            arrivalOrderPtsQueue.clear()
            pendingCodecPtsQueue.clear()
            recentBackJumpMs.clear()
            nextInputSeq = 0L
            lastQueuedInputPtsUs = C.TIME_UNSET
            consecutiveMonotonicInputs = 0
            maxRawOutputPtsUs = C.TIME_UNSET
        }
        delegate.flush()
    }

    override fun release() {
        synchronized(lock) {
            arrivalOrderPtsQueue.clear()
            pendingCodecPtsQueue.clear()
            recentBackJumpMs.clear()
            nextInputSeq = 0L
            lastQueuedInputPtsUs = C.TIME_UNSET
            consecutiveMonotonicInputs = 0
            maxRawOutputPtsUs = C.TIME_UNSET
        }
        delegate.release()
    }

    private fun shouldRecordInput(
        size: Int,
        flags: Int,
    ): Boolean {
        if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return false
        if (Build.VERSION.SDK_INT >= 34 && (flags and MediaCodec.BUFFER_FLAG_DECODE_ONLY) != 0) return false
        if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && size == 0) return false
        return true
    }

    private fun recordQueuedInput(presentationTimeUs: Long) {
        synchronized(lock) {
            if (lastQueuedInputPtsUs != C.TIME_UNSET) {
                if (presentationTimeUs < lastQueuedInputPtsUs) {
                    // Input timestamps are already reordered (e.g. valid ctts or MKV B-frames),
                    // or a seek without flush occurred.
                    consecutiveMonotonicInputs = 0
                    if (isRelabelingActive && lastQueuedInputPtsUs - presentationTimeUs <= MAX_BACK_JUMP_US) {
                        isRelabelingActive = false
                        recentBackJumpMs.clear()
                        maxRawOutputPtsUs = C.TIME_UNSET
                        diagnostics?.recordEvent("pts_relabeling_stopped codec=$codecName")
                    }
                } else {
                    consecutiveMonotonicInputs++
                }
            } else {
                consecutiveMonotonicInputs = 1
            }
            lastQueuedInputPtsUs = presentationTimeUs

            if (arrivalOrderPtsQueue.size >= MAX_QUEUE_SIZE) {
                arrivalOrderPtsQueue.removeFirst()
                pendingCodecPtsQueue.removeFirst()
            }
            arrivalOrderPtsQueue.addLast(presentationTimeUs)
            pendingCodecPtsQueue.addLast(PendingSample(presentationTimeUs, nextInputSeq++))
        }
    }

    private fun processOutputTimestamp(bufferInfo: MediaCodec.BufferInfo) {
        synchronized(lock) {
            val rawPts = bufferInfo.presentationTimeUs
            val pendingIndex = pendingCodecPtsQueue.indexOfFirst { it.ptsUs == rawPts }
            val matchedInPending = pendingIndex >= 0
            val candidatePts =
                if (matchedInPending) {
                    val matchedSeq = pendingCodecPtsQueue[pendingIndex].inputSeq
                    // Allow a small margin above reported maxNumReorderSamples (e.g. HEVC B-pyramid
                    // reporting has_b_frames=2 while reordering across 3 frames) while still
                    // pruning discarded RASL frames based on input sequence distance.
                    val pruneDistance =
                        if (maxNumReorderSamples > 0) {
                            maxOf(maxNumReorderSamples + 2, 4).toLong()
                        } else {
                            DEFAULT_MAX_NUM_REORDER_SAMPLES.toLong()
                        }
                    var idx = pendingIndex
                    while (idx > 0 && matchedSeq - pendingCodecPtsQueue.first().inputSeq > pruneDistance) {
                        pendingCodecPtsQueue.removeFirst()
                        arrivalOrderPtsQueue.removeFirst()
                        idx--
                    }
                    pendingCodecPtsQueue.removeAt(idx)
                    arrivalOrderPtsQueue.removeFirst()
                } else {
                    rawPts
                }

            if (!isRelabelingActive) {
                if (maxRawOutputPtsUs != C.TIME_UNSET && rawPts < maxRawOutputPtsUs) {
                    val backJumpUs = maxRawOutputPtsUs - rawPts
                    if (backJumpUs > MAX_BACK_JUMP_US) {
                        // Large backward jump (>500 ms) indicates a seek/discontinuity without flush.
                        maxRawOutputPtsUs = rawPts
                        recentBackJumpMs.clear()
                    } else if (matchedInPending &&
                        backJumpUs >= MIN_BACK_JUMP_US &&
                        consecutiveMonotonicInputs >= MIN_MONOTONIC_INPUTS_FOR_DETECTION
                    ) {
                        diagnostics?.onNonMonotonicVideoPts(codecName, backJumpUs)
                        val now = clockMs()
                        while (recentBackJumpMs.isNotEmpty() && now - recentBackJumpMs.first() > DETECTION_WINDOW_MS) {
                            recentBackJumpMs.removeFirst()
                        }
                        recentBackJumpMs.addLast(now)
                        if (recentBackJumpMs.size >= BACK_JUMPS_TO_ACTIVATE) {
                            isRelabelingActive = true
                            diagnostics?.onPtsRelabelingActivated(
                                codecName = codecName,
                                backJumpUs = backJumpUs,
                                maxNumReorderSamples = maxNumReorderSamples,
                            )
                        }
                    }
                } else if (maxRawOutputPtsUs == C.TIME_UNSET || rawPts > maxRawOutputPtsUs) {
                    maxRawOutputPtsUs = rawPts
                }
            }

            if (isRelabelingActive && matchedInPending) {
                bufferInfo.presentationTimeUs = candidatePts
                diagnostics?.onPtsRelabeledFrame()
            }
        }
    }

    internal companion object {
        const val DEFAULT_MAX_NUM_REORDER_SAMPLES = 16
        const val MAX_QUEUE_SIZE = 64
        const val MIN_BACK_JUMP_US = 10_000L
        const val MAX_BACK_JUMP_US = 500_000L
        const val DETECTION_WINDOW_MS = 2_000L
        const val BACK_JUMPS_TO_ACTIVATE = 2
        const val MIN_MONOTONIC_INPUTS_FOR_DETECTION = 3
    }
}
