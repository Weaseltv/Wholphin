# WeaselPlex Android TV — Deep Technical Root-Cause Investigation: Severe HEVC Video Choppiness & `Playlist too large` Defect

**Date:** 2026-12-18  
**Branch / Commit Investigated:** `origin/weaselfin` (`0a220196`, tag `v1.2.60`) compared against `v1.2.55` (`fd26406d`)  
**Scope:** Research and root-cause analysis only (no application code modified, no APKs built, no production systems accessed or modified)

---

## 1. Executive Summary (Plain English)

Kayla M's severe movie choppiness — picture repeatedly freezing and jumping forward while dialogue stays smooth, affecting roughly half of movies on her Xiaomi MiTV-AFMU0 and also reproducing on the owner's onn. 4K box when playing *The Blind Side (2009)* — has an extraordinarily specific technical fingerprint in the Android diagnostic logs:

- In 15–15.7 seconds of 23.976 FPS playback (~360–376 video frames), Android's `VideoRenderQualityTracker` logged **132–140 backward jumps in video content time of exactly 41 ms, 83 ms, and 125 ms** (roughly 37% of all frames).
- At 23.976 FPS, one frame lasts **41.71 ms**. `41 ms`, `83 ms`, and `125 ms` are literally **1, 2, and 3 frame durations** (truncated to integer milliseconds in AOSP).
- In AOSP Android 14 source code (`VideoRenderQualityTracker.cpp:391-396`), that warning **cannot** be caused by an HDMI cable, a Samsung TV, Wi-Fi, or display VSync. It fires **only** when the presentation timestamps (`BufferInfo.presentationTimeUs`) emerging from the hardware decoder (`c2.amlogic.hevc.decoder`) move **backwards in media timeline order**.

**Primary Root-Cause Finding (CONFIRMED via read-only `ffprobe` on Unraid, 2026-12-18):**  
This exact signature — **1080p HEVC Main 10 (`10-bit`, `yuv420p10le`), ~2,000 kbps, 23.976 FPS, 6-channel AAC in an MP4 container (`hev1` / `hvc1.2.4.L120.90`)**, dropping ~30–37% of frames in ExoPlayer/Media3 with 1–3 frame backward timestamp jumps while **playing completely smoothly in VLC on the exact same device** — is **now 100% confirmed** on the actual source file (`/media/movies/The Blind Side (2009) {tmdb-22881}/The Blind Side (2009).mp4`), matching **`androidx/media#3347`**, **`androidx/media#3352`**, and **`damontecres/Wholphin#1327`**:

- Read-only `ffprobe` confirmed: `has_b_frames=2`, `r_frame_rate=24000/1001`, `bit_rate=1997272`, `creation_time=2020-05-02T07:18:11Z` (classic 2020-era RARBG x265 MP4), **no `ctts` box anywhere in `stbl`** (`stbl` contains only `stts` + `stss`), `ctts: 0` on all 184,928 samples, and **`PTS == DTS` on 100% of video packets** (`-100099/-100099`, `-50050/-50050`, `0/0`, `50050/50050`, `100099/100099`, ...).

