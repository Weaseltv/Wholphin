# WeaselPlex Android TV navigation follow-up

December 16, 2026 · [Previous combined run](weaselplex-shield-results-2026-12-16.md) · [Individual baseline samples](weaselplex-shield-samples-2026-12-16.csv) · [Performance targets](weaselplex-navigation-performance.md)

## Installed Alpha on the Shield

The ThinkCentre installed optimized arm64 Alpha `27d5389c587cfd68` in place on the household Shield. The APK comes from source tree `a4b98234` and includes the merged title-status changes. The [individual timings](weaselplex-shield-followup-samples-2026-12-16.csv), [app stages](weaselplex-shield-followup-stages-2026-12-16.csv) and [per-action counters](weaselplex-shield-followup-work-2026-12-16.csv) identify this build as `r3fopt`.

### Saved Home on a cold start

Android classified all ten launches as cold. Each had a new process, a live profile check, a saved Home read, a focused title and completed Home and Requests refreshes. We verified focus separately through Android accessibility. The starts were **125–149 seconds apart** on the same installed Alpha, with the same signed-in profile and no data resets. [Individual starts and work at focus](weaselplex-shield-cold-starts-2026-12-16.csv)

| Shield milestone | December 13 median, 2 starts | Installed median, 10 starts | Installed range |
| --- | ---: | ---: | ---: |
| Android first frame | 922 | 477.5 | 464–2,144 |
| Home title focused | 3,289.5 | 1,395.5 | 1,303–2,543 |
| First poster | 3,348 | 1,904 | 1,763–3,012 |
| Initial posters ready | 3,383.5 | 1,931 | 1,781–3,028 |
| Live profile verified | — | 1,064 | 982–2,205 |
| Saved Home ready | — | 1,188 | 1,092–2,356 |
| Home refresh complete | — | 3,302 | 3,082–4,468 |
| Requests sync complete | — | 5,585 | 5,115–6,634 |

9 of 10 starts reached both a first frame under 1,000 ms and a focused title under 2,000 ms. The frame is Android’s reported launch time. Other milestones above are milliseconds from the on-device launch command. The median from process start to focus was 1,290 ms. The median live profile read took 665 ms. After verification the median remaining wait for focus was 336.5 ms.

We kept the slow ninth launch in the sample. It took 2,144 ms to show a frame and 2,543 ms to focus. The interval between activity resume and the first pre-draw was 1,673 ms, compared with 49–71 ms on the first eight launches. The live profile response had already arrived 814 ms after activity creation. Verification completed at 2,008 ms on that clock. The trace locates the delay but does not establish its cause.

The December 13 reference used saved Home and included only two observations. The earlier combined build’s 6,588 ms start followed a version change with no usable saved snapshot. We excluded that case from the saved Home comparison. Ten trials support a median comparison. They do not establish a 95th percentile.

### Navigation on the installed Alpha

Times are milliseconds. Parentheses show the number of observations. The previous combined build and optimized Alpha have different compiler settings. Server response times and artwork caches varied. These comparisons describe the experience on the same Shield across builds. The 95th percentile uses nearest rank with at least 50 observations.

| Shield action | Previous median (n) | Latest median (n) | Latest range | Latest p95 | Within percentile goal |
| --- | ---: | ---: | ---: | ---: | ---: |
| Collections, first focus | 3,330 (1) | 1,484 (1) | — | — | — |
| Collections, first focus after expiry | — | 1,355 (10) | 1,193–3,212 | — | — |
| Collections, cached return | 275 (3) | 60 (50) | 49–639 | 82 | 49 / 50 ≤ 250 |
| Movies ↔ TV Shows | 426 (7) | 58 (51) | 47–80 | 74 | 51 / 51 ≤ 250 |
| Movie details, Play focus | 359 (3) | 78 (50) | 61–94 | 92 | 50 / 50 ≤ 250 |
| Movie details, server confirmed | — | 270 (50) | 254–393 | 364 | — |
| Netflix, validated return | 1,690 (5) | 407.5 (10) | 392–792 | — | — |
| Netflix, type changes | 127 (12) | 51 (54) | 45–75 | 66 | 54 / 54 ≤ 100 |
| Search, whole field | 774.5 (6) | 404 (51) | 318–3,842 | 587 | 50 / 51 ≤ 1,500 |
| Search, final key | — | 564 (51) | 479–3,603 | 1,185 | 49 / 51 ≤ 1,500 |
| Requests, first cached entry | 227 (3) | 112 (10) | 102–243 | — | — |
| Requests, full refresh | 981 (3) | 925.5 (10) | 858–1,147 | — | — |
| Back to Home | 98 (6) | 60 (71) | 42–100 | 73 | — |

**Collections.** First focus is timed from the app receiving the navigation action, as in the earlier comparison. The input driver also timed the whole path, including Android key delivery and observing the result. On first entry it saw a selectable title in 1,738 ms and confirmed focus in 1,771 ms. Dispatch itself took 236 ms. On ten visits after expiry it saw a selectable title in a median 1,503 ms. This exceeds the 1,500 ms goal by 3 ms on that clock. The app's median focus time was 1,355 ms. One visit took 3,212 ms because the full response won the race. We included it. The slowest cached visit took 639 ms when the list was still in memory but the folder needed verification.

The app sends one extra live request for New & Trending alongside the full list on an eligible uncached visit. It checks the current adult profile and the folder, then applies the same first-tag grouping as the complete list. An adult with access to selected libraries also needs a matching server-listed Collections entry. The full response remains authoritative. On 10 of 11 uncached visits the early cards appeared first. Their order and metadata matched every time. On those ten visits the complete grid finished layout in a median 3,146.5 ms. All 11 visits ended with 693 cards, the same focused title and the same on-screen position. Counts and watched marks finished separately in a median 10,129 ms.

