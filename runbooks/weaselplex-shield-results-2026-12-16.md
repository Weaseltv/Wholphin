# WeaselPlex on the household Shield

December 16, 2026 UTC (December 15 Eastern) · [Individual samples](weaselplex-shield-samples-2026-12-16.csv) · [Netflix timings by visit](weaselplex-shield-paired-2026-12-16.csv) · [Targets](weaselplex-navigation-performance.md)

**Recommendation.** Continue with first library focus, Home startup and streaming-service validation. Collections improved on its first visit and Search returned matches sooner at the median. Most repeat actions changed by only tens of milliseconds. No overall speedup percentage is warranted.

**Installed build.** The Shield now has the combined arm64 WeaselPlex Alpha `1.2.55-4-gfb7b8a15-alpha`. It includes the merged title-status changes through `fb7b8a15` and the navigation work in this checkout. We installed it in place over the home network from the ThinkCentre. A real search in Requests showed both Request Movies and Request Series with AVAILABLE and REQUEST badges. This checks the result rows and those two badges. No test item was made to enter a download state. We left the Shield at the launcher. No data was cleared, requests submitted, playback started, server settings changed or public release published.

## How to read the results

All times are milliseconds. Each cell gives the **median (successful observations)**. A dash means no matching measurement or no valid comparison. The change column compares the combined build with December 13. The interactive checks used Android UI Automator on the Shield. The title and filter tests include the time to send a key or edit and observe the changed screen. A matching card had to be visible, clickable and focusable. A focus check required a particular control or title to actually hold focus.

- **Dec 13** is the previous navigation Alpha measured before the recent optimization pass. We reused the retained Shield recordings. The older stock build's Netflix attempts failed during a service outage and supply no baseline. Its two retained starts reported 2,930 ms to first frame and approximately 5,587 ms to Home focus with a different focus marker.
- **Dec 16 nav** is the exact navigation APK built on December 15 from `fd26406d` plus the working changes. A later title-status APK had replaced it before the test, so we reinstalled it for this pass.
- **Dec 16 combined** is the installed version. The title-status changes were already merged upstream. We integrated them here, preserved query and focus checks on the new request rows and tried to keep the loading view focused until the first Recommended card was attached. That last change did not fix initial library focus.
- One cold launch per installed build, followed by navigation in that process. No cold-start loop. The service checks recorded no HTTP 429, authentication or connection failures during these passes. No failed focus checks are counted as successful timings. The order, network load, cached images and server state were uncontrolled. Small samples support comparisons of these observations only. They cannot establish a reliable 95th percentile.

| Shield action | Dec 13 | Dec 16 nav | Dec 16 combined | Change vs. Dec 13 |
| --- |  ---: | ---: | ---: | ---: |
| Android first frame | 922 (2) | 3,194 (1) | 2,982 (1) | — |
| Home title focused | 3,289.5 (2) | 6,933 (1) | 6,588 (1) | — |
| First Home poster | 3,348 (2) | 7,275 (1) | 6,613 (1) | — |
| Initial Home posters ready | 3,383.5 (2) | 7,640 (1) | 6,724 (1) | — |
| Initial Collections focus | 5,006 (1) | 3,814 (1) | 3,330 (1) | 1,676 faster |
| First Collections poster | 5,253 (1) | 3,871 (1) | 3,371 (1) | 1,882 faster |
| Initial Collections posters ready | 5,703 (1) | 3,887 (1) | 3,405 (1) | 2,298 faster |
| Collections card on return | 288 (3) | 284 (3) | 275 (3) | 13 faster |
| First Collections poster on return | 232 (3) | 225 (3) | 214 (3) | 18 faster |
| Collections focus on return | — | 260 (3) | 245 (3) | — |
| First Netflix visit | — | 2,928 (1) | 2,619 (1) | — |
| First Netflix count | — | 1,763 (1) | 1,724 (1) | — |
| Netflix controls on return | 161 (5) | 164 (5) | 165 (5) | 4 slower |
| Netflix selectable title on return | 1,721 (5) | 1,953 (5) | 1,690 (5) | 31 faster |
| Netflix count on return | 1,447 (3) | 1,736 (5) | 1,352 (5) | 95 faster |
| Back to Netflix tile | 73 (5) | 70 (5) | 61 (5) | 12 faster |
| Netflix filter change | 114.5 (12) | 117.5 (12) | 127 (12) | 12.5 slower |
| Filter to Movies | 98.5 (4) | 111 (4) | 120 (4) | 21.5 slower |
| Filter to Shows | 125.5 (4) | 126.5 (4) | 130 (4) | 4.5 slower |
| Filter to All | 105 (4) | 117.5 (4) | 128.5 (4) | 23.5 slower |
| Search feedback | 318.5 (6) | 314 (6) | 310 (6) | 8.5 faster |
| Search to matching card | 864 (6) | 847.5 (6) | 774.5 (6) | 89.5 faster |
| Movies ↔ TV Shows, warm | 416 (7) | 390 (7) | 426 (7) | 10 slower |
| Movie details, first visit | — | 464 (1) | 474 (1) | — |
| Movie details, return to Play focus | 454 (3) | 380 (3) | 359 (3) | 95 faster |
| Same movie as Dec 13 via Search | — | — | 369 (3) | — |
| Requests, first cached entry | 208 (3) | 217 (3) | 227 (3) | 19 slower |
| Requests, full refresh | 1,035 (3) | 1,033 (3) | 981 (3) | 54 faster |
| Back to Home card | 93 (7) | 96 (6) | 98 (6) | 5 slower |

