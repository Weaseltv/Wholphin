# WeaselPlex Android TV navigation results

December 15, 2026 · [Implementation plan and earlier Shield measurements](weaselplex-navigation-performance.md) · [Reproduce the Android benchmarks](weaselplex-benchmark.md)

**December 16 follow-up.** The [household Shield results](weaselplex-shield-results-2026-12-16.md) cover this Alpha and the combined build with the merged title-status changes.

**Delivery.** The arm64 Alpha built successfully on `srv1160496`. After the owner authorized the ThinkCentre, the in-place Alpha install on the household Shield succeeded over the home network on December 15. The temporary APK copy was removed. The app was left unopened for owner verification. No customer release was created.

**Decision.** Keep the Android improvements in Alpha for owner verification. The local grouping, filtering and ranking steps got faster. We still need measurements of the time to a usable title to judge the Home, Collections and streaming goals. Membership validation remains the largest measured obstacle in the server lab.

## What changed for viewers

| Area | Behavior in this Alpha | Guardrail |
| --- | --- | --- |
| Startup and resume | A signed-out start skips the user refresh that used to run before a server and profile were available. | Cold restore verifies the profile itself. An active session refreshes its policy on resume. A queued refresh stops if the session changes. |
| Home | Reads a saved adult page alongside settings. Starts with the first usable row, then binds the rest after the first draw. | The app checks the server, profile, saved account row, layout, freshness and session before showing any saved card. Restricted and unrecognized viewers never use the adult snapshot. |
| Collections | Groups once, reuses cards and updates watched and favorite marks separately. On Back it looks for the same title, then the closest remaining card. | The loading view yields focus to a real, attached card. A deliberate move into the drawer or toolbar wins. An edit made while status is loading takes precedence over the older reply. |
| Streaming services | Checks the selected service in the viewer’s current tagged Home row while loading its members. Reuses an in-flight check across filter changes and partitions completed lists by type. | A preview tile grants no access. Movies, Shows and Top 10 retain the verified full membership total. An advanced server-only filter with no complete list leaves the header total blank. |
| Search | Cancels obsolete edits and shares concurrent identical lookups for one session. Verified matches can appear while other sections and Requests continue. | Three term queries and four total lookups can run at once. Ranked results require a viewer-specific server response. Completed calls are never reused for a new query. |
| Movies and TV Shows | Reuses successful adult recommendation rows for up to 30 seconds and retries unfinished ones. Card selection follows the title across reordering. | An external edit can take up to that interval to appear. A change of profile, policy or rating ceiling invalidates the old session. |
| Movie details | Fetches settings and details together. Defers secondary rows so the Play button can receive focus first. | Play waits for the selected movie’s current access, resume position, tracks and pending edits. Leaving cancels a waiting Play action. |

Full-screen loading artwork stays out. Blurred previews fill poster slots while images arrive. A preview cannot start playback. The existing Requests sign-in cooldown and full status refresh remain in place.

## What the timing evidence covers

The starting point was the combined Alpha on top of `fd26406d`, including the Requests cooldown. Its local source tree was saved as `21ace60ac6d7beee66d6e4f0ca6b17254c5ddf50` before this pass. The tree exists on the build worker. The separate benchmark package can disable each performance change for a like-for-like comparison. Both configurations retain common correctness fixes. Only debug and benchmark builds collect detailed action traces.

The earlier Shield numbers remain useful targets for follow-up. Home reached a focusable title in about 3.29 s on two starts. Netflix took 1.72 s at the median of five opens. The one initial Collections observation was 5.01 s. Cross-build timing on the Shield was interrupted by service failures. No comparison below combines those times with isolated tests. None establishes a 95th percentile.

## Verification

The [targeted suite](../scripts/test-navigation.sh) used the Weaselfin debug variant. At the time, it also ran the [benchmark self-checks](../scripts/test_benchmark.py) and the [offline revision prototype](weaselplex-collection-revision.md). The final local run used the same suite selection, a single test process and two Gradle workers on `srv1160496`.