**Libraries and movie details.** Movies and TV Shows took 567 and 528 ms on first entry. All 51 warm switches focused a card without an extra key press. The Play control could take focus before the fresh movie read completed. Playback still needs a current server reply and track choices. We did not start playback.

**Netflix.** The first selectable title appeared in 419 ms. All 54 type changes used the verified list, kept toolbar focus and showed the correct count for 1,741 movies, 558 shows or 2,299 titles. The app observed a matching selectable card at pre-draw in 14–37 ms. This marker does not require decoded artwork.

**Search.** The driver sent 272 edits for 102 completed queries across three alternating titles. All 102 results had both a verified library match from the current query and the expected selectable title. No intermediate prefix started a search. We retained the three results above 1.5 seconds. The slowest took 3,842 ms, including about 3,700 ms waiting for the server to respond. Both input methods met the median and 95th-percentile targets. The median typing pause was 276 ms for a final key and 103 ms for whole-field replacement.

**Requests.** All ten openings showed the saved queue and completed a separate history sync. No requests were submitted. The earlier build measured a less strict refresh marker, so treat the refresh comparison as approximate.

## Earlier Shield runs

On December 13, a previous benchmark caused five throttled Requests sign-ins and an hour-long interruption to Requests and media access for the household. The server's handling of throttled responses has since changed, and Alpha remembers retry delays across restarts. On December 16 the owner approved [paced Shield measurements](weaselplex-alpha.md#paced-shield-cold-starts), with at least two minutes between starts and a completed refresh before each new trial. Rapid repeats and synthetic failures still use the isolated emulator. The earlier interruption was separate from the December 16 connection timeout described below.

The ThinkCentre installed the first revised arm64 Alpha in place on the household Shield. The APK has version code 2, base commit `fb7b8a15`, source tree `1217da73` and SHA-256 prefix `118db742ede12d`. It includes the merged title-status changes. The working versions share an Alpha name and version code, so those two labels alone cannot identify the tested code.

The first attempt stopped during Requests sign-in. The app reached Home and focused a card. At 2:48 a.m. EST the Requests connection timed out during its TLS handshake, before the sign-in reached the service. The media server had replied successfully to the profile check. No authentication refusal or rate limit was recorded for the failed connection. An independent public Requests health check from the ThinkCentre later returned HTTP 200. This established that the service was reachable from that machine at that point. It did not verify the TV connection.

We stopped the failed run immediately and kept every timing from it out of the comparisons. The owner authorized resuming on the installed Alpha and testing later builds at 9:37 a.m. EST. We checked the installed APK against the saved SHA-256, resumed without an install or data reset, and saw Requests sync 49 entries. Each later install used the same application ID, version code and signing identity. No account changes, playback starts, submitted requests, or server changes were part of this test.

## Shield measurements after recovery

The [individual results](weaselplex-shield-followup-samples-2026-12-16.csv) identify each build by its full APK checksum and include each successful timing in order. Values below are median milliseconds, followed by sample count in parentheses. The December 16 comparison starts with the build that already included both navigation and title status. Each visit entered through the same onscreen controls. The tests measured time inside the Shield from dispatch to an observed card, field or control. First Collections focus uses the app's focus marker.

| Action | Previous combined | Resumed Alpha (r1warm) | Instrumented Alpha (r3a) |
| --- | ---: | ---: | ---: |
| Collections, first focused card | 3,330 (1) | 3,243 (1) | 7,423 (1) |
| Collections, return to selectable card | 275 (3) | 347 (7) | 152 (10) |
| Movies ↔ TV Shows, warm focus | 426 (7) | 86 (9) | 78 (11) |
| Movie details, Play focused on return | 359 (3) | 117 (5) | 121.5 (6) |
| Unchanged Netflix list, selectable title on return | 1,690 (5) | 439 (10) | 553.5 (10) |
| Netflix, type change | 127 (12) | 77 (18) | 71 (54) |
| Search to a verified match, whole text | 774.5 (6) | 665 (6) | 946 (12) |
| Requests, first cached entry | 227 (3) | 232 (3) | 215 (3) |
| Requests, refresh complete | 981 (3) | 1,060 (3) | 1,077 (3) |
| Back to a Home card | 98 (6) | 84 (12) | 81 (15) |

The resumed APK was tree `1217da73` and the next was tree `2e3a6e2c`, checksum prefix `96491dc15b37c7`. They ran at different times against a live service. Server latency varied across visits, so these are observations of the whole path. Both revised builds entered Movies and TV Shows without the manual Down press the earlier build needed.

* **Launch.** Android classified the resumed run as HOT and the next as WARM. The WARM activity read the legacy saved Home file, which took 790 ms to decode. Neither qualifies for the process-start target.
* **Collections.** On r3a, the first list request took 334 ms before sending, 5,762 ms to the response and 482 ms to finish the body. The client grouped 693 collections in 10 ms. After the cache expired, the next server reply took 2,431 ms and focus arrived in 3,128 ms. These two visits are separate from the ten quick returns. Seven of those ten showed a card within 250 ms.
* **Movie actions.** On r3a, the fresh movie details arrived in a median 512.5 ms on return. Play can focus while that read finishes. Starting playback still requires a successful current read and the current tracks.
* **Streaming.** The current library had 2,299 titles, including 1,741 movies and 558 shows. The first r3a open used a prepared disk copy. Its member check finished at 242 ms, header at 418 ms and first selectable card at pre-draw at 500 ms. The external observer found the first title at 597 ms. For ten repeat opens the first five took 633–1,094 ms and the last five took 419–474 ms. All ten remain in the comparison.
* **Filters.** All 54 r3a changes had the correct totals and retained toolbar focus. In 52 cases the new count was visible within 100 ms. The 95th percentile was 88 ms. A separate app marker confirmed a matching selectable card before draw in 25–47 ms. It does not require the artwork to be decoded.
* **Search.** The first query ranked locally in 27 ms and the server took 1,733 ms to reply to the ID check. The slowest of 12 verified results arrived in 3,077 ms. The driver changed the whole field with one action per title. This measures the normal edit path for replacement text. Single-key measurements are reported separately.

