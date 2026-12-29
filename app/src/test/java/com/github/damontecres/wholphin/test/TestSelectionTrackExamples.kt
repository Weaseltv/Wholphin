package com.github.damontecres.wholphin.test

import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import com.github.damontecres.wholphin.preferences.PlayerBackend
import com.github.damontecres.wholphin.ui.playback.TrackSelected
import com.github.damontecres.wholphin.ui.playback.TrackSelectionUtils
import org.jellyfin.sdk.model.api.MediaStreamType
import org.junit.Assert
import org.junit.Test

class TestSelectionTrackExamples {
    private fun expectSelection(
        builder: TestTracks.Builder,
        backend: PlayerBackend,
        audioIndex: Int,
        subtitleIndex: Int,
        expectedAudio: String,
        expectedSubtitle: String,
    ) {
        val tracks =
            when (backend) {
                PlayerBackend.EXO_PLAYER -> builder.buildForExoPlayer()
                PlayerBackend.MPV -> builder.buildForMpv()
                else -> error("Unsupported backend $backend")
            }
        val result =
            TrackSelectionUtils.createTrackSelections(
                trackSelectionParams = TrackSelectionParameters.Builder().build(),
                tracks = tracks.toTracks(),
                audioIndex = audioIndex,
                subtitleIndex = subtitleIndex,
                source = builder.buildMediaSourceInfo(),
            )
        val case = "$backend audio $audioIndex subtitle $subtitleIndex"
        Assert.assertTrue(case, result.bothSelected)
        Assert.assertEquals(case, expectedAudio, result.trackSelectionParameters.getAudioOverride()?.id)
        Assert.assertEquals(case, expectedSubtitle, result.trackSelectionParameters.getSubtitleOverride()?.id)
    }

    @Test
    fun `embedded tracks map to each backend's audio and subtitle IDs`() {
        val tracks = TrackExamples.builderVAASSS
        expectSelection(tracks, PlayerBackend.EXO_PLAYER, 1, 4, "2", "5")
        expectSelection(tracks, PlayerBackend.MPV, 1, 4, "1:1", "4:2")
    }

    @Test
    fun `an external subtitle before the video changes embedded and external IDs`() {
        val tracks = TrackExamples.builderEVAASSS
        expectSelection(tracks, PlayerBackend.EXO_PLAYER, 2, 4, "0:2", "0:4")
        expectSelection(tracks, PlayerBackend.EXO_PLAYER, 2, 0, "0:2", "1:e:0")
        expectSelection(tracks, PlayerBackend.MPV, 2, 4, "1:1", "3:1")
        expectSelection(tracks, PlayerBackend.MPV, 2, 0, "1:1", "6:e:4")
    }

    @Test
    fun `interleaved audio and subtitle tracks use the right per-type index`() {
        val tracks = TrackExamples.builderVASASS
        expectSelection(tracks, PlayerBackend.EXO_PLAYER, 1, 2, "2", "3")
        expectSelection(tracks, PlayerBackend.MPV, 1, 2, "1:1", "2:1")
        expectSelection(tracks, PlayerBackend.EXO_PLAYER, 3, 5, "4", "6")
        expectSelection(tracks, PlayerBackend.MPV, 3, 5, "3:2", "5:3")
    }

    @Test
    fun `Test external subtitles at end`() {
        val builder =
            TestTracks
                .Builder()
                .addVideo()
                .addAudio(2)
                .addSubtitle(2)
                .addExternalSubtitle(1)

        expectSelection(builder, PlayerBackend.EXO_PLAYER, 1, 5, "0:2", "1:e:5")
    }

    @Test
    fun `test AAVASS in issue 1005`() {
        // https://github.com/damontecres/Wholphin/issues/1005#issuecomment-4085440175
        val builder =
            TestTracks
                .Builder()
                .addAudio(2)
                .addVideo()
                .addAudio()
                .addSubtitle(42)
        expectSelection(builder, PlayerBackend.MPV, 1, 5, "1:2", "5:2")
    }

    @Test
    fun `unsupported audio is distinguished from a missing track`() {
        for (support in listOf(C.FORMAT_UNSUPPORTED_TYPE, C.FORMAT_EXCEEDS_CAPABILITIES)) {
            val builder =
                TestTracks
                    .Builder()
                    .addVideo()
                    .addAudio()
                    .addTrack(1, MediaStreamType.AUDIO, false, support)
            val tracks = builder.buildForExoPlayer().toTracks()
            val source = builder.buildMediaSourceInfo()
            for ((index, expected) in listOf(1 to TrackSelected.SELECTED, 2 to TrackSelected.UNSUPPORTED, 4 to TrackSelected.NOT_FOUND)) {
                val result =
                    TrackSelectionUtils.createTrackSelections(
                        trackSelectionParams = TrackSelectionParameters.Builder().build(),
                        tracks = tracks,
                        audioIndex = index,
                        subtitleIndex = null,
                        source = source,
                    )
                Assert.assertEquals("support $support audio $index", expected, result.audio)
                Assert.assertEquals(expected == TrackSelected.SELECTED, result.bothSelected)
            }
        }
    }

    @Test
    fun `test exo track IDs with slashes`() {
        val testTracks =
            TestTracks(
                listOf(
                    // .ts files (eg recorded TV) report IDs like this in ExoPlayer
                    TestTrack("3/49", 0, MediaStreamType.VIDEO, false),
                    TestTrack("3/52", 1, MediaStreamType.AUDIO, false),
                    TestTrack("", 2, MediaStreamType.DATA, false),
                    TestTrack("3/53", 3, MediaStreamType.AUDIO, false),
                ),
            )
        val mediaSource =
            TestTracks
                .Builder()
                .addVideo()
                .addAudio()
                .addTrack(1, MediaStreamType.DATA, false, C.FORMAT_HANDLED)
                .addAudio()
                .buildMediaSourceInfo()

        val trackSelectionParameters = TrackSelectionParameters.Builder().build()
        TrackSelectionUtils
            .createTrackSelections(
                trackSelectionParams = trackSelectionParameters,
                tracks = testTracks.toTracks(),
                audioIndex = 1,
                subtitleIndex = null,
                source = mediaSource,
            ).let { result ->
                Assert.assertEquals(TrackSelected.SELECTED, result.audio)
                Assert.assertTrue(result.bothSelected)
            }
        TrackSelectionUtils
            .createTrackSelections(
                trackSelectionParams = trackSelectionParameters,
                tracks = testTracks.toTracks(),
                audioIndex = 2,
                subtitleIndex = null,
                source = mediaSource,
            ).let { result ->
                Assert.assertEquals(TrackSelected.NOT_FOUND, result.audio)
                Assert.assertFalse(result.bothSelected)
            }
        TrackSelectionUtils
            .createTrackSelections(
                trackSelectionParams = trackSelectionParameters,
                tracks = testTracks.toTracks(),
                audioIndex = 3,
                subtitleIndex = null,
                source = mediaSource,
            ).let { result ->
                Assert.assertEquals(TrackSelected.SELECTED, result.audio)
                Assert.assertTrue(result.bothSelected)
            }
    }
}