* 240 Android tests passed in 27 test classes, with zero failures. The only skip was the pre-existing ungated account restore case, disabled in builds with gated profiles. All 30 gated repository tests and all three resume checks ran.
* Eight Home and seven Collections Robolectric view tests passed. These exercise real card clicks, deferred binding, focus handoff, deliberate movement and cancellation. The first run exposed a focus jump to Name. The fix keeps the focused loading view transparent until the card is attached, then removes it.
* All 14 Collections index and view model tests, 21 streaming service tests and seven streaming page model tests ran on the Weaselfin variant. They cover changed membership, permissions, session switches, switching filters during the first fetch, Back and reopen, and status edits during loading.
* The 18 offline benchmark tests and six revision tests passed. The [local benchmark build](weaselplex-benchmark.md) is a separate emulator-only package with synthetic accounts and loopback media and Requests endpoints.

### Why there is no new Shield speedup figure

The local x86_64 benchmark APK built and installed. This worker has no KVM acceleration. A two-core virtual device repeatedly hit Android’s system watchdog during boot. A single-core Android 11 test image with 2 GB RAM and a 960 × 540 display booted in 408 seconds. On the one measured chooser launch, the application callback started about 17 seconds into the process with zero requests. Android did not report a valid first frame, so the batch stopped with one failure and zero accepted samples. The 17 seconds is a diagnostic of this software emulator.

A separate untimed Home diagnostic reached the synthetic chooser, profile and public server information requests. The first attempt was interrupted, and the second exceeded the 240-second deadline without confirming focus on a title. The logs exposed a signed-out refresh before a server URL was available. This led to the resume guard above. The existing upgrade handler also logged a caught exception parsing the benchmark version suffix. Startup continued. Changing preference migrations was outside this navigation pass. The emulator runs preceded the guard and contributed no timing samples.

No matched on-device batches were available for page focus, frame stalls, request volume or memory. The proposed Home, streaming, Collections, library, details, search and filter budgets remain unverified. No production cold-start loop or household Shield benchmark was performed.

## Local processing costs

Each row below combines two runs of ten alternating pairs on the shared build worker. Each run used a fresh JVM. The figures show the median and range of the 20 observations per method. The tests check the results and ordering separately from the timer. Concurrent build work, runtime warmup and garbage collection can affect short timings.

| Operation | Earlier method | Compared method |
| --- | ---: | ---: |
| Group 2,300 collections | 4.348 ms (2.331–78.266) | 0.538 ms (0.406–2.414) |
| Decode 200 saved cards vs. the first 25 only | 14.441 ms (5.259–54.072) | 1.003 ms (0.300–7.480) |
| Movies → Shows → All on one saved list | 3.187 ms (1.531–13.279) | 2.591 ms (0.931–26.154) |

Grouping improved in 20 of 20 pairs. Filtering improved in 14 of 20 pairs. The local filter cycle saved about 0.6 ms at the median, but its slowest observation rose from 13.3 to 26.2 ms. Neither result establishes how consistently a remote press produces a visible change on a Shield.

* Collections compares a full stable sort and grouping with grouping once and sorting only group names. The order within each group stays in the server’s order. The initial exploratory run measured 11.020 ms and 0.887 ms respectively. Neither measurement includes the catalogue request or UI.
* Type filtering compares filtering each complete list after delivery with reusing the type partitions inside the service. Each time covers three local selections together. The test checks the ordered IDs for 1,737 movies, 559 series and all 2,296 entries. One initial bulk load served the entire test with zero further bulk or count calls. It excludes button layout, artwork, the status refresh and real HTTP calls.
* Home decoding compares an 86,418-byte eight-row fixture with an 11,007-byte one-row experiment. The Alpha still uses the existing full format. It reads that file in parallel with settings and defers below-screen views. Introducing a second file to save a few milliseconds of local decoding would add another way for the two snapshots to disagree.
* The [separate fuzzy search comparison](weaselplex-fuzzy-rank.md) used 20,000 titles and the frozen implementation. A mixed exact and typo search took 8.091 ms before and 6.186 ms after. All 60 measured pairs preserved the order of matches. This improvement cannot account for the earlier multi-second searches on its own.