### First optimized Shield build

The optimized arm64 Alpha (r3aopt) was built from the same tree as r3a with R8 enabled, APK SHA-256 prefix `41849c64b50fa9`. The baseline and this build have different compilation settings. These times describe the experience across builds. They cannot isolate how much speed came from R8, navigation changes or server variation.

| Action | Median ms | Range ms | Samples | Interpretation |
| --- | ---: | ---: | ---: | --- |
| Collections, first focused card | 2,712 | — | 1 | Above 1,500 ms |
| Collections, cached card | 66 | 52–263 | 11 | 10 within 250 ms |
| Movies ↔ TV Shows | 55 | 46–215 | 13 | All within 250 ms |
| Movie details, return to Play focus | 85 | 71–96 | 10 | All within 250 ms |
| Netflix on return | 439 | 372–2,001 | 10 | Median below 500 ms |
| Netflix, type change | 50.5 | 44–97 | 54 | 95th percentile 65 ms |
| Search, whole text | 579 | 496–616 | 12 | Median below 600 ms |
| Search, final individual key | 530 | 495–797 | 9 | Time starts at the last key |
| Requests, first cached entry | 117 | 116–229 | 3 | Full refresh timing unavailable |
| Back to Home | 70 | 48–85 | 16 | Card verified |

* Android classified the launch as WARM and reported the first frame at 434 ms. From activity creation, profile verification finished at 1,193 ms, the first saved rows decoded at 1,390 ms and the app reported card focus at 1,598 ms. The rest of the saved rows arrived at 1,795 ms. Initial posters were ready at 1,863 ms. What's New was present at entry. This record cannot establish cold launch time or time until the popup was out of the way.
* The first Collections list spent 2,117 ms waiting for response headers and 180 ms receiving the body. First focus after expiry took 3,300 ms. On immediate returns the app's internal focus marker had a median of 40 ms. The external observer's 66 ms includes waiting for the real selectable card.
* The first Movies and TV Shows visits took 494 and 478 ms. An early sequence ended when the monitor misinterpreted digits inside a request URL as an HTTP status. We verified there was no service error, corrected the monitor and excluded the incomplete sequence. All subsequent switches used the same process and APK. The movie's fresh server confirmation took a median 266 ms on return, later than the button's focus. No playback was started.
* The first Netflix title was selectable after 519 ms. The 2,001 ms return coincided with a Home refresh. Its validation and header requests spent 1,839 ms and 1,904 ms waiting for the server. This overlap alone does not establish causality. All 54 type changes showed the expected number of titles and kept toolbar focus. A separate in-app pre-draw check for a matching, selectable card took a median 23 ms. The card check can precede a decoded poster.
* These results retain slow samples. The only route here with at least 50 observations is the filter test. The production server and the household account were unchanged.

On the previous combined build the single start without a usable saved Home took 2,982 ms to first frame and 6,588 ms to focus. December 13 had two starts with saved Home and medians of 922 and 3,289.5 ms respectively. Keep these startup cases separate. First library entry previously needed a manual Down press after the automatic focus checks failed on both Movies and TV Shows.

### Smaller Collections request and verified Search input

On r3dopt, Android classified the launch as WARM. This optimized Alpha used tree `03c6b868` with APK SHA-256 prefix `989973af63c1ee`. We dismissed What's New before measuring navigation. [All sample times](weaselplex-shield-followup-samples-2026-12-16.csv) include the slowest valid visits.

| Action | Median ms | Range ms | Samples | What was measured |
| --- | ---: | ---: | ---: | --- |
| Collections, first focus | 3,113 | — | 1 | Full list with the experiment running |
| Collections, first focus after expiry | 2,703 | — | 1 | Full list alone |
| Collections, cached card | 62 | 54–284 | 15 | 14 within 250 ms |
| Movies ↔ TV Shows | 70 | 46–86 | 13 | All within 250 ms |
| Movie details, return to Play focus | 80.5 | 75–97 | 10 | Server confirmation median 273.5 ms |
| Netflix on return | 427.5 | 388–931 | 10 | First visit took 483 ms |
| Netflix type switch | 51 | 43–100 | 54 | 95th percentile 68 ms |
| Search, whole text | 434.5 | 328–568 | 12 | First verified library frame median 409.5 ms |
| Search, last individual key | 599.5 | 500–801 | 12 | First verified library frame median 580.5 ms |
| Requests, first queue entry | 126 | 117–228 | 3 | Full history refresh median 935 ms |
| Back to Home | 61 | 53–74 | 20 | Verified card focus |

**First Collections group.** We made one extra read from the instrumented Alpha. It used the same signed-in member, folder, fields, sort, and nonrecursive endpoint as the full listing. The only change was the first approved group tag. Both replies went through the app’s local first-group rule. Every card, including its order and metadata, matched. Only the full list reached the screen or the cache in this trial.

| Stage | Full listing | First group |
| --- | ---: | ---: |
| Request began after press | 28 ms | 206 ms |
| Waiting for response headers after sending | 2,371 ms | 1,197 ms |
| Response size | 196,158 bytes | 2,008 bytes |
| Decoded after press | 2,925 ms | 1,412 ms |
| Elapsed request through decode | 2,897 ms | 1,206 ms |