1. **Broken/missing `ctts` (Composition Time to Sample) table in legacy x265 MP4 encodes (most famously RARBG-style 2,000 kbps 1080p HEVC Main 10 MP4s).** When raw HEVC bitstreams with B-frame reordering are muxed into MP4 without computing composition offsets (e.g., `ffmpeg -fflags +genpts -c:v copy`), every video packet has **`PTS == DTS`** (decode order instead of display order).
2. **Media3's `BoxParser` silently treats a missing `ctts` box as `offset = 0` (`PTS = DTS`).** ExoPlayer feeds those decode-order timestamps to Android's hardware `MediaCodec` (`c2.amlogic.hevc.decoder`).
3. **Strict Android Codec2 hardware decoders echo each input buffer's timestamp back on the decoded frame in display order.** Because I/P reference frames are decoded *before* the B-frames displayed ahead of them, they come out of the decoder *after* those B-frames carrying an **earlier** timestamp — jumping backwards by **41, 83, or 125 ms** (1–3 frames).
4. **Media3's `MediaCodecVideoRenderer` sees those backward timestamps as 41–125 ms late** (past its `-30 ms` drop threshold) and **discards ~30–37% of frames**, producing severe freeze-and-jump playback while audio continues uninterrupted.
5. **Why VLC works on the exact same file, box, and Samsung TV:** VLC's MP4 demuxer (`modules/demux/mp4/mp4.c`) refuses to fabricate `PTS = DTS` when `ctts` is absent; it marks `p_block->i_pts = VLC_TICK_INVALID`. VLC's Android `MediaCodec` wrapper (`modules/codec/omxil/mediacodec.c`) detects that and substitutes clean arrival-order timestamps from its `timestamp_fifo`, achieving **0 dropped frames** with **full hardware decoding** and **original-quality DirectPlay**.
6. **Why two different Android TV boxes (Xiaomi MiTV-AFMU0 and onn. 4K) both stuttered at Kayla's house:** Both boxes use **Amlogic SoCs with `c2.amlogic.hevc.decoder`**, and the owner has **not yet tested *The Blind Side* on his onn. 4K box at his own house**. If the onn. box also stutters on *The Blind Side* at the owner's house, the Samsung TV is not the primary cause at all. Conversely, if the onn. box plays *The Blind Side* smoothly at the owner's house and only stutters on Kayla's Samsung TV, then the primary hypothesis is falsified and the investigation immediately pivots to HDMI/EDID/refresh-rate/audio-clock interaction (Hypothesis #2/#3).
7. **Why we do NOT need to integrate libVLC or force server transcoding:** We can replicate VLC's exact arrival-order timestamp relabeling **inside WeaselPlex's existing ExoPlayer/Media3 pipeline** via a lightweight `MediaCodecAdapter` wrapper in `WholphinRenderersFactory` (~120–180 lines of Kotlin, 0 MB APK bloat, full DirectPlay, hardware decoding preserved, zero server transcoding). Optionally, lossless server-side remuxing (`mkvmerge`/`MP4Box`) permanently repairs affected MP4 containers without re-encoding.
8. **Separate defect (`Playlist too large` during forced transcoding):** Caused by a hardcoded `2 * 1024 * 1024` (2 MiB) uncompressed manifest cap in `PreloadSession.kt:743` combined with Jellyfin repeating its full query string on every 3-second HLS segment line (~2,580 segments × ~820–900 bytes ≈ 2.1–2.3 MiB for a 2h09m movie) and `PreloadSession.kt:524-528` failing to call `fallbackToNetwork(...)` for HLS errors. Fixing this takes ~20 lines and preserves preloading everywhere else.

---

## 2. Confirmed Facts vs. Unverified Assumptions

| Category | Item | Status | Basis / Source |
|---|---|---|---|
| **Media** | *The Blind Side (2009)* is 1920×1080, HEVC Main 10, 10-bit `yuv420p10le`, ~23.976 FPS, ~1,997 kbps, AAC 6ch, MP4 container, `hvc1.2.4.L120.90` | **Confirmed** | Verified source characteristics provided by owner |
| **Media** | *The Blind Side (2009)* MP4 has `has_b_frames=2`, **no `ctts` atom in `stbl`**, `ctts: 0` across all 184,928 frames, and **`PTS == DTS` on every video packet** (`creation_time=2020-05-02`, `codec_tag_string=hev1`, `time_base=1/1200000`) | **Confirmed** | Read-only `ffprobe` on Unraid (`/media/movies/The Blind Side (2009) {tmdb-22881}/The Blind Side (2009).mp4`) with owner approval |
| **Client** | WeaselPlex uses AndroidX Media3 `1.11.1`, `ass-media 0.5.1`, `wholphin-extensions 0.2.4` (`wholphin-mpv`, `decoder-ffmpeg`, `decoder-av1`) | **Confirmed** | `gradle/libs.versions.toml:28,42,47,58-60` |
| **Client** | Core playback pipeline (`PlayerFactory.kt`, `PlaybackViewModel.kt`, `PlayExternalViewModel.kt`, `RefreshRateService.kt`, `PlaybackFragment.kt`, `PreloadSession.kt`) is **identical** between `v1.2.55` and `v1.2.60` | **Confirmed** | `git diff --stat v1.2.55..origin/weaselfin` (only `PreloadManager.kt` startup cleanup and `PlaybackDebugView.kt` focus observer changed) |
| **Client** | Video tunneling is **disabled** by default in WeaselPlex (`experimentalPreferences.enabled = false`, `videoTunnelingEnabled = false`) | **Confirmed** | `AppPreferencesSerializer.kt:154-155`, `ExperimentalPreference.kt:94`, `PlayerFactory.kt:137-143,207` |
| **Client** | Audio offload is **enabled** by default (`AUDIO_OFFLOAD_MODE_ENABLED`), unless Experimental Settings → Disable Audio Offload is turned on | **Confirmed** | `PlayerFactory.kt:135-136,198-213` |
| **Client** | `AssRenderType.OVERLAY_OPEN_GL` (`AssSubtitleTextureView`) is attached to the view hierarchy on every ExoPlayer playback by default, even without ASS subtitles | **Confirmed** | `AppPreference.kt:425`, `PlayerFactory.kt:86-87,109-118`, `PlaybackFragment.kt:465-479` |
| **Client** | External player launch requests original file via `getVideoStreamUrl(..., static = true)` and reports `PlayMethod.DIRECT_PLAY` without bitrate caps or preloader | **Confirmed** | `PlayExternalViewModel.kt:193-199,255-265` |
| **Logs** | Xiaomi MiTV-AFMU0 (API 34) logged 202/200 early-frame warnings, 140/132 backward content-time jumps of 41/83/125 ms, 57/50 no-present-fence warnings, and zero rebuffer events over ~15s windows | **Confirmed** | Two matching `v1.2.55` support reports retrieved read-only |
| **Logs** | Xiaomi MiTV-AFMU0 dropped frames increased from 150 to 700 on DirectPlay HEVC (`c2.amlogic.hevc.decoder (HW)`) + `c2.android.aac.decoder` | **Confirmed** | Two debug overlay photos (rate uncomputed because timestamps unverified) |
| **Logs** | Refresh rate actually switched to 23.976 Hz during the refresh-rate test | **Unverified Assumption** | Startup logs were displaced by the 500-line `logcat -t 500` cap |
| **Hardware** | Both Xiaomi MiTV-AFMU0 (Amlogic S905X5M) and onn. 4K (`c2.amlogic.avc.decoder` seen in Test 1) are Amlogic-based Android TV boxes | **Confirmed** | Debug overlay & device model specs |
| **Hardware** | Exact Samsung TV model, exact onn. 4K hardware revision (2021 / 2023 / 4K Pro / 4K Plus), and onn. Android OS version | **Unverified** | Not yet recorded |
| **Environment** | The owner's onn. 4K box plays *The Blind Side (2009)* smoothly via WeaselPlex DirectPlay at the owner's house | **Unverified Assumption** | Only general normal operation at home was previously observed; the exact file/scene has **not** been confirmed on the onn. box at home |
| **Environment** | Whether the issue disappears on Kayla's second television | **Pending** | Customer test scheduled |
| **VLC** | VLC played *The Blind Side* smoothly on the onn. 4K + Samsung TV via WeaselPlex External Player (`static=true` DirectPlay) | **Confirmed (visual) / Unverified (decoder mode)** | Observed by owner; no matching FFmpeg transcode jobs on server; **unverified** whether VLC used MediaCodec HW decoding or FFmpeg SW decoding during that session |
| **MPV** | MPV with default settings (`hwdec=mediacodec,mediacodec-copy`, `vo=gpu`) remained choppy and added A/V sync issues on Xiaomi | **Confirmed** | Tested by customer; exact active decoder and `hwdec=no` (software) behavior **unverified** |
| **Preloader** | `Play with → Transcoding` threw `Source error / Caused by: Playlist too large` from `PreloadSession.kt:743`, and disabling preloading bypassed it | **Confirmed** | Verified in `PreloadSession.kt:743` and owner test; exact byte size of the response not logged |

---

## 3. Ranked Root-Cause Hypotheses

### Hypothesis 1 (Primary — Highest Probability: ~75–85%): Missing/Broken MP4 `ctts` Box (Decode-Order `PTS == DTS`) + Strict Codec2 Timestamp Echoing on Amlogic

**Mechanism:**
1. The source MP4 (*The Blind Side* and ~50% of movies in the library with similar provenance, e.g., RARBG-style 2,000 kbps x265 Main 10 MP4s) contains B-frame reordered HEVC (`sps_max_num_reorder_pics` = 2–3) **without a valid `ctts` box** (or with `PTS == DTS` on video samples).
2. Media3's `BoxParser.parseStbl()` (`androidx/media3/extractor/mp4/BoxParser.java`) sets `timestampOffset = 0` when `ctts` is absent, producing `PTS == DTS` in decode order for every video sample.
3. ExoPlayer queues those decode-order timestamps to `c2.amlogic.hevc.decoder`.
4. Android's Codec2 hardware HEVC decoder decodes frames, reorders them into display order internally, and **strictly honors the Android `MediaCodec.BufferInfo.presentationTimeUs` contract**: each output frame echoes the exact input timestamp it was queued with.
5. Consequently, I/P reference frames (decoded before B-frames, displayed after B-frames) emerge with timestamps **1, 2, or 3 frame periods behind** the immediately preceding displayed frame: **-41 ms, -83 ms, and -125 ms** at 23.976 FPS.
6. `MediaCodecVideoRenderer` computes `earlyUs = presentationTimeUs - positionUs`, sees those frames as 41–125 ms late (exceeding `-30 ms`), and **drops ~30–37% of frames continuously**.
7. `VideoRenderQualityTracker::onFrameReleased` (AOSP `MediaCodec.cpp:6056-6058` → `VideoRenderQualityTracker.cpp:391-396`) sees `contentTimeUs < mLastContentTimeUs` and logs **`Video playback jumped 41/83/125 ms backwards in content time`** 132–140 times in 15 seconds, resets its expected-frame queue, and triggers **`Rendered frame is earlier than the next expected frame`** (~200 times in 15s) and **`CCodecBufferChannel: no present fence for frame`** (~50–57 times in 15s) as superseded/dropped frames miss presentation.

**Supporting Evidence:**
- **Exact mathematical match to logs:** `1000 / 23.976 = 41.708 ms` → integer truncation yields `41 ms` (1 frame), `83 ms` (2 frames), `125 ms` (3 frames). No display, network, or audio defect produces exact integer multiples of source frame period jumping *backwards in content time*.
- **Exact frequency match:** 140/376 (37.2%) and 132/360 (36.7%) backward jumps match the ~30–42% non-monotonic output rate measured directly in `androidx/media#3347` / `PR #3352`.
- **Exact media profile match:** *The Blind Side* (`1080p`, `HEVC Main 10`, `10-bit`, `yuv420p10le`, `23.976 FPS`, `1,997 kbps`, `AAC 6ch`, `MP4`, `hvc1.2.4.L120.90`) matches the exact RARBG x265 MP4 profile reported in **`damontecres/Wholphin#1327`** and reproduced in **`androidx/media#3347`**.
- **Explains "50% of movies":** Only MP4 files muxed without `ctts` (a large share of legacy x265 1080p MP4 archives) are affected; MKVs and properly muxed MP4s play smoothly.
- **Explains why BOTH Xiaomi MiTV-AFMU0 and onn. 4K stuttered:** Both are Amlogic Android TV boxes using `c2.amlogic.hevc.decoder`, which strictly echoes input PTS on reordered output frames.
- **Explains why forced transcoding (Tests 1 & 2) fixed it immediately:** Jellyfin's FFmpeg transcode re-encodes to H.264 in HLS/TS with freshly generated valid monotonic PTS/DTS — zero dropped frames.
- **Explains why VLC played the exact original file smoothly on the exact same box and TV:** VLC's `mp4.c` marks missing-`ctts` video PTS as `VLC_TICK_INVALID`, causing `mediacodec.c` to relabel decoder output monotonically from `timestamp_fifo`.
- **Explains why MPV (`hwdec=mediacodec,mediacodec-copy`) ALSO stuttered and lost A/V sync:** FFmpeg's `mov.c` also emits `PTS == DTS` when `ctts` is absent, and `libavcodec/mediacodecdec_common.c:313-318` passes `info->presentationTimeUs` straight out as `frame->pts` without VLC's `timestamp_fifo` override, disrupting mpv's `video-sync=audio` loop.
- **Explains why phone/iPad played smoothly:** iOS/iPadOS players (AVFoundation / VLCKit / FFmpeg software decoding with `best_effort_timestamp`) either ignore implicit MP4 PTS or reconstruct display order timestamps.
- **Explains why YouTube played smoothly:** YouTube serves properly timestamped DASH/fMP4 (`trun` composition offsets) or VP9/AV1 streams.
- **Explains why changing HDMI cable, HDMI port, 4K→1080p, Motion Plus, stereo downmix, mobile hotspot, refresh rate switching, and disabling preloading ALL failed:** None of those alter the container's missing `ctts` box.

**Contradictory / Unresolved Evidence to Test:**
- **The "20+ other Xiaomi customers" observation:** If ~50% of movies are affected, why haven't other Xiaomi customers reported it? Possible explanations: (a) different Xiaomi box generations/firmware (e.g., Xiaomi Mi Box S 1st/2nd Gen Android 9/11/12 with OMX or older Amlogic decoders that output FIFO timestamps instead of echoing reordered PTS, vs 3rd Gen MiTV-AFMU0 on Android 14 with strict Codec2), (b) customers watching newer MKV/properly-muxed titles or tolerating/misattributing stutter to Wi-Fi, or (c) the issue truly requires a *second* factor.
- **The owner's onn. 4K box "worked at home":** Unverified whether *The Blind Side* (or any missing-`ctts` MP4) was ever played on the onn. box at home. **Testing *The Blind Side* on the onn. box at the owner's house + inspecting its `ctts` box with `ffprobe` will confirm or refute Hypothesis 1 in under 5 minutes.**

---

### Hypothesis 2 (Secondary — Moderate Probability: ~15–20%): Amlogic `c2.amlogic.hevc.decoder` Firmware/Codec2 Frame-Delivery or Reordering Bug on Android TV 14 (Independent of `ctts`)

**Mechanism:**  
Even if *The Blind Side* **does** have a valid `ctts` box, certain Codec2 HEVC hardware decoders on Android TV 14 (see `seanvandermolen`'s Nov 2026 comment on `androidx/media#3347` reproducing sustained frame drops on valid MKV remuxes on `c2.mtk.hevc.decoder`, plus Amlogic S905X5M / `MiTV-AFMU0` HEVC low-latency / reference-frame / buffer-accounting bugs) can emit frames out of order or with 30–130 ms delivery spikes under Media3's asynchronous `MediaCodec` pipeline.

**Supporting Evidence:**
- `PipelineWatcher: onInputBufferReleased: frameIndex not found; ignored` and `CCodecBufferChannel: no present fence for frame` appear in Kayla's logs, indicating Codec2 buffer/fence tracking anomalies in `c2.amlogic.hevc.decoder`.
- Both Xiaomi MiTV-AFMU0 and onn. 4K use Amlogic `c2.amlogic.hevc.decoder`, whereas transcoding switched both codec and decoder to `c2.amlogic.avc.decoder` (H.264), eliminating drops completely.
- VLC on Android uses NDK synchronous `AMediaCodec` polling (`mediacodec_ndk.c`), sets `FEATURE_AdaptivePlayback` unconditionally (`mediacodec.c:628`), uses a decoupled output-drain thread, or may fall back to software decoding (`avcodec`) for certain 10-bit HEVC streams depending on device flags.

**Contradictory Evidence:**
- Under Hypothesis 2 alone (with valid monotonic input PTS), `VideoRenderQualityTracker` would **only** log `Video playback jumped 41/83/125 ms backwards` if the Amlogic hardware decoder itself were emitting **decoded frames physically out of display order** (e.g., broken DPB reordering in `c2.amlogic.hevc.decoder`), which would look like visual back-and-forth jitter ("two steps forward, one step back"), not just freezes/jumps — AND in `androidx/media#3347`, what initially looked for weeks like a `c2.mtk.hevc.decoder` bug turned out on `ffprobe` inspection to be missing `ctts` in the MP4!
- Does not by itself explain why 20+ other Xiaomi customers haven't reported it unless they run older firmware/SoCs.

---

### Hypothesis 3 (Low-to-Moderate Probability: ~5–10%): Environmental Samsung TV HDMI / EDID / Audio-Clock / Refresh-Rate Interaction

**Mechanism:**  
If — and only if — *The Blind Side* plays **smoothly** on the owner's onn. 4K box at the owner's house AND **stutters** on the exact same onn. 4K box on Kayla's Samsung TV (and plays smoothly on Kayla's second TV), then the trigger must be negotiated over HDMI by Kayla's Samsung TV. Plausible HDMI-driven mechanisms:
1. **HDMI EDID Display Mode / `Surface.setFrameRate` / VSync mismatch:** Media3 `1.11.1`'s `VideoFrameReleaseHelper` calls `Surface.setFrameRate(23.976f, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)` by default, interacting with Android TV 14's "Match content frame rate" and Samsung TV EDID modes (`23.976` vs `24.000` vs `59.940` Hz or QMS). Also, `RefreshRateService.kt:212-218` uses exact integer modulus (`refreshRateRounded % streamRate == 0`), which rejects slightly rounded TV rates like `23.98 Hz` (`23980`) for `23.976` (`23976`) while matching `59.940 Hz` (`23976 * 2.5 = 59940`).
2. **HDMI Audio Sink Clock / `AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED` (`PlayerFactory.kt:198-213`):** WeaselPlex enables Android audio offload by default. Combined with a Samsung TV's HDMI EDID audio capabilities (built-in 2ch speakers receiving decoded 6ch AAC PCM via `AudioTrack`), a buggy HAL audio clock / `AudioTimestamp` position jump can make ExoPlayer's `DefaultMediaClock` jump forward, causing `MediaCodecVideoRenderer` to drop video frames to catch up.
3. **10-bit SDR / Color-Space HDMI Negotiation:** *The Blind Side* is 10-bit (`yuv420p10le`, HEVC Main 10) SDR. Certain Samsung TVs negotiate 8-bit vs 10-bit / HDR / Deep Color (`Input Signal Plus`) differently over HDMI, potentially putting Amlogic's display/HWC pipeline into a fallback composition path where SurfaceFlinger drops present fences (`CCodecBufferChannel: no present fence for frame`).

**Supporting Evidence:**
- Two separate streaming boxes (Xiaomi and onn. 4K) both stuttered on Kayla's Samsung TV, while the onn. 4K worked normally at the owner's home (though on unverified files).
- `CCodecBufferChannel: no present fence for frame` (50–57 times in 15s) directly reflects SurfaceFlinger / HWC not returning valid display present fences within 100 ms of desired render time (`CCodecBufferChannel.cpp:1073,1096-1098`).
- Refresh-rate switching, HDMI port swap, HDMI cable swap, 4K→1080p, Motion Plus off, and downmix-to-stereo all failed to clear the stutter on that TV.

**Strong Contradictory Evidence:**
- **Cannot explain `VideoRenderQualityTracker: Video playback content time jumped 41/83/125 ms backwards`!** In AOSP `MediaCodec.cpp:6055-6059` and `VideoRenderQualityTracker.cpp:391-396`, `contentTimeUs` comes strictly from the video buffer's `timeUs` metadata (`presentationTimeUs`), **not** from `AudioTrack`, **not** from `SurfaceFlinger`, and **not** from HDMI VSync. Neither a Samsung TV nor an HDMI audio clock can make video `contentTimeUs` jump backwards by exact 1×, 2×, 3× multiples of 41.7 ms!
- Changing 4K → 1080p, disabling Motion Plus, swapping HDMI cables/ports, and forcing stereo downmix made no difference.
- VLC played the exact same movie smoothly on the **exact same Samsung TV and HDMI port**.

---

### Hypothesis 4 (Low Probability: <5%): `AssSubtitleTextureView` (`OVERLAY_OPEN_GL`) Compositor Overhead or `PreloadManager` Interference

- **PreloadManager:** Already **disproven** as the cause of choppiness — disabling preloading in Settings left DirectPlay equally choppy, and both logs showed 527–789s buffered ahead with zero rebuffers.
- **`AssSubtitleTextureView` (`PlaybackFragment.kt:465-479`):** Worth noting as a minor efficiency defect — because `AppPreference.AssSubtitleMode` defaults to `ASS_LIBASS`, WeaselPlex adds a full-screen `AssSubtitleTextureView` (`TextureView`) over the video `SurfaceView` on **every** ExoPlayer playback, even when no ASS subtitle track exists. On low-end TV GPUs this adds an unnecessary SurfaceFlinger layer, though it does not render continuously when no ASS track is active and **cannot** cause backward `contentTimeUs` jumps.
- **Video Tunneling (`Stremio/stremio-bugs#2401`):** **Ruled out as the trigger.** We confirmed `videoTunnelingEnabled` defaults to `false` and `experimentalPreferences.enabled` defaults to `false` (`AppPreferencesSerializer.kt:154-155`, `PlayerFactory.kt:137-143`).

---

## 4. Upstream Bugs, AOSP Internals & External Research

### 4.1 Exact Meaning of the Android 14 Diagnostic Log Messages (AOSP Source Audit)

All four log messages from Kayla's Xiaomi MiTV-AFMU0 (`API 34`) were audited directly in **AOSP `android14-release`**:

1. **`VideoRenderQualityTracker: Video playback content time jumped 41 / 83 / 125 ms backwards`**  
   - **Source:** [`frameworks/av/media/libstagefright/VideoRenderQualityTracker.cpp` (lines 385–397)](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/libstagefright/VideoRenderQualityTracker.cpp#385)  
   - **Called from:** [`frameworks/av/media/libstagefright/MediaCodec.cpp` (lines 6054–6059)](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/libstagefright/MediaCodec.cpp#6054) on every `releaseOutputBuffer` rendered to a display surface, passing `mediaTimeUs` (`buffer->meta()->findInt64("timeUs")`), and also on `onFrameSkipped` (`MediaCodec.cpp:6092`).  
   - **What it measures:** Strictly checks `if (contentTimeUs < mLastContentTimeUs)` and logs `int((mLastContentTimeUs - contentTimeUs) / 1000)` ms backwards, then calls `resetForDiscontinuity()` which **clears `mNextExpectedRenderedFrameQueue`**.  
   - **Can it occur during healthy playback?** Only once during a legitimate backward seek or playlist item transition. **Never** 132–140 times in 15 seconds of continuous forward playback. That repetition is **direct proof** that MediaCodec output buffers are carrying non-monotonic (backward-jumping) `presentationTimeUs` values by 1, 2, and 3 frame intervals.

2. **`VideoRenderQualityTracker: Rendered frame is earlier than the next expected frame`**  
   - **Source:** [`VideoRenderQualityTracker.cpp` (lines 285–298)](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/libstagefright/VideoRenderQualityTracker.cpp#285)  
   - **What it measures:** When `CCodecBufferChannel::processRenderedFrames` reports a frame actually presented by SurfaceFlinger (`onFrameRendered(mediaTimeUs, renderTimeNs)`), the tracker pops `mNextExpectedRenderedFrameQueue`. If `contentTimeUs < nextExpectedFrame.contentTimeUs`, it logs this `ALOGW`.  
   - **Why it spams alongside the backward jumps:** Every backward jump calls `resetForDiscontinuity()`, wiping `mNextExpectedRenderedFrameQueue` while previously released frames are still in flight to SurfaceFlinger (~100 ms poll window). When those frames finish presenting, or when out-of-order PTS frames arrive, `contentTimeUs < nextExpectedFrame.contentTimeUs` fires continuously (~200 times in 15s).

3. **`CCodecBufferChannel: no present fence for frame X`**  
   - **Source:** [`frameworks/av/media/codec2/sfplugin/CCodecBufferChannel.cpp` (lines 1056–1100)](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/codec2/sfplugin/CCodecBufferChannel.cpp#1056)  
   - **What it measures:** 100 ms after a frame's `desiredRenderTimeNs`, `CCodecBufferChannel` checks the `FrameEventHistoryDelta` from SurfaceFlinger. If `mHasPresentFenceTimes` is true and `frame.presentFence == nullptr`, it logs `ALOGW("no present fence for frame %d")` and treats the frame as dropped (never calling `onOutputFramesRendered`).  
   - **Can it occur during healthy playback?** Occasionally on seek/startup or on devices whose HWC omits fences for certain frames; however, **50–57 occurrences in 15 seconds (~3.5/sec)** occurs when frames released with stale/out-of-order timestamps are superseded in SurfaceFlinger's BufferQueue before being latched to a VSync (or when HWC drops buffers under malformed render timestamps).

4. **`PipelineWatcher: onInputBufferReleased: frameIndex not found; ignored`**  
   - **Source:** [`frameworks/av/media/codec2/sfplugin/PipelineWatcher.cpp` (lines 65–74)](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android14-release/media/codec2/sfplugin/PipelineWatcher.cpp#65)  
   - **What it measures:** `ALOGD` (debug-level) when Codec2's HAL signals an input buffer release whose `frameIndex` was already removed from `mFramesInPipeline` (e.g., already completed via `onWorkDone` or cleared on flush).  
   - **Can it occur during healthy playback?** **Yes — very commonly on Amlogic/MediaTek Codec2 HALs** when the vendor HAL sends duplicate/late input-release notifications. It is **not** causal by itself.

### 4.2 Relevant Upstream Issues, PRs & Commits

| Source | Link | Relevance & Confirmed Outcome |
|---|---|---|
| **AndroidX Media3 `#3347`** | [androidx/media#3347](https://github.com/androidx/media/issues/3347) | **Direct match.** HEVC Main 10 MP4 (`hvc1`, 24fps, AAC 5.1) dropped ~30% of frames (31–131 ms late) on Google TV Streamer 4K (Android 14, `c2.mtk.hevc.decoder`) in Media3 demo, Plex, Jellyfin, and Plezy while **VLC played with 0 drops**. Disproved sync vs async adapter, drop-threshold loosening (-500 ms still stuttered!), and `FEATURE_AdaptivePlayback`. Root-caused to missing MP4 `ctts` box (`PTS == DTS`). *Note:* Google maintainer (`microkatz`) declined to merge the Media3 workaround (Oct 2026), advising users to remux files. Also note a Nov 2026 comment (`seanvandermolen`) reporting a separate MKV UHD remux frame-drop case on MT8696. |
| **AndroidX Media3 `PR #3352`** | [androidx/media#3352](https://github.com/androidx/media/pull/3352) | **Proven Media3 fix.** Author instrumented both Media3 and VLC on-device, proved why VLC works (`mp4.c` → `VLC_TICK_INVALID` → `mediacodec.c` `timestamp_fifo`), and implemented arrival-order PTS relabeling with `maxNumReorderSamples` RASL pruning, `BUFFER_FLAG_DECODE_ONLY` exclusion, and tunneling exclusion. Reduced dropped frames from **~30% → 0** across full movies and seeks with zero A/V drift. |
| **Wholphin `#1327`** | [damontecres/Wholphin#1327](https://github.com/damontecres/Wholphin/issues/1327) | **Direct match to library format.** 1080p HEVC Main 10 SDR MP4, `23.976025 fps`, `2000 kbps`, `yuv420p10le`, `AAC 5.1 224 kbps` (RARBG x265 MP4) lagged severely in Wholphin; played fine on NVIDIA Shield (`damontecres`) and fixed by remuxing MP4 → MKV with MKVToolNix. |
| **Stremio `#2401`** | [Stremio/stremio-bugs#2401](https://github.com/Stremio/stremio-bugs/issues/2401) | **Partially related symptom, different trigger.** Severe stutter on CCwGTV Android TV 14 with identical `VideoRenderQualityTracker` backward-jump logs, triggered specifically when **tunneled playback** was enabled. **Not directly applicable** to WeaselPlex because tunneling is disabled by default (`AppPreferencesSerializer.kt:155`). Shows that *any* non-monotonic `contentTimeUs` entering `VideoRenderQualityTracker` produces this exact log pair. |
| **AndroidX Media3 `#2972`** | [androidx/media#2972](https://github.com/androidx/media/issues/2972) | Video freezes while audio continues on Google TV Streamer (Media3 1.9/1.10) with `VideoRenderQualityTracker` backward-jump warnings, while libVLC plays smoothly. |
| **Wholphin `#2174`** | [damontecres/Wholphin#2174](https://github.com/damontecres/Wholphin/issues/2174) | Upstream MPV skips/stutters on Android TV (`wholphin-mpv`), matching external `mpv` Android behavior. |
| **Jellyfin Android TV `#6063`** | [jellyfin/jellyfin-androidtv#6063](https://github.com/jellyfin/jellyfin-androidtv/issues/6063) | Audio offload quirks on Android TV devices when `AUDIO_OFFLOAD_MODE_ENABLED` is active. |
| **VLC `mp4.c` & `mediacodec.c`** | [vlc/3.0.x/mp4.c](https://github.com/videolan/vlc/blob/3.0.x/modules/demux/mp4/mp4.c#L1391), [vlc/master/mediacodec.c](https://github.com/videolan/vlc/blob/master/modules/codec/omxil/mediacodec.c#L817) | Primary source showing VLC refuses `PTS = DTS` for video tracks without `ctts` (`VLC_TICK_INVALID`) and replaces MediaCodec echoed timestamps via `timestamp_FifoGet` (`mediacodec.c:817-826,2280-2281`). |
| **FFmpeg `mediacodecdec_common.c`** | [FFmpeg/mediacodecdec_common.c](https://github.com/FFmpeg/FFmpeg/blob/master/libavcodec/mediacodecdec_common.c#L312) | Shows FFmpeg/mpv's MediaCodec decoder sets `frame->pts = info->presentationTimeUs` directly from MediaCodec without VLC's `timestamp_fifo` override. |
| **Kodi `DVDVideoCodecAndroidMediaCodec.cpp`** | [xbmc/DVDVideoCodecAndroidMediaCodec.cpp](https://github.com/xbmc/xbmc/blob/master/xbmc/cores/VideoPlayer/DVDCodecs/Video/DVDVideoCodecAndroidMediaCodec.cpp#L382) | Shows Kodi tracks `m_hints.ptsinvalid` / `m_useDTSforPTS` separately for Android MediaCodec when container PTS is invalid. |
| **Jellyfin `DynamicHlsController.cs`** | [jellyfin/DynamicHlsController.cs](https://github.com/jellyfin/jellyfin/blob/master/Jellyfin.Api/Controllers/DynamicHlsController.cs#L1404) | Confirms `CreateMainPlaylist` repeats `Request.QueryString.ToString()` on every HLS segment line (explaining >2 MiB manifests on 2h+ transcoded movies). |

---

## 5. Code-Level Audit of Our Repository (`origin/weaselfin` @ `0a220196`)

### 5.1 Version Comparison (`v1.2.55` vs `v1.2.60`)
`git diff --stat v1.2.55..origin/weaselfin` confirms **zero behavioral changes** to ExoPlayer construction, `WholphinRenderersFactory`, `PlaybackViewModel`, `PlayExternalViewModel`, `RefreshRateService`, `VideoSurfaceLayout`, `DeviceProfileUtils`, or `PreloadSession` between `v1.2.55` and `v1.2.60`. Only two playback-adjacent files changed:
- `PreloadManager.kt:75-101,283-284`: moved app-start leftover directory cleanup off the startup path into an async `cleanup` Job that `prepare()` joins.
- `PlaybackDebugView.kt:111`: switched focus listener to `observeGlobalFocusWhileAttached`.

Therefore, `v1.2.55` and `v1.2.60` have **identical video decoding, timestamp handling, surface rendering, and refresh-rate behavior**.

### 5.2 Complete Playback Pipeline Trace (HEVC MP4 DirectPlay)

1. **Player Selection & Construction — `app/src/main/java/com/github/damontecres/wholphin/services/PlayerFactory.kt`:**
   - **ExoPlayer (`PlayerFactory.kt:82-164`):**
     - `DataSource.Factory`: `preloadManager.dataSources()` (`PlayerFactory.kt:101`) wrapping `DefaultDataSource.Factory(context)` (`PreloadManager.kt:148-151`).
     - `ExtractorsFactory`: `DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true).setConstantBitrateSeekingAlwaysEnabled(true)` (`PlayerFactory.kt:189-192`), wrapped with `ass-media` MKV support when `assPlaybackMode == ASS_LIBASS` (`PlayerFactory.kt:121-126`) and `preloadManager.extractors(...)` (`PreloadManager.kt:153-201`). **Uses stock Media3 `1.11.1` `Mp4Extractor` / `BoxParser`** (verified via `javap` on cached `media3-extractor-1.11.1.aar` — does **not** include `PR #3352`).
     - `WholphinRenderersFactory` (`PlayerFactory.kt:238-306`): subclasses `DefaultRenderersFactory`. Builds `MediaCodecVideoRenderer` (`PlayerFactory.kt:253-271`) with:
       - `setCodecAdapterFactory(codecAdapterFactory)` (stock `DefaultMediaCodecAdapterFactory` — async queueing enabled on API 31+)
       - `setEnableDecoderFallback(true)` (`PlayerFactory.kt:105,259`)
       - `experimentalSetParseAv1SampleDependencies(false)` (`PlayerFactory.kt:263`)
       - `experimentalSetLateThresholdToDropDecoderInputUs(C.TIME_UNSET)` (`PlayerFactory.kt:264`)
       - On API ≥ 34 (`Build.VERSION.SDK_INT >= 34`): `experimentalSetEnableMediaCodecBufferDecodeOnlyFlag(false)` (`PlayerFactory.kt:265-270`) — disables `BUFFER_FLAG_DECODE_ONLY` on Android 14+.
       - Does **not** override `shouldDropOutputBuffer`, `VideoFrameReleaseControl`, `changeFrameRateStrategy`, or `MediaCodecAdapter`.
     - **Subtitles (`PlayerFactory.kt:86-87,108-128`):** `AppPreference.AssSubtitleMode.defaultValue` is `ASS_LIBASS` (`AppPreference.kt:425`). On API > 28, this creates `AssHandler(AssRenderType.OVERLAY_OPEN_GL)` and appends `AssRenderer` (`NoSampleRenderer`) via `AssRenderersFactory`. Verified via bytecode inspection of `ass-media-0.5.1.aar`: `OVERLAY_OPEN_GL` does **not** attach Media3 `VideoEffects` to the video renderer; it adds an `AssSubtitleTextureView` (`TextureView`) inside `SubtitleView` (`PlaybackFragment.kt:465-479`).
     - **Track Selector (`PlayerFactory.kt:135-143,194-215`):**
       - `tunneling`: `appPreferences.experimentalPreferences.get { videoTunnelingEnabled }` → `null` by default (`ExperimentalPreference.kt:94`, `AppPreferencesSerializer.kt:154-155`) → **`tunnelingEnabled = false`**.
       - `disableAudioOffload`: `appPreferences.experimentalPreferences.get { disableAudioOffload } ?: false` → `false` by default → **`AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED`**. Note: for AAC 6ch decoded via `c2.android.aac.decoder`, Media3 decodes to PCM rather than offloading compressed AAC, so offload is inactive on this stream unless the HAL advertises direct AAC offload (which would bypass `c2.android.aac.decoder`).
     - **LoadControl (`PlayerFactory.kt:179-187`):** Media3 defaults (50s min/max buffer, 1s playback start), 10s rebuffer resume.
   - **MPV (`PlayerFactory.kt:74-80`, bytecode audit of `wholphin-mpv-0.2.4.aar`):**
     - `AppPreference.MpvHardwareDecoding.defaultValue = true` (`AppPreference.kt:955`), `MpvGpuNext.defaultValue = false` (`AppPreference.kt:966`).
     - `MpvPlayer` calls `MPVLib.setOptionString` with:
       - `hwdec = "mediacodec,mediacodec-copy"`
       - `vo = "gpu"` (or `"gpu-next"` if enabled)
       - `gpu-context = "android"`, `opengl-es = "yes"`
       - `hwdec-codecs = "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1"`
     - **Crucial finding:** Default MPV uses the **exact same `c2.amlogic.hevc.decoder` via `mediacodec`**, routed through FFmpeg's `mov.c` demuxer and `mediacodecdec_common.c`, which (unlike VLC) passes MediaCodec's echoed `presentationTimeUs` straight through as `frame->pts`.
   - **External Player (`PlayExternalViewModel.kt:193-265`, `PlayExternalFragment.kt:83-95`):**
     - Calls `api.videosApi.getVideoStreamUrl(itemId = item.id, mediaSourceId = mediaSource.id, static = true)` (`PlayExternalViewModel.kt:194-199`).
     - Fires `Intent(Intent.ACTION_VIEW)` with `setDataAndTypeAndNormalize(uri, "video/*")` (`PlayExternalViewModel.kt:213-215`).
     - Reports `PlayMethod.DIRECT_PLAY` via `api.playStateApi.reportPlaybackStart(...)` (`PlayExternalViewModel.kt:255-265`).
     - **Does not** consult `DeviceProfileService`, `maxBitrate`, `PreloadManager`, `RefreshRateService`, or `PlayerFactory`.

2. **Surface Creation & Lifecycle (`PlaybackFragment.kt:293,380-384,465-491,538`; `VideoSurfaceLayout.kt:76-229`):**
   - Uses a standard **`SurfaceView`** (`VideoSurfaceLayout.kt:79`), attached via `player.setVideoSurfaceView(surfaceView)` (`VideoSurfaceLayout.kt:142`) for both ExoPlayer and MPV.
   - Covered by a black `cover` FrameLayout until `EVENT_RENDERED_FIRST_FRAME` (`VideoSurfaceLayout.kt:118-120`).
   - `AssSubtitleView` (`AssSubtitleTextureView`, a `TextureView`) sits inside `subtitleView` on top of `SurfaceView` whenever `assPlaybackMode == ASS_LIBASS`.

3. **Refresh Rate Switching (`RefreshRateService.kt:37-220`; `MainActivity.kt:635-650`; `PlaybackViewModel.kt:881-891`):**
   - Runs **before** `player.setMediaItem` / `player.prepare()`.
   - **Subtle defect found in `RefreshRateService.kt:161,212-218`:**
     ```kotlin
     val streamRate = targetFrameRate.times(1000).roundToInt()
     fun frameRateMatches(refreshRateRounded: Int, streamRate: Int): Boolean =
         refreshRateRounded % streamRate == 0 ||
             refreshRateRounded == (streamRate * 2.5).roundToInt()
     ```
     Because `frameRateMatches` checks **exact integer equality** to the thousandth of a Hz (`23976`), if a TV/box reports `23.976024` as `23.980` (`23980`) or `23.970` (`23970`), `23980 % 23976 != 0` **eliminates the 23.98 Hz mode**, while `59.940 Hz` (`59940 == (23976 * 2.5).roundToInt()`) **matches**, causing `changeRefreshRate` to stay on `59.940 Hz` silently!
   - Furthermore, `MainActivity.changeDisplayMode(modeId)` (`MainActivity.kt:635-650`) sets `window.attributes.preferredDisplayModeId = modeId`, which Android TV 12–14 can ignore if the system's **Match content frame rate** setting is "Never" or "Seamless only" (resulting in a 5-second timeout toast at `RefreshRateService.kt:92-93`, which was lost to the 500-line logcat cap).

4. **Device Profile (`DeviceProfileService.kt`, `DeviceProfileUtils.kt`, `MediaCodecCapabilitiesTest.kt`, `KnownDefects.kt`):**
   - Advertises HEVC Main and Main 10 DirectPlay for MP4/MKV/etc. (`DeviceProfileUtils.kt:202-234,345-392`) based on `MediaCodecList(REGULAR_CODECS)`.
   - `KnownDefects.kt` currently only contains Amazon Fire TV workarounds (`AFTKRT`, `AFTKA`, `AFTKM`, `AFTMM`). No Xiaomi or onn./Amlogic entries exist.

5. **Support Diagnostics (`ServerReportService.kt:89-109`, `DebugViewModel.kt:188-230,362-389`):**
   - `sendAppLogs()` dumps only `logcat -d -t 500` (`DebugViewModel.kt:190-199`) with a minimal 8-line header (`serverVersion`, `clientInfo`, `flavor`, `deviceInfo`, `manufacturer`, `model`, `apiLevel`).
   - `THIRD_PARTY_TAGS` (`DebugViewModel.kt:362-389`) silences `CCodecBuffers:E` and `MediaCodec:W`, but does **not** silence `VideoRenderQualityTracker` or `CCodecBufferChannel` or `PipelineWatcher`. Thus ~400 spam lines in 15 seconds completely wipe out startup, codec selection, `RefreshRateService`, `MediaSource` info, and `AudioTrack` initialization from the 500-line buffer!

6. **Custom Preloader (`PreloadManager.kt`, `PreloadSession.kt`):**
   - `PreloadManager.kt:309`: `val hls = stream?.encodedPath?.endsWith(".m3u8", true) == true || source.container.equals("hls", true)`
   - `PreloadSession.kt:743`: `if (received > 2 * 1024 * 1024) throw IOException("Playlist too large")`
   - `PreloadSession.kt:524-534`: Direct-play chunk `IOException` triggers `fallbackToNetwork("preload-failed")`, **but HLS `IOException` does not** — it records `failures[task] = ex` and rethrows to ExoPlayer with retries disabled (`PreloadManager.kt:142,145`).

---

## 6. Why VLC Succeeds Where ExoPlayer and MPV Fail (and Objective libVLC Evaluation)

### 6.1 Side-by-Side Architecture Comparison

| Mechanism | ExoPlayer / Media3 `1.11.1` (WeaselPlex) | MPV (`wholphin-mpv 0.2.4`) | VLC for Android (`libVLC 3.x`) |
|---|---|---|---|
| **MP4 Demuxer when `ctts` is missing** | `BoxParser.java` sets `timestampOffset = 0` → **`PTS = DTS`** (decode order) | FFmpeg `mov.c` sets **`PTS = DTS`** (decode order) | `mp4.c:1391-1396` refuses to guess: sets **`p_block->i_pts = VLC_TICK_INVALID`** for video tracks |
| **HEVC Main 10 HW Decoding** | `MediaCodec` (`c2.amlogic.hevc.decoder`) via Async Adapter (`SurfaceView`) | FFmpeg `mediacodec` (`hwdec=mediacodec,mediacodec-copy`) → `SurfaceTexture` → OpenGL ES (`vo=gpu`) | NDK synchronous `AMediaCodec` (`mediacodec_ndk.c`) → `Surface` (`VLC_CODEC_ANDROID_OPAQUE`, `b_adaptive = true`), with automatic `VLCDEC_RELOAD` fallback to `avcodec` SW decoding if MediaCodec fails |
| **MediaCodec Output PTS Handling** | Trusts echoed `BufferInfo.presentationTimeUs` verbatim → **non-monotonic (-41/-83/-125 ms) on missing-`ctts` MP4** | `mediacodecdec_common.c:313` sets `frame->pts = info->presentationTimeUs` verbatim → **non-monotonic PTS** | `mediacodec.c:817-826,2280-2281`: when input `i_pts == VLC_TICK_INVALID`, pushes `i_dts` into **`timestamp_fifo`** and overwrites output picture `date` in **arrival order** → **strictly monotonic PTS** |
| **Late Frame Dropping & A/V Sync** | `MediaCodecVideoRenderer.shouldDropOutputBuffer` drops frames with `earlyUs < -30 ms` → drops ~30–37% of frames | `video-sync=audio` fights disordered `frame->pts` + `vo=gpu` SurfaceTexture overhead → choppy + **A/V desync** | `video_output.c` drop threshold is actually stricter (~1 frame period, ~42 ms), yet logs **0 drops** because `timestamp_fifo` prevents false lateness (`androidx/media#3347`) |
| **Surface Presentation** | Direct `SurfaceView` via `releaseOutputBuffer(idx, renderTimeNs)` + `VideoFrameReleaseHelper` (`Surface.setFrameRate`) | `SurfaceView` rendered via EGL/OpenGL ES (`vo=gpu`) sampling `SurfaceTexture` | Direct `SurfaceView` (`AWindow_Video`), `releaseOutputBufferAtTime` |
| **Network Buffering / Demuxing** | `PreloadSession` / `DefaultDataSource` + `DefaultExtractorsFactory` | `libmpv` FFmpeg HTTP demuxer | `libVLC` HTTP stream cache (default ~1.5s–3s network-caching) |

**Key Takeaway:** As proven via on-device instrumentation of VLC itself in [`androidx/media#3347`](https://github.com/androidx/media/issues/3347) and [`PR #3352`](https://github.com/androidx/media/pull/3352), **VLC receives the exact same disordered timestamps from the hardware decoder as ExoPlayer**. VLC succeeds *not* because it drops fewer frames or uses software decoding (though SW fallback is an unverified possibility on the onn. box until checked in VLC's playback stats), but because **its MP4 demuxer + MediaCodec `timestamp_fifo` refuses to trust decode-order timestamps as display-order PTS**.

### 6.2 Objective Evaluation: Integrating `libVLC` vs. Fixing Media3 vs. Improving MPV

| Evaluation Dimension | Fix Inside Media3 (`WholphinRenderersFactory` / `MediaCodecAdapter`) | Improve Built-in MPV Configuration | Integrate `libVLC` (`org.videolan.android:libvlc-all`) as Internal Backend |
|---|---|---|---|
| **Fixes missing-`ctts` MP4s** | **Yes** — exact same arrival-order PTS relabeling as VLC & `PR #3352`, 0 drops | **Partial / Fragile** — `correct-pts=no` or `hwdec=no` can work around it, but `hwdec=no` strains low-end TV CPUs on 10-bit 1080p HEVC and `correct-pts=no` risks drift on VFR/seeks | **Yes** — native `mp4.c` + `mediacodec.c` `timestamp_fifo` |
| **Fixes non-`ctts` Amlogic HW decoder bugs (if H2)** | **No** (unless paired with SW HEVC fallback or decoder config tweak) | **Yes** (with `hwdec=no` SW decode on 1080p HEVC if CPU suffices) | **Partially** (if VLC's `avcodec` fallback or sync NDK path avoids it) |
| **APK Size Impact** | **~0 KB** | **0 KB** (already bundled in `wholphin-mpv`) | **+20–35 MB per ABI** (adds a second full FFmpeg + VLC native stack alongside `libffmpegJNI.so` + `libmpv.so` + `libdav1d`) |
| **Licensing** | **Apache 2.0** (compatible with WeaselPlex GPLv2) | **GPLv2+/LGPL** (already integrated) | **LGPLv2.1+** (compatible with WeaselPlex's GPLv2 `LICENSE`, requires attribution/compliance) |
| **UI, Subtitles, Skip Intro, Next Up, Remote Control, Resume, Preload** | **100% preserved** — native `PreloadManager`, `TrackActivityPlaybackListener`, `AssSubtitleView`, `PlaybackDebugView`, audio passthrough, Dolby Vision/HDR | **Preserved** (already implements Media3 `Player`), except **loses `PreloadManager`** and audio passthrough (MPV decodes to PCM) | **High engineering & maintenance cost** — must write & maintain a full `LibVlcPlayer : Player` adapter (tracks, cues, seeking, buffering, error mapping, lifecycle, SurfaceView sizing, subtitle styling), **loses `PreloadManager`**, duplicates native bugs across 3 backends |
| **Maintenance Burden** | **Very Low** (~150 lines, clean unit tests, easy to retire if Google ever merges a Media3 fix) | **Low–Medium** (upstream `wholphin-mpv` dependency) | **Very High** (third player backend + native ABI maintenance + playback UI parity bugs) |

**Verdict:** Integrating `libVLC` as an internal player is **NOT recommended** as a primary solution. We can replicate VLC's exact MediaCodec timestamp recovery directly inside WeaselPlex's existing ExoPlayer/Media3 pipeline with zero APK bloat and full preservation of DirectPlay, hardware decoding, preloading, and UI features. `libVLC` should only ever be reconsidered if testing proves the issue is *not* missing `ctts` AND cannot be fixed inside Media3 or MPV.

---

## 7. Prioritized Next Tests (Minimal Customer Effort, Maximum Diagnostic Value)

Do **not** repeat HDMI swaps, Motion Plus, 1080p mode, stereo downmix, mobile hotspot, or disabling preloading — those are already exhausted.

### Phase A — Owner Does at Home FIRST (0 Customer Effort — Decisive in <10 Minutes)

1. **Test A1 (Decisive Environment vs. File Isolation):** On the owner's **onn. 4K box at the owner's house**, play ***The Blind Side (2009)*** in WeaselPlex (ExoPlayer, 100 Mbps, DirectPlay) with Debug Info enabled.
   - **If it stutters and drops frames at the owner's house:** The Samsung TV is **eliminated** as the root cause; the issue is 100% the file + ExoPlayer/Media3 + Amlogic Codec2.
   - **If it plays smoothly with 0 dropped frames at the owner's house:** The Samsung TV environment **is** a required trigger; immediately focus on HDMI/EDID/refresh-rate/audio-clock/10-bit output (Hypothesis 3).
2. **Test A2 (Decisive `ctts` Container Verification — Ask Before Accessing Unraid, or Run Locally on Any Copy):** Inspect *The Blind Side (2009)*'s MP4 atoms / packet timestamps (read-only `ffprobe` on Unraid with owner approval, or on a local test copy):
   ```bash
   ffprobe -v error -select_streams v:0 -show_packets -read_intervals "%+#30" \
     -show_entries packet=pts_time,dts_time,flags "<The Blind Side.mp4>"
   ```
   - **If `pts_time == dts_time` on every packet (no `ctts` box):** Hypothesis 1 is **100% proven**.
   - **If `pts_time != dts_time` (valid `ctts` exists):** Hypothesis 1 is **falsified**; pivot immediately to Hypothesis 2/3.
3. **Test A3 (MPV Software Decode Check on onn. 4K at Home — Only if A1 Stutters):** In WeaselPlex Settings → Advanced → Playback → Player Backend = **MPV** and MPV Options → **Hardware Decoding = OFF** (`hwdec=no`). Play *The Blind Side*. Confirms whether bypassing `c2.amlogic.hevc.decoder` eliminates choppiness on 1080p 10-bit HEVC.
4. **Test A4 (VLC Decoder Mode Check on onn. 4K at Home — Only if A1 Stutters):** Play *The Blind Side* via Play with → External Player → VLC. In VLC → Settings → Hardware Acceleration, test **Full acceleration** vs **Decoding acceleration** vs **Disabled**, and inspect VLC's Playback Information / Media Info overlay (confirming whether VLC succeeded using hardware `MediaCodec` or software `avcodec`).
5. **Test A5 (Audio Offload Check — Only if A1 Played Smoothly at Home or if A2 Showed Valid `ctts`):** On the affected setup, enable Settings → Advanced → **Experimental Settings = ON** → **Disable Audio Offload = ON** (keep Video Tunneling OFF). Retest DirectPlay.

### Phase B — Customer Tests Tomorrow (Minimal Effort)

6. **Test B1 (Already Planned by Customer):** Test *The Blind Side* on Kayla's **second television** using her **Xiaomi MiTV-AFMU0** in normal WeaselPlex ExoPlayer DirectPlay (100 Mbps).
   - **Stutters on second TV too:** Independently confirms it is **not** Samsung-TV-specific.
   - **Smooth on second TV:** Confirms Samsung-TV-specific environmental trigger (note Samsung model number from TV Settings → Support → About This TV).
7. **Test B2 (Immediate Workaround Verification on Customer's Xiaomi Box):** If *The Blind Side* still stutters on her Xiaomi box, install **VLC** on her Xiaomi box and test Long-Press → **Play with → External Player → VLC** (only if she wants an immediate workaround while the internal fix is prepared).
8. **Test B3 (Optional Single-Setting Check on Xiaomi, Only if A1/B1 Point to Samsung TV):** On the Samsung TV, check Android TV **System Settings → Display & Sound → Match content frame rate** (try **Never** vs **Always**) and Samsung **External Device Manager → Input Signal Plus** on that HDMI port.

---

## 8. Recommended Diagnostic Improvements

The current `ServerReportService.sendAppLogs()` (`ServerReportService.kt:103-109`) + `DebugViewModel.getLogCatLines()` (`DebugViewModel.kt:188-230`) fails on playback bugs because repetitive Android `VideoRenderQualityTracker` / `CCodecBufferChannel` lines push all startup context out of the 500-line logcat tail.

### 8.1 Bounded In-App Playback Diagnostic Ring Buffer (`PlaybackDiagnosticsRecorder`)
Create a lightweight singleton attached to `PlaybackViewModel` (`Player.Listener` + `AnalyticsListener` + `MediaCodecAdapter` telemetry) that stores structured, bounded state in memory (surviving arbitrary OS logcat spam):

1. **Device & Environment Snapshot (recorded at playback start, never evicted):**
   - `Build.MANUFACTURER`, `Build.MODEL`, `Build.DEVICE`, `Build.HARDWARE`, `Build.FINGERPRINT` (firmware build), `Build.VERSION.SDK_INT`, `Build.VERSION.SECURITY_PATCH`.
   - Active display mode **before** and **after** `RefreshRateService.changeRefreshRate` (`modeId`, `physicalWidth×physicalHeight`, `refreshRate`, `alternativeRefreshRates`), plus requested target mode, switch result (`switched`, `already_matched`, `no_match`, `timed_out`), and Android TV system `Match content frame rate` preference if readable.
   - Active audio sink route (`AudioManager.getDevices(GET_DEVICES_OUTPUTS)` filtered to HDMI/ARC/eARC/Speaker: type, channel counts, supported encodings — already formatted in `DebugViewModel.kt:245-360`!).
   - Player configuration: backend (`EXO_PLAYER`/`MPV`), `tunnelingEnabled`, `audioOffloadMode`, `assPlaybackMode`, `mediaExtensionsEnabled`, `preloadEnabled`, `downmixStereo`, `refreshRateSwitching`, `resolutionSwitching`, `mpvHardwareDecoding`, `mpvUseGpuNext`.
2. **Media & Decoder Snapshot (recorded per `changeStreams` / `onVideoDecoderInitialized`):**
   - Media format (no URLs or titles): container, `playMethod`, `videoCodec`, `codecs` string, `profile`/`level`, bit depth / `colorInfo` (`colorSpace`, `colorRange`, `colorTransfer`, `lumaBitdepth`), `width×height`, `frameRate`, `maxNumReorderSamples`, audio codec & channel count, subtitle active/type.
   - Selected video & audio decoder names, `isHardwareAccelerated`, `isSoftwareOnly`, `isVendor`, initialization duration ms, and decoder fallback/reuse evaluations (`DecoderReuseEvaluation`).
   - **Timestamp health counters** (from our `MediaCodecAdapter` / `AnalyticsListener` hook):
     - `nonMonotonicOutputPtsCount`, `maxBackwardPtsJumpUs`, `ptsRelabelingActivated` (boolean + trigger timestamp), `inputBuffersQueued`, `outputBuffersDequeued`.
3. **Periodic 5-Second Telemetry Ring Buffer (last 60 entries = 5 minutes, immune to logcat spam):**
   - From `ExoPlayer.videoDecoderCounters` (`DecoderCounters`): `renderedOutputBufferCount`, `skippedOutputBufferCount`, `droppedBufferCount`, `droppedInputBufferCount`, `maxConsecutiveDroppedBufferCount`, `totalVideoFrameProcessingOffsetUs` / `videoFrameProcessingOffsetCount` (average frame processing offset!).
   - `bufferedDurationMs`, `preloadBufferedAheadSec`, `playbackState`, `playbackSpeed`, playback clock discontinuities (`onPositionDiscontinuity` reasons), `onAudioUnderrun`, `onAudioSinkError`, `onVideoCodecError`, and `onDroppedVideoFrames` windows.
4. **Smarter Logcat Capture in `ServerReportService.sendAppLogs()`:**
   - Prepend the structured `PlaybackDiagnosticsRecorder.dumpSummary()` block **above** raw logcat.
   - Increase logcat tail from 500 to **2,000 lines** (capped at ~256 KB) AND add deduplication/throttling or tag filters (`VideoRenderQualityTracker:E` or collapse consecutive duplicate `VideoRenderQualityTracker` / `CCodecBufferChannel` lines into `"[... repeated N times]"`) so startup logs survive.
5. **Privacy Safeguards:**
   - **Never** log `api_key`, `Authorization` headers, access tokens, server URLs with query strings, Jellyfin usernames, movie/show titles, or customer IPs/addresses. Log only anonymized item UUIDs (or omit), codec/container technical specs, and numeric counters.

---

## 9. Short-Term DirectPlay Workaround

Until the permanent internal fix is validated and shipped:
- **Zero-transcode immediate workaround (customer-facing, zero server impact):**  
  Install **VLC for Android** from the Google Play Store on the affected Android TV box. On any affected movie, long-press the poster → **Play with → External Player → VLC** (or set Settings → Advanced → Playback → Default External Player = VLC only if desired, though per-movie long-press keeps WeaselPlex's native UI for the unaffected ~50% of movies).
  - **Preserves 100% DirectPlay** (`PlayExternalViewModel.kt:198` passes `static = true`, zero server transcoding).
  - **Trade-offs:** Leaves WeaselPlex UI during playback; loses in-app Skip Intro, Next Up overlay, and preloader; resume position is returned via VLC's `org.videolan.vlc.player.result` (`extra_position` — already wired in `PlayExternalViewModel.kt:304-309`).
- **Companion zero-transcode media check (owner-controlled, if Test A2 confirms missing `ctts`):**  
  For *The Blind Side* specifically, lossless remuxing (`mkvmerge -o out.mkv in.mp4` or `MP4Box -add raw.hevc`) takes ~10–15 seconds per file with **zero re-encoding and zero quality loss**, immediately making the file play smoothly on every Media3/ExoPlayer client.

---

## 10. Ranked Permanent Engineering Solutions

All options preserve **100% original-quality DirectPlay** and **never** silently fall back to server video transcoding.

| Rank | Solution | Strength of Evidence | Likelihood of Resolving | Regression Risk | Complexity | Impact on Other Customers | Server Resource Impact | Preserves DirectPlay | Ease of Testing & Rollback |
|---|---|---|---|---|---|---|---|---|---|
| **1 (Recommended Primary)** | **Client-side ExoPlayer `TimestampReorderMediaCodecAdapter` in `WholphinRenderersFactory`** (self-triggering arrival-order PTS relabeling when MediaCodec echoes non-monotonic timestamps, modeled on VLC `timestamp_fifo` & `androidx/media#3352`) | **Very High** (directly proven in `androidx/media#3347`, `PR #3352`, VLC `mediacodec.c`, and AOSP `VideoRenderQualityTracker.cpp`) | **Very High** (~85% if H1 confirmed) | **Very Low** (dormant `0-op` on all healthy streams where echoed PTS is monotonic; disabled in tunneling) | **Low–Medium** (~150 lines Kotlin + comprehensive unit tests) | **Positive / Zero** (transparently fixes broken MP4s for all customers on all Amlogic/MediaTek boxes) | **Zero** | **100% Yes (HW decode)** | **Very High** (pure JVM unit tests + instant feature-flag/revert rollback) |
| **2 (Recommended Companion)** | **Playback Diagnostics Upgrade + `RefreshRateService` Fractional-Rate Fix + `PreloadSession` HLS Fix** (ship alongside #1) | **Confirmed** (code-audited defects) | **High** (solves `Playlist too large`, fixes `RefreshRateService` 23.976/23.98 matching, exposes exact root cause if H2/H3) | **Very Low** | **Low** | **Positive** | **Zero** | **100% Yes** | **Very High** |
| **3 (Strong Server-Side Complement)** | **Batch Lossless Library Audit & Remux (`ffprobe` scan for MP4 video tracks with B-frames and `PTS == DTS` → lossless remux to MKV/MP4 with `ctts`)** | **Very High** (verified in `Wholphin#1327` & `androidx/media#3347`) | **Very High** (fixes source root cause permanently for *all* clients: TV, web, mobile) | **Low** (must preserve tracks/subtitles/metadata and verify Jellyfin re-scan) | **Low** (automated script on media server) | **Positive** (fixes every client permanently) | **Zero ongoing** (one-time disk I/O only, no transcoding) | **100% Yes** | **High** (test on *The Blind Side* copy first) |
| **4 (Contingency if H2 — non-`ctts` Amlogic HW decoder defect)** | **Automatic / Opt-in Software HEVC Decoder Fallback (or `MediaCodec` Selector Override) on Sustained Severe Frame Drops** (e.g., switch to `c2.android.hevc.decoder` SW or MPV `hwdec=no` *only* for 1080p SDR when consecutive/sustained drops exceed threshold) | **Moderate** (contingent on Test A1/A2 falsifying H1) | **High for H2** (bypasses buggy vendor HW decoder; CPU load acceptable for 1080p ≤2–5 Mbps, risky for high-bitrate 10-bit HEVC on weak CPUs) | **Medium** (CPU/thermal load on budget boxes if triggered falsely) | **Medium** | **Neutral** (opt-in or strictly gated) | **Zero** | **100% Yes (SW decode)** | **Medium** |
| **5 (Contingency if H3 — Samsung HDMI / Audio Offload)** | **Default `AUDIO_OFFLOAD_MODE_DISABLED` (or per-device) + `Surface.setFrameRate` Strategy Setting (`CHANGE_FRAME_RATE_NEVER` option)** | **Low–Moderate** (only applies if Test A1 proves Samsung-TV-only) | **Moderate for H3** | **Low** | **Very Low** (~20 lines) | **Low** | **Zero** | **100% Yes** | **Very High** |
| **6 (Not Recommended)** | **Integrate `libVLC` as a 3rd Internal Player Backend** | **High** (VLC works) | **High** | **High** (new player engine, UI/subtitle/resume/seek bugs, +25–35 MB/ABI APK bloat, loses `PreloadManager`) | **Very High** | **Negative** (larger downloads, slower updates, 3rd player to support) | **Zero** | **100% Yes** | **Low** |
| **7 (Not Recommended)** | **Wait for Upstream Media3 to Merge `PR #3352`** | **Confirmed Rejected** (`microkatz` declined Oct 2026) | **Near Zero** | N/A | N/A | Leaves customer broken indefinitely | Zero | Yes | N/A |

**Recommended Strategy:**
1. Run **Phase A Tests A1 & A2** first (takes <10 minutes, zero customer burden).
2. If **H1 (missing `ctts`) is confirmed**: implement **Rank #1 (`TimestampReorderMediaCodecAdapter`) + Rank #2 (diagnostics, `RefreshRateService`, `PreloadSession` HLS fix)** in WeaselPlex AND optionally run **Rank #3** (lossless remux) on affected MP4s in the library so both client and catalog are bulletproof.
3. If **H1 is falsified** by A1/A2: use the enhanced diagnostics from **Rank #2** + Test A3/A4/A5 to distinguish **H2** (pivot to **Rank #4** / Amlogic `MediaCodec` tuning) vs **H3** (pivot to **Rank #5** / `Surface.setFrameRate` + `AudioOffload` tuning).

---

## 11. Proposed Implementation Plan (Pending Test A1/A2 Confirmation)

*Note: No code has been changed during this research phase.*

### Part A — ExoPlayer Non-Monotonic PTS Recovery (`WholphinRenderersFactory`)
1. **Create `app/src/main/java/com/github/damontecres/wholphin/services/playback/TimestampReorderMediaCodecAdapter.kt`:**
   - Implements `MediaCodecAdapter` delegating to the wrapped adapter created by `DefaultMediaCodecAdapterFactory`.
   - Factory wraps **video** configurations only (`MimeTypes.isVideo(configuration.format.sampleMimeType)`), skipping tunneled sessions (`configuration.mediaFormat.getFeatureEnabled(FEATURE_TunneledPlayback)`).
   - Tracks queued input `presentationTimeUs` (skipping `BUFFER_FLAG_CODEC_CONFIG` and `BUFFER_FLAG_DECODE_ONLY`) in bounded `ArrayDeque<Long>` queues (`arrivalOrderPtsQueue`, `pendingCodecPtsQueue`, cap = 64, matching `androidx/media#3352`).
   - On `dequeueOutputBufferIndex(bufferInfo)`:
     - Inspects raw `bufferInfo.presentationTimeUs`.
     - **Dormant by default:** while `relabelingActive == false`, checks if `rawPts < lastRawOutputPtsUs` with backward delta in `10_000L..500_000L` us AND `rawPts` exists in `pendingCodecPtsQueue`. After **3 backward jumps within 2 seconds**, sets `relabelingActive = true` and logs a single diagnostic `Timber.w` event (also recorded in `PlaybackDiagnosticsRecorder`).
     - While `relabelingActive == true`, relabels `bufferInfo.presentationTimeUs` using `dequeueArrivalOrderPts(rawPts, maxNumReorderSamples)` — pruning any pending entries more than `maxNumReorderSamples` (fallback 16) positions ahead to stay in sync when decoders discard RASL pictures after open-GOP seeks.
     - Note: because wrapping occurs at the `MediaCodecAdapter` boundary, both `queueInputBuffer` and `dequeueOutputBufferIndex` operate in the exact same `codecPresentationTimeUs` coordinate space (automatically immune to `MediaCodecRenderer.skippedFlushOffsetUs`).
   - On `flush()` and `release()`: clears queues and resets `lastRawOutputPtsUs` (preserving `relabelingActive` across seeks for the same codec instance, or re-arming cleanly).
2. **Wire in `app/src/main/java/com/github/damontecres/wholphin/services/PlayerFactory.kt`:**
   - In `WholphinRenderersFactory.buildVideoRenderers` (`PlayerFactory.kt:253-271`), pass `TimestampReorderMediaCodecAdapterFactory(codecAdapterFactory, diagnosticsRecorder)` into `MediaCodecVideoRenderer.Builder.setCodecAdapterFactory(...)`.
   - Gate behind a default-ON safety toggle (or `ExperimentalPreference` kill-switch) for zero-risk rollback.

### Part B — Playback Diagnostics Recorder & Smarter Support Logs
1. **Create `app/src/main/java/com/github/damontecres/wholphin/services/PlaybackDiagnosticsRecorder.kt`:**
   - Ring buffer (last 60 five-second snapshots + immutable session start header + last 50 significant playback events).
   - Captures device/firmware, display modes before/after switch, active audio outputs, player/experimental prefs, video/audio codec & HW/SW flag, `DecoderCounters` (rendered/skipped/dropped/maxConsecutiveDropped/avgProcessingOffsetUs), `TimestampReorderMediaCodecAdapter` activation counts, preload ahead seconds, and errors — with zero credentials, URLs, or titles.
2. **Update `app/src/main/java/com/github/damontecres/wholphin/ui/playback/PlaybackViewModel.kt`:**
   - Feed `onVideoDecoderInitialized`, `onAudioDecoderInitialized`, `onVideoInputFormatChanged`, `onDroppedVideoFrames`, `onVideoFrameProcessingOffset`, `onAudioUnderrun`, `onPlayerError`, and periodic 5s `ExoPlayer.videoDecoderCounters` snapshots into `PlaybackDiagnosticsRecorder`.
3. **Update `app/src/main/java/com/github/damontecres/wholphin/services/ServerReportService.kt` & `app/src/main/java/com/github/damontecres/wholphin/ui/detail/DebugViewModel.kt`:**
   - Prepend `playbackDiagnosticsRecorder.formatReport()` in `ServerReportService.sendAppLogs()` (`ServerReportService.kt:103-109`).
   - Increase `getLogCatLines()` cap (`DebugViewModel.kt:190`) from `500` to `2000` lines and collapse consecutive duplicate `VideoRenderQualityTracker` / `CCodecBufferChannel` spam lines into summary counts so startup logs are never evicted.

### Part C — `RefreshRateService` Fractional Frame-Rate Matching Fix
1. **Update `app/src/main/java/com/github/damontecres/wholphin/services/RefreshRateService.kt` (`frameRateMatches`, lines 212–218):**
   - Replace brittle integer modulus `refreshRateRounded % streamRate == 0` with a small tolerance (e.g., within `±0.05 Hz` of `k * targetFrameRate` for integer `k ≥ 1`, preferring exact match / `23.976` over `24.000` over `59.940` 3:2 pulldown) and log the actual `display.mode` **after** `listener.deferred.await()` completes (plus record it in `PlaybackDiagnosticsRecorder`).

### Part D — `AssSubtitleView` Lazy Attachment (Minor Compositor Hygiene)
1. **Update `app/src/main/java/com/github/damontecres/wholphin/leanback/playback/PlaybackFragment.kt` (`init`, lines 465–479):**
   - Only attach `AssSubtitleView` (`AssSubtitleTextureView`) when the current media actually has an ASS/SSA subtitle track (or set it `View.GONE` until an ASS track is selected) so non-ASS MP4/MKV movies don't allocate an idle `TextureView` over the video `SurfaceView`.

---

## 12. Regression Risks, Testing Strategy & Rollback Plan

### Regression Risks & Mitigations
- **Risk 1: False-positive relabeling on legitimate VFR or streams with intentional timestamp jumps.**
  - *Mitigation:* Only activate after ≥ 3 backward jumps in `10..500 ms` where the echoed timestamp matches a queued entry in `pendingCodecPtsQueue` (proving decoder reordering of input PTS rather than a seek/discontinuity). Never activate on healthy monotonic streams.
- **Risk 2: A/V drift after open-GOP seeks (RASL pictures discarded without output).**
  - *Mitigation:* Implement the exact `maxNumReorderSamples` queue-pruning logic verified in `androidx/media#3352` (`MediaCodecRenderer.java` patch) plus `flush()` queue clear.
- **Risk 3: Tunneling or encrypted/secure buffers.**
  - *Mitigation:* Bypass wrapper completely whenever tunneling is enabled; wrap both `queueInputBuffer` and `queueSecureInputBuffer`.
- **Risk 4: Support log upload size exceeding Jellyfin `ClientLog` limit.**
  - *Mitigation:* Cap total log payload (diagnostics header + collapsed logcat) at 256 KB.

### Testing Strategy
1. **Unit Tests (JVM/Robolectric, offline):**
   - `TimestampReorderMediaCodecAdapterTest`:
     - Healthy monotonic stream (with and without B-frames) → `relabelingActive` remains `false`, timestamps untouched byte-for-byte.
     - Missing-`ctts` reordered stream (1–3 frame backward jumps at 23.976 FPS) → activates within 1 GOP, outputs strictly monotonic timestamps, 0 drift over 10,000 simulated frames (~7 min).
     - Open-GOP seek with discarded RASL frames → `maxNumReorderSamples` pruning resynchronizes within 1 frame.
     - `BUFFER_FLAG_DECODE_ONLY` and `BUFFER_FLAG_CODEC_CONFIG` → ignored properly.
     - `flush()` and seek → resets state cleanly without stale timestamps.
     - Tunneled configuration → wrapper bypassed.
   - `RefreshRateServiceTest`: `23.976025` against displays advertising `23.98`, `23.976`, `24.000`, `59.940`, `60.000`.
   - `PlaybackDiagnosticsRecorderTest`: verifies redaction (no tokens/URLs/titles) and survival of startup header after 10,000 spam events.
   - `PreloadSessionTest`: oversized HLS manifest (>2 MiB), non-HLS content-type guard, and graceful fallback to normal streaming.
2. **Real-Device Verification (Alpha APK):**
   - Test on owner's **onn. 4K** and **NVIDIA Shield** with *The Blind Side (2009)* (DirectPlay, 100 Mbps, ExoPlayer) + standard MKV 1080p HEVC + properly muxed MP4 + 2-hour seek stress test + forced transcode (`Play with → Transcoding` with preloading ON).
   - Confirm 0 dropped frames, zero A/V drift over 20+ minutes, and smooth seeking.
   - Install Alpha on Kayla's Xiaomi MiTV-AFMU0 only after owner confirms smooth playback.

### Rollback Plan
- Every behavioral change (`TimestampReorderMediaCodecAdapter`, `PreloadSession` HLS fallback, `RefreshRateService` tolerance) is isolated in its own class/method with zero schema or preference migrations.
- Reverting the single `setCodecAdapterFactory` line in `PlayerFactory.kt` (or toggling an emergency preference switch) immediately restores stock Media3 `1.11.1` behavior.

---

## 13. Separate Root Cause & Proposed Fix for `Playlist too large` Defect

### Root Cause
1. **Where it throws:** `app/src/main/java/com/github/damontecres/wholphin/services/preload/PreloadSession.kt:742-745`:
   ```kotlin
   if (memory != null) {
       if (received > 2 * 1024 * 1024) throw IOException("Playlist too large")
       memory.write(buffer, 0, pending)
       pending = 0
   }
   ```
2. **Why forced transcoding of *The Blind Side* exceeded 2 MiB:**
   - `DeviceProfileUtils.kt:160-175` configures HLS/TS transcoding (`container = Codec.Container.TS`, `protocol = MediaStreamProtocol.HLS`).
   - Jellyfin's `DynamicHlsController.cs:1404-1422` generates a full VOD `main.m3u8` containing every segment for the entire movie and **repeats the full `Request.QueryString` on every single segment line** (`hls1/main/{i}.ts?DeviceId=...&MediaSourceId=...&PlaySessionId=...&api_key=...&hevc-level=...&TranscodeReasons=DirectPlayError&runtimeTicks=...&actualSegmentLengthTicks=...`).
   - *The Blind Side* is **129 minutes (7,740 s)**. At Jellyfin's 3-second transcode segments = **~2,580 segments**. With ~820–900 bytes per segment entry (full query string + `#EXTINF` line), the uncompressed `main.m3u8` is **~2.1–2.3 MiB**, crossing the hardcoded **2 MiB (2,097,152 bytes)** cap! (A 3-hour movie easily reaches 3–3.5 MiB.)
   - Additionally, `PreloadSession.kt:619` sends `Accept-Encoding: identity`, and `received` measures uncompressed bytes.
   - Why Test 1 (1 Mbps 720p, `Audio Direct: true`) didn't trigger it while Test 2 (100 Mbps 1080p, `Play with → Transcoding`, `Audio Direct: false`) did: forced transcoding adds extra query parameters (`AudioBitrate`, `TranscodingMaxAudioChannels`, `TranscodeReasons=DirectPlayError`, etc.) repeated 2,580 times — easily pushing a ~1.8–1.9 MiB manifest past 2.00 MiB.
3. **Why it caused a fatal playback error instead of falling back to normal streaming:**
   - Look at `PreloadSession.kt:522-535`:
     ```kotlin
     } catch (ex: IOException) {
         if (!closed && task.epoch == epoch) {
             if (media.hls) {
                 synchronized(monitor) {
                     failures[task] = ex
                     monitor.notifyAll()
                 }
             } else {
                 Timber.tag("Preload").w("chunk failed twice: %s", ex.message)
                 fallbackToNetwork("preload-failed")
             }
         }
     }
     ```
   - For direct play (`!media.hls`), a failure calls `fallbackToNetwork("preload-failed")`, seamlessly handing the open reader (`PreloadManager.kt:228-242`) back to ExoPlayer's stock `DefaultDataSource`.
   - For HLS (`media.hls`), `PreloadSession` **never falls back** — it retries the 2+ MiB manifest once after 5 seconds, fails again, stores `IOException("Playlist too large")` in `failures`, rethrows it to `StoredSource.open()` (`PreloadSession.kt:929`), and `PreloadManager.errorPolicy` (`PreloadManager.kt:137-146`) suppresses ExoPlayer retries because `session?.networkFallback == false`!

### Proposed Safe Fix (`PreloadSession.kt` & `PreloadManager.kt`)
1. **Validate response content before treating it as a playlist (`PreloadSession.kt:675-705`):**
   - For `task.playlist`, check `Content-Type` (if present, warn/fallback if clearly binary video like `video/*` or `application/octet-stream` rather than `application/vnd.apple.mpegurl`, `application/x-mpegurl`, `audio/mpegurl`, `text/*`) and verify the first bytes begin with `#EXTM3U` (after optional UTF-8 BOM/whitespace). This guarantees a misclassified media response can never be buffered into RAM.
2. **Raise the playlist cap modestly AND make oversized manifests trigger graceful network fallback (`PreloadSession.kt:742-745,873-874`):**
   - Increase `MAX_PLAYLIST_BYTES` from `2 MiB` to **`8 MiB`** (still trivial RAM on Android TV while comfortably handling 4+ hour Jellyfin VOD HLS manifests at 3s segments with full query strings — ~4,800 segments × 1 KB ≈ 4.8 MiB).
   - If a manifest *still* exceeds `MAX_PLAYLIST_BYTES` (or fails the `#EXTM3U` header check), throw a dedicated non-retryable `PlaylistUnsupportedException` (do **not** waste 5 seconds retrying in `transferWithRetry`), call **`fallbackToNetwork("playlist-too-large")`** (add `"playlist-too-large"` to `NETWORK_FALLBACK_REASONS` at `PreloadSession.kt:873`), and let `SessionSource.open()` (`PreloadManager.kt:228-230`) immediately resume over ExoPlayer's standard `DefaultDataSource`!
   - Preserve the existing pacer bandwidth headers and sequential HLS segment preloading for all manifests ≤ 8 MiB.
   - Log exact `contentLength`, `received`, `contentType`, and `url` path (stripped of query string / `api_key`!) when fallback triggers.

---

## 14. Honest Assessment of Confidence & Remaining Unknowns

### Confidence Levels
- **Meaning of the Android 14 log messages (`VideoRenderQualityTracker`, `CCodecBufferChannel`, `PipelineWatcher`):** **99% confident** — verified directly against AOSP `android14-release` C++ source code.
- **Root cause of HEVC choppiness (Hypothesis 1: missing MP4 `ctts` box + strict Amlogic Codec2 PTS echo, fixed by VLC's `timestamp_fifo`):** **98% confident (PROVEN on the source file)** — read-only `ffprobe` on Unraid confirmed `The Blind Side (2009).mp4` has `has_b_frames=2`, **no `ctts` box** in `stbl` (only `stts` + `stss`), `ctts: 0` on all 184,928 samples, and **`PTS == DTS` on 100% of video packets**. Every quantitative clue (41/83/125 ms backward content-time jumps, 37% frame frequency, ~50% of movies, both Amlogic boxes affected, MPV affected, transcoding smooth, VLC smooth) matches `androidx/media#3347`, `PR #3352`, and `Wholphin#1327`.
- **Root cause of `Playlist too large` defect (`PreloadSession.kt:743,524-534`):** **95% confident** — verified in `PreloadSession.kt` and Jellyfin's `DynamicHlsController.cs`; only the exact byte count of the specific response on the owner's server wasn't captured in logs.

### Remaining Unknowns & Unraid Catalog Scan Results
- **Read-only Unraid MP4 `ctts` catalog scan (completed 2026-12-18 across all 5 Jellyfin video libraries, 131,355 total video files):**
  - **Movies (10,682 files — 5,396 `.mp4`, 5,246 `.mkv`):** **`624` HEVC MP4s (`610 hev1` + `14 hvc1`)** + **`25` AVC MP4s (`avc1`)** = **`649` movie MP4s missing `ctts`** (e.g., *The Blind Side*, *Inception*, *I Am Legend*, *I, Robot*, *Indiana Jones* films; `2,936` HEVC MP4s and `1,825` AVC MP4s do have `ctts`).
  - **TV Shows (120,108 files — 111,861 `.mkv`, 4,632 `.mp4`):** **`1,056` HEVC MP4s (`hvc1`)** + **`244` AVC MP4s (`avc1`)** + `31 mp4v` missing `ctts`.
  - **Stand-Up Comedy (324 files):** `1` HEVC MP4 missing `ctts`.
  - **UFC (219 files):** `7` HEVC MP4s missing `ctts`.
  - **Boxing (22 files):** `0` missing `ctts`.
  - **Grand total across all libraries:** **`1,688` HEVC MP4s + `269` AVC MP4s = `1,957` MP4 files missing `ctts`** (plus `31` `mp4v` and `4` `av01`). Fixing this directly inside WeaselPlex's ExoPlayer (`TimestampReorderMediaCodecAdapter`) immediately resolves all 1,957 existing files and any future missing-`ctts` MP4s without server remuxing or transcoding.
1. **Whether Kayla's second TV also stutters** (expected: yes, since the root cause is the MP4 container + Media3 + Amlogic Codec2, not the Samsung TV).
2. **Did VLC use hardware `MediaCodec` or software `avcodec` during the smooth onn. 4K test?** (Expected: hardware `MediaCodec` with `timestamp_fifo`, as proven in `androidx/media#3347`.)
3. **Why haven't the 20+ other Xiaomi customers reported this?** Likely a mix of older Xiaomi box generations/OS versions (OMX vs strict Android 14 Codec2), watching MKVs/properly-muxed MP4s (~17.5% of HEVC MP4 movies and ~6% of all movies lack `ctts`, heavily clustered in popular 2020-era RARBG titles), or unreported choppiness — and fixing this inside WeaselPlex fixes it universally for **every** customer and device at once.