### Individual app processing samples

Milliseconds, rounded to three decimals. Columns preserve the original pair order. The first run preceded the resume guard. The second used the final regression suite. The measured operations do not invoke the activity lifecycle.

#### First run

| Step | Earlier method | Compared method |
| --- | --- | --- |
| Group 2,300 collections | 10.940, 11.662, 78.266, 8.931, 7.286, 5.551, 4.572, 3.629, 3.412, 5.958 | 0.918, 1.251, 0.955, 0.816, 0.676, 0.553, 0.488, 0.657, 0.467, 0.451 |
| Decode 200 saved cards vs. the first 25 only | 13.564, 54.072, 23.810, 27.295, 17.502, 21.167, 15.318, 20.285, 9.475, 20.536 | 0.994, 1.012, 1.648, 4.962, 1.829, 0.566, 1.123, 0.642, 0.300, 0.342 |
| Movies → Shows → All on one saved list | 6.528, 13.279, 6.426, 5.131, 3.923, 3.269, 2.820, 1.974, 3.039, 3.105 | 5.231, 18.219, 8.175, 3.137, 2.654, 0.931, 6.665, 2.035, 2.528, 2.678 |

#### Second run

| Step | Earlier method | Compared method |
| --- | --- | --- |
| Group 2,300 collections | 3.649, 4.124, 2.652, 2.987, 4.815, 2.529, 2.331, 3.614, 5.142, 2.464 | 0.497, 0.464, 0.459, 0.617, 0.490, 0.567, 0.496, 0.406, 0.523, 2.414 |
| Decode 200 saved cards vs. the first 25 only | 26.589, 22.990, 11.285, 5.642, 5.259, 6.665, 5.746, 9.395, 6.510, 8.014 | 3.987, 4.644, 0.833, 0.720, 7.480, 1.232, 2.507, 0.390, 0.405, 0.649 |
| Movies → Shows → All on one saved list | 12.299, 2.843, 1.868, 2.760, 1.531, 5.822, 2.988, 3.979, 4.024, 2.235 | 5.144, 2.099, 1.223, 1.368, 1.322, 26.154, 3.670, 1.942, 1.773, 1.824 |

## Server decision

Keep the typed, viewer-specific count followed by one bulk query on a change. In the [isolated Jellyfin 10.11.5 experiment](weaselplex-jellyfin-collections-2026-12-15.md) the median count for 2,296 titles took **1,416 ms**. Jellyfin used 1,365 ms of CPU and returned 51 bytes. A first title plus the count took 1,432 ms. Parent child count took 1,721 ms and included an ineligible episode. The large-fixture comparison completed 860 timed requests and 86 warmups. A separate exploratory fixture setup stopped on an authentication error. It supplied no timing observations.

The service header now checks the same tagged listing as Home on a direct adult tile selection. The [artwork and visibility check](weaselplex-jellyfin-header.md) preserved image tags, blur hashes, genres and taglines. It excluded tiles after tag removal, removal of library access or a blocked tag. The listing omitted poster aspect ratio. It took 10.05 ms against 8.38 ms for a direct read in a six-title fixture. The 7.9 ms lookup in the large lab used a different query by ID. It cannot establish the Android change’s speed.

An already-sent bulk fetch remains reusable across Back for up to 30 seconds following the 350 ms filter handoff, within the current session. Background prefetch waits for it. Unclaimed validation checks still cancel. A later reopen may need a second count. Access denial, rate limiting, TLS failure or a session change cannot validate cached content. The existing adult-only outage fallback can show saved members under 24 hours old after a successful parent check when the count encounters a transport or server outage.

**Remaining limitation.** A count can miss a one-for-one swap, a reorder or changed access that leaves the same number of titles. The parent Etag also missed ordering and permission changes. The [offline revision prototype](weaselplex-collection-revision.md) tests how a server could invalidate a list and deliver a checked first page. A reliable production invalidation signal is still missing. No server extension was enabled and no production networking or server settings were changed. This one-CPU loopback experiment cannot separate actual NC1 transit time, production Jellyfin work and Android rendering.