Profile and folder checks remained in place. The full list was grouped at 2,937 ms, focus arrived at 3,113 ms, and marks and item counts were available at 9,689 ms. A faster small reply is a reason to test a first-group display. It cannot establish the time to usable focus on its own.

**Search.** For individual edits the remote driver replaced the field with successive prefixes. It waited 90 ms between edits, plus the time Android spent processing each change. It checked each prefix in the focused field. It also recorded the input method and edit time and matched the exact selectable title with a fresh movie match and visible library frame from that edit. The final-key clock excludes earlier typing. None of the prefixes started a separate search. Median time from the last edit to starting the lookup was 276 ms for ordinary typing and 104 ms for a whole-field replacement. The test covers three alternating titles. These numbers cannot predict a rare title or a server-only match.

**Launch.** Just after the device woke and Alpha installed, Android took 3,000 ms to the first frame. The app recorded shell setup at 105 ms, first pre-draw at 2,717 ms, profile request start at 2,935 ms, verification at 3,853 ms and card focus at 4,273 ms from activity creation. These intervals include a 2,612 ms gap before pre-draw. The trace did not identify its cause. The saved Home used the earlier three-row format on this launch. Its next successful write adopted the shorter opening section.

**Filters.** Each change retained toolbar focus. All 54 totals were correct for that session. The in-app check found a matching selectable card before draw in 14–35 ms. The external check includes the delay before Android reports the new total. Back to the Netflix tile took a median 47 ms across 11 presses.

### Larger Shield sample with ordinary typing and movie verification

The ThinkCentre installed optimized arm64 Alpha `8d86205a777471` (r3eopt, source tree `8a190250`) at 12:29 p.m. EST. Android reported a warm launch. What's New was dismissed before the navigation trials. The following measurements use this build only. The reference column uses the earlier combined Alpha with title status. Compilation settings, artwork and server response times varied. The differences describe these visits and cannot isolate a single code change.

Times are in milliseconds. Parentheses give the number of visits. The nearest-rank 95th percentile requires 50 observations. The [individual measurements](weaselplex-shield-followup-samples-2026-12-16.csv) and [request and drawing stages](weaselplex-shield-followup-stages-2026-12-16.csv) retain the order of observations for each build.

| Shield action | Previous median (n) | r3eopt median (n) | Range | 95th percentile |
| --- | ---: | ---: | ---: | ---: |
| Collections, first focused card | 3,330 (1) | 2,866 (1) | — | — |
| Collections, first focus after expiry | — | 2,777 (1) | — | — |
| Collections, cached card | 275 (3) | 60 (17) | 52–200 | — |
| Movies ↔ TV Shows | 426 (7) | 59 (51) | 46–90 | 79 |
| Movie details, Play focused on return | 359 (3) | 74 (50) | 60–97 | 88 |
| Movie details, fresh server confirmation | — | 329.5 (50) | 295–515 | 489 |
| Netflix, validated return | 1,690 (5) | 413 (10) | 384–796 | — |
| Netflix, type change | 127 (12) | 51.5 (54) | 42–100 | 66 |
| Search, whole field | 774.5 (6) | 415 (51) | 303–603 | 576 |
| Search, last key | — | 582 (51) | 479–1,002 | 733 |
| Requests, first cached entry | 227 (3) | 111.5 (10) | 100–228 | — |
| Requests, full history refresh | 981 (3) | 975.5 (10) | 927–1,121 | — |
| Back to Home | 98 (6) | 62 (29) | 44–85 | — |

**Home.** Android reported a 407 ms first frame. From activity creation, the profile request began at 103 ms and automatic sign-in passed its live checks at 932 ms. Saved Home data was ready at 1,012 ms and the first focused card was reported at 1,168 ms. The remaining saved rows arrived at 1,497 ms and the first poster at 1,703 ms. These clocks have different starting points. A warm activity creation cannot establish cold process performance.

**Collections.** Both uncached visits used the full query. The app recorded `collections_group_skipped` before either read completed. On the first visit the parent was verified at 214 ms, the list arrived at 2,690 ms and focus followed at 2,866 ms. The first-group implementation still required access to every folder. The skip marker alone cannot distinguish that check from other eligibility checks.

**Libraries and details.** The initial Movies and TV Shows entries took 645 and 565 ms. The 51 subsequent switches and 50 returns to a movie all met the 250 ms focus target. First entry to the movie took 515 ms. On a return, Play could receive focus before the latest reply arrived. Playback and edits still wait for the server. We did not start playback.

**Netflix.** The first visit took 434 ms to a selectable title. All 54 type changes used the verified list on the page. Each had a selectable card with the right title before draw, retained focus on the type control and displayed the correct total within 100 ms. The library held 1,741 movies and 558 shows. Detecting the card before draw took 15–32 ms. The external total check includes Android's reporting delay and does not require a downloaded poster.

**Search.** The driver sent 272 field edits for 102 completed queries. Exactly 102 searches started. No intermediate prefix started a search. Each result had a verified movie match, a library frame from that edit and a selectable card with the expected title. The median pause was 103 ms for a whole-field edit and 276 ms for the last individual key. Both modes had a median of five ID and term reads. Median ID reply sizes fell from 2,819.5 to 1,797 bytes for whole-field edits and from 2,798.5 to 1,812 bytes for individual keys compared with r3dopt. These trials used three alternating titles and the same member. Server time still varies, and ordinary typing finished only 18 ms below the 600 ms target at the median.

**Requests.** The first visible entry and a full reconciliation of request history have separate clocks. All ten visits had a matching start and successful completion for the full refresh. No request was submitted.