## What the viewer will notice

### Startup and returning to Home

Both new launches were first opens after changing versions. Each showed What’s New. Neither reported the saved Home marker. The [layout key](../app/src/main/java/com/github/damontecres/wholphin/services/SavedHome.kt) includes the app version, so the previous build’s saved Home cannot satisfy it. The December 13 launches did show saved Home. The measured 6.59 seconds on the combined build includes startup and ends at the first focused card. It excludes time dismissing the dialog. A like-for-like saved-Home cold launch remains unmeasured.

In a separate return from the Shield launcher with the same process running, Android reported a hot launch of **105 ms**. A Home card was still focused when checked. That 105 ms measures the activity returning to the screen. Back from another WeaselPlex page took a median **98 ms** to a selectable Home card.

### Collections and library focus

The first Collections focus fell from 5,006 to 3,330 ms in one observation per build, still over the 1,500 ms goal. The combined build focused the intended first collection on all three revisits. The earlier run selected the Name control twice. The revisit comparison uses the first selectable card because the older run did not always focus it.

Movies and TV Shows each failed the first-entry focus check on both new builds. On the combined build the first posters drew after 663 and 550 ms, respectively. Focus was still on Recommended after nine seconds. A Down press focused a title in 73 and 64 ms. The nine-second deadlines and the time an operator waited before pressing Down are excluded from the warm switch results. All seven warm switches on each build found a focused title. A further Movies visit on the combined build after the 30-second reuse window focused a card in 385 ms by the app marker.

The details test waited for Play to take focus and backed out without pressing it. The first title in Movies changed since December 13. Returning to that title took a median 359 ms. We also opened the earlier title, *Elf*, from Search and measured three revisits at 363, 369 and 386 ms. The earlier 454 ms used *Elf* from Movies. These two comparisons hold either the source page or the title constant.

### Netflix, filters, Search and Requests

- Five repeat Netflix opens per build used the same title and 2,296-member list. On the combined build the controls appeared in 165 ms at the median. A selectable title took 1,690 ms, ranging from 1,551 to 2,297 ms. The membership count alone took a median 1,352 ms. It runs during loading. Adding the two times would double count the wait.
- On four combined-build visits a selectable title followed the count reply by 183–241 ms. On the slowest visit this gap was 1,014 ms even though the count finished in 1,236 ms. The records cannot distinguish the header check, binding, rendering and observation delay within that gap. The simultaneous timestamps for three earlier visits show 180–217 ms after validation.
- Each complete Movies → Shows → All cycle returned 1,737, 559 and 2,296 titles. The combined build delivered zero of 12 changes within 100 ms. December 13 delivered four. Back restored focus to Netflix on every timed reopen.
- Search used Jaws, Shrek and Dune twice each. The combined median was 774.5 ms and the slowest was 1,594 ms, down from 864 and 3,224 ms in the earlier six edits. The median remains above the 600 ms target. These results include the typing delay.
- Requests timed the first visible existing entry and the completion of the same 49-row status refresh. The queue stayed usable during refresh. Initial preparation and the subsequent badge check are separate from the three paired revisits.

## Test notes

The first launch of the test utility on the navigation APK failed before any input because the Shield lacks a legacy reporting class. Using its simple output mode resolved that. One preparation check expected Netflix directly after Back from Collections. Home had restored the first Continue Watching card instead. The subsequent paired tests checked the actually visible Home title. Neither preparation attempt contributed a time.

No production timing loop, app reinstall for a failed service call or user-profile change was used. The [earlier laboratory report](weaselplex-navigation-results-2026-12-15.md) covers a different environment. Its JVM and loopback numbers are kept separate from these TV measurements.
