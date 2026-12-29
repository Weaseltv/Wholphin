package com.github.damontecres.wholphin.test

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod

/**
 * Represents a list of video, audio or, subtitle tracks in a file when direct playing
 *
 * @see Builder
 */
class TestTracks(
    val tracks: List<TestTrack> = emptyList(),
) {
    /**
     * Convert to media3 [Tracks]
     */
    fun toTracks(): Tracks {
        val groups =
            tracks
                .sortedBy { it.external }
                .map {
                    val mimeType =
                        when (it.type) {
                            MediaStreamType.VIDEO -> "video/sample"
                            MediaStreamType.AUDIO -> "audio/default"
                            MediaStreamType.SUBTITLE -> "text/sample"
                            MediaStreamType.DATA -> MimeTypes.APPLICATION_ID3
                            else -> throw UnsupportedOperationException("${it.type}")
                        }
                    val format =
                        Format
                            .Builder()
                            .setId(it.id)
                            .setSampleMimeType(mimeType)
                            .build()
                    Tracks.Group(
                        TrackGroup(format),
                        false,
                        intArrayOf(it.support),
                        booleanArrayOf(false),
                    )
                }

        return Tracks(groups)
    }

    /**
     * Builder for adding tracks
     */
    class Builder {
        private val tracks = mutableListOf<TestTrackBuilder>()

        fun addVideo(): Builder = addTrack(1, MediaStreamType.VIDEO, false, C.FORMAT_HANDLED)

        fun addAudio(count: Int = 1): Builder = addTrack(count, MediaStreamType.AUDIO, false, C.FORMAT_HANDLED)

        fun addSubtitle(count: Int = 1): Builder = addTrack(count, MediaStreamType.SUBTITLE, false, C.FORMAT_HANDLED)

        fun addExternalSubtitle(count: Int = 1): Builder = addTrack(count, MediaStreamType.SUBTITLE, true, C.FORMAT_HANDLED)

        fun addTrack(
            count: Int,
            type: MediaStreamType,
            external: Boolean,
            @C.FormatSupport support: Int,
        ): Builder {
            repeat(count) {
                tracks.add(TestTrackBuilder(type, external, support))
            }
            return this
        }

        fun buildForExoPlayer(): TestTracks {
            val hasExternal = tracks.any { it.external }
            var externalCount = 0
            val result =
                tracks.mapIndexed { index, track ->
                    val id =
                        when {
                            track.external -> {
                                externalCount++
                                "$externalCount:e:$index"
                            }

                            hasExternal -> {
                                "0:${index + 1 - externalCount}"
                            }

                            else -> {
                                (index + 1).toString()
                            }
                        }
                    TestTrack(id, index, track.type, track.external, track.support)
                }
            return TestTracks(result)
        }

        fun buildForMpv(): TestTracks {
            val embeddedCount = tracks.count { !it.external }
            val embeddedSubtitleCount =
                tracks.count { it.type == MediaStreamType.SUBTITLE && !it.external }
            val externalSubCount =
                tracks.count { it.type == MediaStreamType.SUBTITLE && it.external }
            val firstExternal =
                tracks.indexOfFirst { it.type == MediaStreamType.SUBTITLE && it.external }
            val externalSubtitleAreFirst = externalSubCount > 0 && firstExternal == 0
            var videoCount = 0
            var audioCount = 0
            var subtitleCount = 0
            val testTracks =
                tracks.mapIndexed { index, track ->
                    val id =
                        if (track.external) {
                            // MPV places external subtitles last
                            val idx = index + if (externalSubtitleAreFirst) embeddedCount else 0
                            subtitleCount++
                            val count =
                                subtitleCount + if (externalSubtitleAreFirst) embeddedSubtitleCount else 0
                            "$idx:e:$count"
                        } else {
                            val idx =
                                if (externalSubtitleAreFirst) index - externalSubCount else index
                            when (track.type) {
                                MediaStreamType.AUDIO -> {
                                    audioCount++
                                    "$idx:$audioCount"
                                }

                                MediaStreamType.VIDEO -> {
                                    videoCount++
                                    "$idx:$videoCount"
                                }

                                MediaStreamType.SUBTITLE -> {
                                    subtitleCount++
                                    val count =
                                        subtitleCount - (if (externalSubtitleAreFirst) externalSubCount else 0)
                                    "$idx:$count"
                                }

                                else -> {
                                    throw IllegalArgumentException("Unsupported type " + track.type)
                                }
                            }
                        }
                    TestTrack(id, index, track.type, track.external)
                }
            return TestTracks(testTracks)
        }

        fun buildMediaSourceInfo(): MediaSourceInfo {
            val streams =
                tracks
                    .mapIndexed { index, track ->
                        MediaStream(
                            index = index,
                            type = track.type,
                            isExternal = track.external,
                            deliveryMethod =
                                if (track.type == MediaStreamType.SUBTITLE && track.external) {
                                    SubtitleDeliveryMethod.EXTERNAL
                                } else {
                                    SubtitleDeliveryMethod.EMBED
                                },
                            codec = null,
                            language = null,
                            isInterlaced = false,
                            isDefault = false,
                            isForced = false,
                            isHearingImpaired = false,
                            isTextSubtitleStream = false,
                            supportsExternalStream = false,
                        )
                    }
            val source =
                MediaSourceInfo(
                    mediaStreams = streams,
                    protocol = MediaProtocol.HTTP,
                    type = MediaSourceType.DEFAULT,
                    isRemote = false,
                    readAtNativeFramerate = false,
                    ignoreDts = false,
                    ignoreIndex = false,
                    genPtsInput = false,
                    supportsTranscoding = true,
                    supportsDirectStream = true,
                    supportsDirectPlay = true,
                    isInfiniteStream = false,
                    requiresOpening = false,
                    requiresClosing = false,
                    requiresLooping = false,
                    supportsProbing = false,
                    transcodingSubProtocol = MediaStreamProtocol.HLS,
                    hasSegments = false,
                )
            return source
        }
    }
}

data class TestTrack(
    val id: String,
    val index: Int,
    val type: MediaStreamType,
    val external: Boolean,
    @param:C.FormatSupport val support: Int = C.FORMAT_HANDLED,
)

private class TestTrackBuilder(
    val type: MediaStreamType,
    val external: Boolean = false,
    @param:C.FormatSupport val support: Int = C.FORMAT_HANDLED,
)

/**
 * [TestTracks.Builder] examples for selection tests.
 *
 * They are named by the order of the tracks, V=video, A=audio, S=subtitle, E=external subtitle
 */
object TrackExamples {
    val builderVAASSS =
        TestTracks
            .Builder()
            .addVideo()
            .addAudio(2)
            .addSubtitle(3)

    val builderVASASS =
        TestTracks
            .Builder()
            .addVideo()
            .addAudio(1)
            .addSubtitle(1)
            .addAudio(1)
            .addSubtitle(2)

    val builderEVAASSS =
        TestTracks
            .Builder()
            .addExternalSubtitle()
            .addVideo()
            .addAudio(2)
            .addSubtitle(3)
}