### Work completed by the first usable frame

The [per-action counters](weaselplex-shield-followup-work-2026-12-16.csv) pair each on-device action with the app trace that started between that input and the observed result, allowing for reporting delay. The movie confirmation rows use the app clock alone. The UI can take a little longer to report a title to Android accessibility. Each marker includes HTTP calls started during that action, bytes from finished response bodies, cancellations and reported frames over 33.33 ms so far. They can include concurrent background work. A zero byte count can mean that responses are still in flight. The heap measurement is the highest sampled managed heap use of the process through that marker, including objects from earlier actions.

| r3eopt marker | Observations | Median calls started | Median completed bytes | Frames over 33.33 ms in total | Highest sampled heap, KiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Collections, first focus | 1 | 3 | 192,797 | 2 | 32,434 |
| Collections, cached focus | 17 | 0 | 0 | 0 | 35,639 |
| Movies ↔ TV Shows focus | 51 | 0 | 0 | 0 | 42,206 |
| Play focus on return | 50 | 1 | 0 | 0 | 40,182 |
| Fresh movie confirmation on return | 50 | 1 | 7,468 | 50 | 40,246 |
| Netflix, selectable card on return | 10 | 4 | 934 | 6 | 76,137 |
| Netflix, type change | 54 | 0 | 0 | 0 | 75,475 |
| Search, whole-field result | 51 | 4 | 1,793 | 0 | 40,214 |
| Search, final-key result | 51 | 4 | 1,797 | 0 | 38,544 |
| Requests, first cached row | 10 | 3 | 0 | 0 | 74,823 |
| Requests, full sync | 10 | 4 | 132,247 | 19 | 75,352 |

The two movie rows cover the same visits. One slow frame was reported on every visit between the focus and confirmation markers. Frame metrics arrive asynchronously. The trace cannot identify the rendering operation involved. Comparing r3dopt and r3eopt, median server wait for those detail reads was 231 and 229.5 ms. The response body took 8.5 and 54 ms for different films. That difference accounts for most of the increase in time to verification. It remains important to measure Play focus and server confirmation separately.

The first two type switches started one background title-status lookup each. All 54 applied the selection locally. The remaining 52 started no calls through the card marker. Cancellations through the reported markers were limited to two during whole-field Search and five by the end of Requests sync. Those counts exclude work after the marker.

## What the interrupted trace tells us

These are diagnostic intervals from a single interrupted session. Android classified the launch as warm. The process had existed for about 41 seconds before the activity started. Its time since process creation is unsuitable for a cold-start comparison.

* Activity initialization through injection took about 501 ms. Starting local preferences and the database during this stage can overlap the later wait for the saved session.
* The profile request spent 666 ms before sending headers, 277 ms waiting for the response headers and 2 ms receiving the body. The next instrumentation breaks out DNS and TLS time on supported clients.
* Reading saved Home took 39 ms. Decoding took another 849 ms, ending 625 ms after the preferences were ready. The older layout was ineligible for display, so live data supplied that first screen.
* Existing proxy records from the previous successful run put the first grouped Collections response at 2.472 seconds for 195,379 bytes. The separate status response took 7.434 seconds for 54,912 bytes. Three later grouped requests ended when the client disconnected. These are server-side observations and can overlap UI work.
* During the previous successful Search run, the first movie, episode and series text searches took 1,148, 1,395 and 1,833 ms at the proxy. Seven successful lookups by title ID later in that run took 120, 195, 126, 192, 202, 193 and 125 ms. These were different requests. This is why the next build prepares the saved title index before the first search. A corrected or repeated search still needs current permission checks.

## Changes tested on the Shield

