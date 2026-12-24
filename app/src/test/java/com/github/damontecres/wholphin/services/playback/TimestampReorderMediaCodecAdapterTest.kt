@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.services.playback

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ThrowingRunnable
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import com.github.damontecres.wholphin.services.PlaybackDiagnosticsRecorder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import kotlin.math.roundToLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimestampReorderMediaCodecAdapterTest {
    private class FakeAdapter : MediaCodecAdapter by mockk(relaxed = true) {
        val outputQueue = ArrayDeque<Pair<Long, Int>>()

        override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int {
            if (outputQueue.isEmpty()) return MediaCodec.INFO_TRY_AGAIN_LATER
            val (ptsUs, flags) = outputQueue.removeFirst()
            bufferInfo.set(0, if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) 0 else 1024, ptsUs, flags)
            return 0
        }
    }

    @Test
    fun `healthy reordered B-frame stream with valid ctts never activates relabeling`() {
        val fake = FakeAdapter()
        var now = 0L
        val adapter =
            TimestampReorderMediaCodecAdapter(
                delegate = fake,
                codecName = "c2.amlogic.hevc.decoder",
                maxNumReorderSamples = 2,
                clockMs = { now },
            )
        val frameUs = 41_708L
        // Properly muxed stream: decode-order input carries display-order PTS (I, P, B, B)
        val inputPts = listOf(0L, 3 * frameUs, 1 * frameUs, 2 * frameUs, 6 * frameUs, 4 * frameUs, 5 * frameUs)
        val outputPts = inputPts.sorted()

        inputPts.forEachIndexed { idx, pts ->
            adapter.queueInputBuffer(idx, 0, 1000, pts, 0)
        }
        outputPts.forEach { fake.outputQueue.addLast(it to 0) }

        val info = MediaCodec.BufferInfo()
        val observed = mutableListOf<Long>()
        repeat(outputPts.size) {
            now += 42
            assertEquals(0, adapter.dequeueOutputBufferIndex(info))
            observed.add(info.presentationTimeUs)
        }

        assertFalse(adapter.isRelabelingActive)
        assertEquals(outputPts, observed)
    }

    @Test
    fun `missing ctts 23_976fps HEVC stream activates relabeling and outputs monotonic zero-drift timestamps`() {
        val fake = FakeAdapter()
        val diagnostics = PlaybackDiagnosticsRecorder()
        var now = 0L
        val adapter =
            TimestampReorderMediaCodecAdapter(
                delegate = fake,
                codecName = "c2.amlogic.hevc.decoder",
                maxNumReorderSamples = 2,
                diagnostics = diagnostics,
                clockMs = { now },
            )

        // Simulate 2,400 frames (~100s) of 23.976fps HEVC with PTS == DTS (decode order)
        // and B-pyramid reordering: decode order [P, B1, B2, B3] -> display order [B1, B2, B3, P]
        val totalFrames = 2400
        val decodePts = LongArray(totalFrames) { i -> ((i - 2) * 1_000_000.0 * 1001.0 / 24000.0).roundToLong() }

        val observed = mutableListOf<Long>()
        val info = MediaCodec.BufferInfo()
        var inIdx = 0
        var gopStart = 0

        while (gopStart < totalFrames) {
            val gopEnd = minOf(gopStart + 4, totalFrames)
            // Queue 4 frames of a mini-GOP in decode order (monotonic PTS == DTS)
            while (inIdx < gopEnd) {
                adapter.queueInputBuffer(inIdx % 8, 0, 2048, decodePts[inIdx], 0)
                inIdx++
            }
            // Codec emits frames in display order, echoing each frame's decode-order PTS
            val displayOrder =
                if (gopEnd - gopStart == 4) {
                    listOf(decodePts[gopStart + 1], decodePts[gopStart + 2], decodePts[gopStart + 3], decodePts[gopStart])
                } else {
                    (gopStart until gopEnd).map { decodePts[it] }
                }
            displayOrder.forEach { fake.outputQueue.addLast(it to 0) }
            repeat(displayOrder.size) {
                now += 42
                assertEquals(0, adapter.dequeueOutputBufferIndex(info))
                observed.add(info.presentationTimeUs)
            }
            gopStart = gopEnd
        }

        assertTrue("Relabeling should activate after repeated backward jumps", adapter.isRelabelingActive)
        // After the 2nd mini-GOP triggers activation (frame index 7), every remaining frame must be strictly monotonic
        // and match the exact decodePts timeline with 0 drift.
        for (i in 8 until observed.size) {
            assertTrue(
                "Expected monotonic PTS at frame $i: prev=${observed[i - 1]}, cur=${observed[i]}",
                observed[i] > observed[i - 1],
            )
            assertEquals("Zero drift at frame $i", decodePts[i], observed[i])
        }
        assertTrue(diagnostics.formatReport().contains("activated=true"))
    }

    @Test
    fun `open-GOP seek with discarded RASL frames resynchronizes via maxNumReorderSamples pruning`() {
        val fake = FakeAdapter()
        var now = 0L
        val adapter =
            TimestampReorderMediaCodecAdapter(
                delegate = fake,
                codecName = "c2.amlogic.hevc.decoder",
                maxNumReorderSamples = 2,
                clockMs = { now },
            )
        val step = 41_708L

        // Trigger activation first (2 mini-GOPs)
        for (g in 0 until 2) {
            val base = g * 3 * step
            for (k in 0 until 3) adapter.queueInputBuffer(k, 0, 1000, base + k * step, 0)
            fake.outputQueue.addLast((base + 1 * step) to 0)
            fake.outputQueue.addLast((base + 2 * step) to 0)
            fake.outputQueue.addLast(base to 0)
            val info = MediaCodec.BufferInfo()
            repeat(3) {
                now += 42
                adapter.dequeueOutputBufferIndex(info)
            }
        }
        assertTrue(adapter.isRelabelingActive)

        // Simulate seek + flush to CRA at 10s, followed by 2 RASL frames discarded by decoder without output
        adapter.flush()
        val seekBase = 10_000_000L
        val queued = (0 until 13).map { seekBase + it * step }
        queued.forEachIndexed { idx, pts -> adapter.queueInputBuffer(idx % 8, 0, 1000, pts, 0) }

        // Codec outputs CRA (idx 0), discards RASL (idx 1, 2), then outputs normal reordered GOPs
        val emitted =
            listOf(
                queued[0],
                queued[4],
                queued[5],
                queued[3],
                queued[7],
                queued[8],
                queued[6],
                queued[10],
                queued[11],
                queued[9],
                queued[12],
            )
        emitted.forEach { fake.outputQueue.addLast(it to 0) }

        val info = MediaCodec.BufferInfo()
        val out = mutableListOf<Long>()
        repeat(emitted.size) {
            now += 42
            adapter.dequeueOutputBufferIndex(info)
            out.add(info.presentationTimeUs)
        }

        // All output timestamps after seek must be strictly monotonic and resynced by the final frame
        for (i in 1 until out.size) {
            assertTrue("Monotonic after seek at $i: ${out[i - 1]} -> ${out[i]}", out[i] > out[i - 1])
        }
        assertEquals(queued[12], out.last())
    }

    @Test
    fun `relabeling stops when the input turns out to be reordered after all`() {
        val fake = FakeAdapter()
        val adapter =
            TimestampReorderMediaCodecAdapter(
                delegate = fake,
                codecName = "c2.amlogic.hevc.decoder",
                maxNumReorderSamples = 2,
                clockMs = { 0L },
            )
        val step = 41_708L
        val info = MediaCodec.BufferInfo()
        for (g in 0 until 2) {
            val base = g * 3 * step
            for (k in 0 until 3) adapter.queueInputBuffer(k, 0, 1000, base + k * step, 0)
            listOf(base + step, base + 2 * step, base).forEach { fake.outputQueue.addLast(it to 0) }
            repeat(3) { adapter.dequeueOutputBufferIndex(info) }
        }
        assertTrue(adapter.isRelabelingActive)

        // I, P, B, B with correct display times: arrival order would now be wrong
        val input = listOf(6 * step, 9 * step, 7 * step, 8 * step)
        input.forEachIndexed { index, pts -> adapter.queueInputBuffer(index, 0, 1000, pts, 0) }
        assertFalse(adapter.isRelabelingActive)
        input.sorted().forEach { fake.outputQueue.addLast(it to 0) }
        val observed =
            input.map {
                adapter.dequeueOutputBufferIndex(info)
                info.presentationTimeUs
            }
        assertEquals(input.sorted(), observed)
        assertFalse(adapter.isRelabelingActive)
    }

    @Test
    fun `no MediaCodecAdapter method is left at its interface default`() {
        // A wrapper that misses a default method still compiles; it just stops reaching the real codec adapter
        val missed =
            MediaCodecAdapter::class.java.methods
                .filterNot { Modifier.isStatic(it.modifiers) }
                .filter { method ->
                    TimestampReorderMediaCodecAdapter::class.java
                        .getMethod(method.name, *method.parameterTypes)
                        .declaringClass == MediaCodecAdapter::class.java
                }.map { it.name }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun `default methods reach the real codec adapter`() {
        val delegate = mockk<MediaCodecAdapter>(relaxed = true)
        every { delegate.registerOnBufferAvailableListener(any()) } returns true
        val adapter = TimestampReorderMediaCodecAdapter(delegate, "c2.amlogic.hevc.decoder", maxNumReorderSamples = 2)
        val write = ThrowingRunnable<Exception> { }
        val listener = object : MediaCodecAdapter.OnBufferAvailableListener {}

        adapter.useBuffer(write)
        assertTrue(adapter.registerOnBufferAvailableListener(listener))

        verify(exactly = 1) { delegate.useBuffer(write) }
        verify(exactly = 1) { delegate.registerOnBufferAvailableListener(listener) }
    }

    @Test
    fun `factory skips audio codecs and tunneled video codecs`() {
        val fake = FakeAdapter()
        val delegateFactory =
            MediaCodecAdapter.Factory { fake }
        val factory = TimestampReorderMediaCodecAdapterFactory(delegateFactory)
        val codecInfo =
            androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                "c2.amlogic.hevc.decoder",
                MimeTypes.VIDEO_H265,
                MimeTypes.VIDEO_H265,
                null,
                true,
                false,
                true,
                false,
                false,
            )

        val audioConfig =
            MediaCodecAdapter.Configuration.createForAudioDecoding(
                codecInfo,
                MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 48000, 6),
                Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build(),
                null,
                null,
            )
        assertSame(fake, factory.createAdapter(audioConfig))

        val tunneledFormat =
            MediaFormat.createVideoFormat(MimeTypes.VIDEO_H265, 1920, 1080).apply {
                setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback, true)
            }
        val tunneledConfig =
            MediaCodecAdapter.Configuration.createForVideoDecoding(
                codecInfo,
                tunneledFormat,
                Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
                null,
                null,
            )
        assertSame(fake, factory.createAdapter(tunneledConfig))

        val normalConfig =
            MediaCodecAdapter.Configuration.createForVideoDecoding(
                codecInfo,
                MediaFormat.createVideoFormat(MimeTypes.VIDEO_H265, 1920, 1080),
                Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
                null,
                null,
            )
        assertTrue(factory.createAdapter(normalConfig) is TimestampReorderMediaCodecAdapter)
    }
}