* Home opens preferences and the database alongside activity setup. It checks the current session and policy before showing saved adult rows. The checksummed file stores the first populated title row and adjacent service tiles together. This lets Down reach Streaming Services as soon as Continue Watching gets focus. Later rows fill only positions still waiting for content. Earlier three-row files keep their split until the next successful save. The `home_cache_legacy` marker identifies a still older, unpartitioned file that requires a full read. Stable version changes and policy changes invalidate the saved copy.
* Collections requests can overlap the folder check when the drawer has a matching entry. A mismatched request or changed session discards the early answer. Counts, favorites and watched marks can appear after the posters.
* A streaming tile verifies its ID and service tag together. A successful empty response gets one check against the original tagged row. The membership request asks for one item and the permitted total with images and user data disabled. If the returned title is missing from the saved list, the page discards the list even at the same total. Swaps elsewhere and changes in order can still escape this check.
* Adult New, Popular, Trending and Top 10 buttons can reuse complete, current lists. Type filtering happens before the Top 10 limit. A filter change or a quick return can join work already underway. A mismatched count after leaving the page does not start another full fetch.
* The app still builds all streaming cards and their badges in server order. It prepares the dates and quick details of the first 24 movies and first 24 shows in the background. Other movie and series cards compute those details on first use, including on other screens. A new copy after a status edit computes its own details. The cost of first focus deep in a list needs a TV check.
* After an eligible adult Home refresh, the app can read one saved Search index up to 4 MiB on a background thread. This preparation makes no server calls. Search ranks it during the typing pause and checks the results with the server before publishing them. Single-type movie and series requests ask for primary artwork only and omit the unused sort name. Other types and mixed searches keep their existing fields.
* Once an adult Home finishes refreshing, pausing on a streaming tile for 650 ms can prepare a single saved list of up to 4 MiB. The private copy expires after eight seconds or a profile change. This uses local storage only. An open still checks the service tag and membership. The app checks the file identity before and after validation to handle a concurrent replacement. The background refresh of missing service lists yields to page loads and stops on its first error. A normal page open can still fetch a missing list during the 30-minute background cooldown.
* Search could keep posting scroll attempts to the main thread while its tab row was hidden. A Robolectric run stopped progressing in this loop. The tab row now remembers only the latest requested selection and scrolls after the row is laid out.
* The profile chooser stops animating hidden progress indicators. Focus observers in Search, Settings, Collections, series details and the debug overlay now follow window attachment. That lets closed views release their listeners, including when Android detaches the view before fragment teardown.
* The Help tour creates its controls when it opens. Version checks for What's New run off the main thread. Requests creates grids only for result types with cards and reuses parsed timestamps while sorting the activity list.
* Submitting the same successful Requests search within 30 seconds on the same page can use the displayed results without another lookup. Leaving the page, changing clients, an error or a cleared query prevents reuse. A reconnect during a search offers Retry and discards the old answer. Releasing the submit key leaves the keyboard closed, and deliberately editing again cancels the waiting focus change.
* Switching profiles can cancel an old Requests connection during setup or while reading the reply. Sign-in retry deadlines stay in place. A timeout can still occur if the service is slow to answer.
* A Requests connection failure no longer rebuilds the menu when Requests was already unavailable. The first foreground history refresh covers wakeups already queued before it starts. A later signal still refreshes the history.
* A new Next Up cleanup job waits at least 15 seconds before scanning dismissed series. Continue Watching still reads dismissals when it loads. A profile rename no longer restarts the four-hour schedule. Repeated short sessions can postpone a cleanup. The worker checks the server, member and session again while reading preferences and before saving a change.
* Search writes a replacement index to a temporary file and checks the session and index again before renaming it. Readers can keep using the previous complete file during a refresh. A later successful refresh removes abandoned temporary index files older than a day.
* A poster now creates its fallback, favorite, progress bar and individual badges only when it needs them. A recycled card can reuse those views. The current request owns image errors so a late reply cannot replace another title's artwork.
* The drawer can retain one eligible adult library page for up to 30 seconds after hiding it. The page must be under 90 seconds old. Data over 30 seconds old is rechecked on return. Collections also requires the unfiltered top position and a successful status pass. Movie details can show a previously verified header for up to 30 seconds while the current read runs. Another device's changes may take a moment to appear. Play waits for the current response, track choice and pending edits. A second Watched or Favorite press that asks for the same state while the first is pending does not reverse the first change.
* Pending Home and Recommended rows reserve poster space without creating fake focus targets. Once the title is known, its own blurred image can fill that space until the poster arrives. Full-screen rotating loading artwork stays removed.

## Work measured inside the app

The final optimized Alpha source at tree `a4b98234` passed **801 tests** in 91 Weaselfin debug classes. One test for the disabled ungated restore path was skipped. No tests failed or errored. The 33 benchmark harness checks and six offline membership checks also passed. These results include the new tests for adults with access to selected libraries.

The expanded Weaselfin debug navigation suite at tree `871730f6` ran 91 test classes on the worker, including the merged title-status features. Of 800 tests, **799 passed** with no failures or errors. The one skipped test exercises ungated profile restoration, which this flavor disables. The same command passed all 33 benchmark harness tests and all six offline membership checks. That tree differs from the installed r3eopt source only in the separate benchmark driver, Python runner, its tests and its runbook.

The poster tests ran each case with both eager and deferred construction. A new card with an ordinary poster and no badges created one child view instead of 15. With a type badge it created seven. With just a favorite or progress indicator it created three. These are view counts per card, including nested views. Recycled cards keep their previously created parts. While waiting for a service page, the app can create the usual type badges when the main thread is idle.

The following rows measure individual operations on the host JVM at tree `35c07f13`. Each time is the median in milliseconds, with the full observed range in parentheses. The tests check the resulting data and log elapsed times. They impose no timing threshold. [Raw nanosecond observations](weaselplex-worker-samples-2026-12-16.csv)

| Operation | Earlier method | Revised method | Pairs faster |
| --- | ---: | ---: | ---: |
| Home, bytes to opening rows | 19.22 (15.37–24.61) | 6.79 (5.12–56.01) | 11 of 12 |
| Home, bytes to all rows | 19.22 (15.37–24.61) | 17.48 (13.30–67.80) | 8 of 12 |
| Group 2,300 collections | 28.82 (23.94–56.37) | 2.73 (2.21–8.60) | 10 of 10 |
| Prepare 2,296 streaming cards | 8.64 (6.70–9.28) | 2.03 (1.65–2.55) | 10 of 10 |
| Select Movies, Shows and All from memory, combined | 2.14 (1.64–4.80) | 0.83 (0.70–2.72) | 9 of 10 |

The Home fixture has eight rows of 25 titles. The complete legacy decode ran first in each trial. A prototype that scans the old file and a partitioned file then ran in alternating order. The prototype took 9.36 ms to open and 26.80 ms to finish. The partitioned file saved the first three populated rows separately within the same file, increasing its size from 199,131 to 199,699 bytes. One slow iteration raised both maxima. There are too few observations for a tail-latency conclusion.

The grouping test starts with the same ordered data in both cases. The card test compares computing details for every item against doing so for the first 24 movies and 24 shows. It excludes positive runtimes that would require Android resources. The selection test uses one in-memory list, 1,737 movies and 559 shows. It checks every selected ID in order and makes no further membership requests. These measurements exclude drawing, remote input and network waits. The process ran alongside an idle software emulator. Each pair shares the same worker and synthetic data.

To reproduce the historical samples, run `./scripts/test-navigation.sh` at commit `37acd3fd` and inspect the `home_decode_ns`, `collections_grouping`, `streaming_cards` and `warm_types` records in `app/build/test-results/testWeaselfinDebugUnitTest`.

## Reading saved streaming lists

**Keep the current file reader.** In a local JVM test on tree `c1b340c5`, decoding JSON took most of the time. The test used the actual saved-list serializer, 2,296 mixed titles, and a 2,647,615-byte file. It checked every returned title in order, including image fields, status and card details. We rotated all six reader orders twice after an initial observation and five warmups. The machine had just written the file, so the results describe a warm file on this worker.

| Reader | Read and convert text | Decode | Prepare cards | Total | Faster than current |
| --- | ---: | ---: | ---: | ---: | ---: |
| Current text reader | 6.73 | 51.92 | 2.26 | 64.71 | — |
| Pre-sized byte array | 3.98 | 66.52 | 2.31 | 74.59 | 4 of 12 |
| Decode from stream | Included in decode | 71.75 | 2.63 | 74.38 | 5 of 12 |

Each cell is a median in milliseconds. The separate stage medians need not sum to the median total. Individual totals ranged from about 50 to 212 ms. Changing how the app reads bytes alone showed no reliable benefit. A memory hit skips this read altogether. [Individual observations](weaselplex-streaming-read-samples-2026-12-16.csv)

### Does splitting the file help?

A separate test used the same titles and serializer. A 16-byte header contained a format marker, checksum, split offset and item total. Two JSON documents then held consecutive halves of the list. The split file was 64 bytes larger. The serial and parallel readers validated the same bytes, joined both ordered lists and built the cards once. Every run checked the item fields, order, badges and headers. It also rejected missing, corrupt, inconsistent and wrong-profile data.

We ran three fresh JVMs with each CPU affinity setting, alternating one and two assigned processors. Each process used the same two-thread pool for parallel reads, two JVM processors, 1 GiB heap and 12 measured trials after six preliminary runs. Each row gives medians from 36 samples per reader. Times are in milliseconds.

| Assigned CPUs | Plain file | Split, serial | Split, parallel | Parallel faster than serial | Thread CPU, plain → parallel | Encode and write, plain → split |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [One](weaselplex-streaming-partition-pairs-1cpu-2026-12-16.csv) | 51.28 | 41.90 | 42.57 | 18 of 36 | 39.57 → 40.52 | 28.99 → 28.85 |
| [Two](weaselplex-streaming-partition-pairs-2cpu-2026-12-16.csv) | 51.18 | 45.97 | 41.37 | 23 of 36 | 41.92 → 50.65 | 28.89 → 29.57 |

Two threads reduced the median wall time on two CPUs and cost extra CPU time. The median of paired differences between parallel and serial split reads was 3.69 ms faster with two CPUs. With one CPU, each approach won half the trials. The CPU column excludes the JVM compiler and garbage collector. These trials cover saved files only. An unchanged streaming page returning from memory skips this decoding step. The experiment leaves the current streaming disk format in place while we measure the cost of opening pages.

## Isolated Android checks

The optimized benchmark APK from tree `35c07f13` (SHA-256 prefix `e3a6e17edd15`) restored a saved adult Home, rechecked the profile and focused a real card with zero new media sign-ins. Movies, TV Shows and Collections each passed the direct entry, Back and reopen checks. These functional checks used a local Android 11 x86-64 software emulator with synthetic media and Requests services. They produce no accepted timing samples.

The first streaming check rendered real titles, but the timing code looked for focus on the card's outer layout. Only the child frame accepts focus. We stopped and excluded that attempt. The revised check requires an attached, enabled, clickable and visible card frame with a matching item. A Robolectric test exercises that check with a real grid.

The optimized APK from tree `12c90dbb` (SHA-256 prefix `90759e3e9039`) then passed these functional checks.

* Reopening Netflix made one validation and used the in-memory list. The full visit pair made one request for all members. The first published IDs matched all 2,296 expected titles in order.
* Movies, Shows and All displayed the corresponding 1,737, 559 and 2,296 titles. A later review identified an ambiguity when the first poster stays the same. Before comparing elapsed times we added a check for the new list size, positive alpha through the card's ancestors and the new grid binding.
* Selecting Movies and TV Shows from the drawer, changing libraries and selecting the original one again focused a real card. Collections opened from the menu and returned via Home with a focused card. Movie Play gained focus and the fresh details read finished.
* A saved search index survived process restart. The match and no-match cases reached the corresponding states. The Requests queue reached its empty state and completed the status refresh.
* A restricted profile restored with a focused card. A separate trial selected the saved child tile after preparing both profiles. Neither restore signed in again or attempted a Requests connection.
* With no disk cache the saved adult account restored, verified and focused a real card.

An initial timed Requests smoke check on this intermediate build confirmed Android reported a first frame and the driver verified the empty queue. It has a different APK hash from the paired builds and stays out of all comparisons.

### What the first filter trace exposed

One pilot on tree `b35dcd38` (APK hash prefix `ec278d1f533e`) verified the first selectable frame against the expected title and list length. In that software emulator, the first validation on return began 2,122 ms after opening Netflix. The Movies press went back through the list service despite the page having just loaded. Shows and All submitted their lists in 11 and 13 ms, then took another 894 and 1,122 ms to reach a selectable frame. This one diagnostic run is excluded from the comparison. It tells us which steps to investigate on the Shield.

A deliberate tile click can now start the same validation the page will claim. Merely resting on a tile still sends no requests. A page loaded behind another title rechecks watched status on return. The grid reuses matching text styles, updates captions and badges when needed, and can replace the first title from the toolbar without a full adapter reset when the grid is settled at the top.

## Collections experiment on an isolated server

The first request now gets artwork metadata, groups and titles. The second request gets item counts alongside watched and favorite marks. On a cold visit the counts can appear after the cards. A repeat visit can keep the confirmed counts until the next answer arrives.

We compared the two layouts on a local Jellyfin 10.11.5 server limited to one CPU. Each row is the median of ten paired visits per layout after a warmup. We alternated which went first. The two phases run in sequence. Each total is the median of the paired phase sums. All times are in milliseconds.

| Query and viewer | First list before → after | Status before → after | Both before → after |
| --- | ---: | ---: | ---: |
| Direct folder, 40 collections and 800 permitted links | 16.8 → 6.7 | 21.5 → 29.7 | 39.9 → 40.6 |
| Direct folder, restricted to 32 and 441 links | 14.1 → 6.5 | 18.9 → 27.1 | 33.9 → 34.0 |
| Recursive BoxSet, 40 collections and 800 permitted links | 683.2 → 13.8 | 851.7 → 921.4 | 1,541.8 → 937.6 |
| Recursive BoxSet, restricted to 32 and 441 links | 424.9 → 13.3 | 585.9 → 547.9 | 1,003.5 → 562.8 |

Every measured visit returned the expected IDs, order, metadata, permitted counts and marks. The two layouts moved exactly the same total bytes within each pair. The first list arrived earlier across the four cases. The direct folder request shifted almost all the saved time to the second request.

**These controls cannot predict the live Shield time.** The exact typed, nonrecursive query returned four library roots on the stock server. We rejected both viewers' probes. The production build had returned 693 collections for this query. Our controls either removed the type restriction or allowed recursion, while keeping the parent. Neither measures TV decoding, rendering, title focus or the network trip through NC1.

Reproduce with `python3 -I scripts/bench-jellyfin-collections-folder.py --samples 10`. [Experiment code](../scripts/bench-jellyfin-collections-folder.py) · [Raw observations](weaselplex-collections-query-samples-2026-12-16.csv), with round 0 for warmup. The server CPU reading has 10 ms resolution. [Streaming query findings](weaselplex-jellyfin-fast.md) cover a different workload.

### A smaller first group

The [isolated first-group experiment](weaselplex-jellyfin-first-group.md) compared the approved first group with the same list request plus one tag. The server returned three extra collections in the edge-case fixtures. Applying the app’s first-group rule restored exact order, metadata and visibility. The smaller response reduced transfer by 72–74% on the standard fixture. It arrived sooner in six of twelve pairs on each profile. This alone does not establish a latency gain.

## Search index experiment

Rebuilding the search keys and word offsets from 20,000 in-memory titles took **46.92 ms before and 6.42 ms after** at the median. The candidate uses a single pass for ASCII titles and retains Unicode normalization for other titles. The fixture mixes mostly ASCII titles with accented names. Every search key, word boundary, exact match and typo match agreed, including the order of results for each type. Queries covered spelling corrections, a repeat, an accent, a miss and a blank field.

This experiment excludes file I/O, JSON parsing, server checks and Android views. The ranking algorithm itself is shared across these two versions. Differences in the ranking-only samples do not establish a new gain. We used a single pinned CPU on the shared worker, one JVM, eight warmup pairs and ten measured pairs, alternating which implementation ran first. [Individual observations and source IDs](weaselplex-search-samples-2026-12-16.csv) · [Comparison script](../scripts/bench-fuzzy-rank.py)

The earlier combined build used source blob `d5fdb4b1` in locally recorded tree `c4ac6343`. The new blob is `00df5482`. With that tree available, run `python3 -B scripts/bench-fuzzy-rank.py --baseline c4ac6343 --csv samples.csv`. The script's default baseline predates the combined build and answers a different question.

## Concurrent streaming requests

Two independent runs on a one-CPU Jellyfin 10.11.5 fixture each used 16 tagged services, 2,296 titles and an item cache of 50,000. The capacity matches the current server setting. We made no live configuration changes. Each open sent two requests together. The baseline asked for the tagged row and a zero-limit count. The candidate added the selected collection ID to the row query and requested a single unsorted member with the count. Both used the same parent, viewer and type filters.

| Viewer | Eligible titles | First run, before → after | Independent repeat, before → after |
| --- | ---: | ---: | ---: |
| Ordinary | 2,296 | 105.5 → 96.1 ms | 96.7 → 100.8 ms |
| Restricted | 1,862 | 97.2 → 97.4 ms | 100.4 → 102.4 ms |

Each cell compares medians from ten alternating pairs. The clock covers dispatch through both decoded replies in the host driver, including its pipes to the isolated container. The repeat ran without an Android build. Both sessions had the same header data for the selected service, correct viewer totals and a permitted title in the one-item result. All 160 measured HTTP calls across both sessions succeeded.

The two uncompressed response bodies fell from **9,310 to 1,001 bytes** per open. The header fell from 9,259 to 614 bytes. On this server the count response grew from 51 to 387 bytes. Older live zero-limit checks returned 167–172 KB. These results show smaller responses on this fixture. There was no consistent reduction in elapsed time across both runs. The first ordinary open after restart took 3.08–3.29 seconds. It always used the candidate first, so the two cold starts cannot establish a before-and-after result.

An earlier attempt failed its first membership assertion and produced no accepted pairs. It did not report which field was wrong. We added checks immediately after creating membership and after writing service tags. Both new fixtures returned 2,296 at both checkpoints. Neither reproduced the mismatch. Pair zero is a warmup for each viewer in each batch. [Individual observations](weaselplex-service-open-samples-2026-12-16.csv) · [Experiment](../scripts/bench-jellyfin-fast.py). Run `python3 -I scripts/bench-jellyfin-fast.py --open-pairs --samples 10` twice for two independent fixtures.
