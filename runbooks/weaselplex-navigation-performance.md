# WeaselPlex Android TV · Navigation performance implementation plan

**Planned December 14, 2026 · [Alpha implementation, measurements and remaining limitations](weaselplex-navigation-results-2026-12-15.md)**

**Start with streaming-service lists and Home.** Every measured Netflix open waited at least 1.58 seconds for a selectable title. Home needed another 2.37 seconds after Android drew the first frame. The first visible Home posters finished only 86–102 ms after focus. The largest opportunity is getting a usable title on screen sooner.

Keep navigation and Back responsive throughout. Keep the blurred poster previews in their slots, make only real titles selectable, and preserve focus when data or artwork arrives. Full-screen loading artwork stays out.

## Proposed acceptance targets

Measure from the viewer’s action. A visible header, a loading shape and a selectable title are separate events. These goals are proposed targets for the next pass. The observations are from the December 13 Shield run, before the subsequent Requests retry fix.

| Path | Observed | Proposed result |
| --- | --- | --- |
| Process launch with saved Home and automatic profile restoration | About 3.29 s to focus, 2 starts | Median under 2 s to a usable title. Keep first frame under 1 s. |
| Saved streaming list, membership unchanged | 1.72 s to a selectable Netflix title, 5 opens | Median under 500 ms including validation. Track changed and uncached lists separately. |
| First Collections visit | 5.01 s to focus, 5.25 s to first poster, 1 visit | Reproduce first. Aim for median under 1.5 s to the first usable card. |
| Cached Collections, Movies ↔ TV Shows, movie details | 288 ms to a Collections card, 416 ms to library focus, 454 ms to Play focus | First reach median under 250 ms per route. Then aim for 95% within 250 ms. |
| Typed search | 864 ms median, 3.22 s slowest, 6 edits | Median under 600 ms to a verified match. Aim for the 95th percentile under 1.5 s. |
| Netflix type filters | 115 ms median, 4 of 12 within 100 ms | Aim for 95% within 100 ms with correct titles, counts and focus. |

Treat the earlier results as direction for investigation. The previous build’s release dialog followed initial focus, the two builds used different focus markers, and the outage invalidated the old Netflix attempts. There is no defensible overall speedup percentage.

## 1. Establish a repeatable baseline

- Freeze the current combined navigation Alpha, including the Requests cooldown fix. Give the baseline and each candidate the same timing markers, build settings, catalogue, profile, artwork state and network conditions. Keep setup dialogs out of measured runs.
- Extend `NavTiming` and `HomeTiming` to link one action to its first frame, verified profile, cache read, server response, list construction, first bound card, usable focus and first visible posters. Record overlapping work on one timeline. Count requests, bytes, cancellations, frame stalls and peak memory. Use anonymous run IDs and omit account details, credentials and search text.
- Extend `scripts/benchmark-startup.py` and the separate benchmark package beyond the signed-out chooser. Exercise the normal sign-in and restore paths against local synthetic media and Requests responses. Include adult, restricted and switched profiles, a large service list, saved Home, changed membership, empty results and slow responses. Keep loopback-only routing, disabled backups and updates, and emulator-only launches.
- Use a controlled Jellyfin test instance with representative data for actual query-cost experiments. Fixed response delays test app behavior but cannot prove a server speedup. This worker has no hardware virtualization device exposed. Verify emulator feasibility here and keep any software-emulated timings separate from Shield results. JVM tests can check ordering, cancellation and request counts independently.
- Compare empty cache, saved disk state and warm memory separately. Use short alternating batches with at least 10 successful samples per route and state for screening. Report individual times, median, range, sample count and failures. Collect at least 50 successful observations for a 95th-percentile decision. Stop a batch at the first 429, authentication failure or connection error. Exercise these error cases separately in isolated tests.

**Deliverable** — A reproducible baseline and a breakdown of the slowest step on each route. Follow the [paced Alpha procedure](weaselplex-alpha.md#paced-shield-cold-starts) for requested Shield measurements. Keep synthetic fixture results separate.

## 2. Make streaming-service lists usable sooner

**Android work** — `StreamingQuickListService.opening`, `isCurrent`, `fetchAndSave` and `CollectionViewModel.updateData`.

The Alpha already reads a saved list alongside metadata and membership checks. Netflix controls appeared in 161 ms, while the member count alone took a median 1.45 s in three recorded requests. Those times overlap.

1. Measure queueing, the count query, local decoding, profile filtering and grid binding separately. Make a foreground open join matching work already in progress. Cancel superseded work that has no remaining consumer. Avoid a check for every tile crossed with the remote.
2. Compare the current count query with a cheaper equivalent on the test server. Split the time between Jellyfin processing, the network path through NC1 and work on the TV. Check identical visibility and results. If the query still consumes most of the 500 ms budget, prototype a server-provided revision for the saved list. This is a proposed capability. First establish where the media server can supply a reliable change signal.
3. Verify that the server can reliably identify membership, ordering and access changes without rebuilding the full list on every open. Scope a revision to the signed-in member, collection, visibility rules and ordering. A one-for-one title swap must change it even when the count is identical. If changes cannot be detected reliably, keep the current validation path.
4. On a confirmed match, use the local list. On a change, return the first permitted titles and counts together if feasible, then complete the same revision in the background. Until complete, preserve accurate filtering and sorting through the existing full-list path. Discard obsolete responses. Keep the single bulk fetch available to avoid repeated scans of the same collection.
5. Enable the new check only on supported servers. Avoid a second check during ordinary opens. Keep the current count path for unsupported servers, the existing profile restrictions, and separate handling for unavailable service versus denied access. Never display a known-mismatched list or use an authorization failure as proof of freshness.

**Decision** — Adopt the server change only if it reduces end-to-end time with correct membership, bounded server work and no additional steady-state requests. Compare unchanged, added, removed, swapped and newly restricted titles. Test a profile switch during an in-flight load.

## 3. Get Home ready in under two seconds

**Android work** — `ServerRepository.switchUser`, `HomeSettingsService.fixedHome`, `SavedHome.read`, `HomeViewModel.showSavedHome` and `HomeRowsView`.

- Trace the 2.61 s to saved data and the following 0.68 s to focus separately. Distinguish automatic restoration, profile selection and a genuinely empty cache. Reaching two seconds requires recovering about 1.29 s across those steps.
- Profile details and public server information already load together, but entry awaits both. If public metadata delays entry, defer only optional name or version refresh on a known compatible server. Keep the active profile, PIN, compatibility, access and parental checks required for entry.
- Once the session is verified, overlap independent settings and disk reads. Measure whether decoding a compact first row before the remaining rows pays for the extra storage complexity. Match server, profile, layout, preferences and freshness before drawing. Discard stale work when the active session changes. Keep adult snapshots unavailable to restricted or unknown profiles.
- Bind the first permitted row, give its real card focus once laid out and defer below-screen work that competes with it. Do not steal focus if the user has already moved. Preserve the current progressive path when no saved Home is available. Keep Requests sign-in, prefetch and background refresh independent of Home readiness.

**Check** — Include a corrupt or expired snapshot, empty Continue Watching, profile changes during decoding, slow Requests, and a row that disappears during refresh. A fast frame with no usable focus fails the check.

## 4. Fix first Collections load and predictable focus

**Android work** — `CollectionFolderViewModel.loadCollections`, `CollectionGroups`, `CollectionFolderContentView.bindItems` and `NavHost.focusTop`.

- Reproduce the single slow visit. Measure parent metadata, the all-collections query, grouping, card construction and first layout. The current code already displays the grouped list before the separate watched and favorite status pass. Keep that behavior.
- If the query dominates, test a smaller first response containing only fields needed for correct grouping, display and navigation. Preserve approved order, explicit user sort and all groups. A partial unsorted page cannot establish the first group. If local processing dominates, reuse the index and update only changed cards.
- The current grouped cache is in memory for 90 seconds. If repeated process starts show a clear benefit, trial a bounded, versioned adult index on disk. Validate ownership and access before showing it. Invalidate on library, permission, filter, sort or profile changes. Keep restricted and unknown sessions on their fresh checked path.
- On deliberate entry, request focus only once the intended child is attached. On Back, restore by stable item ID. If removed, choose the nearest remaining card. Preserve deliberate toolbar and filter focus and cancel pending focus when leaving the page. The Name control took focus on two of three observed revisits.

**Check** — Confirm correct group order and focused identity across first entry, return, deletion, empty groups and rapid Back. Time initial and repeat visits separately.

## 5. Reduce search outliers and finish page switching

**Search** — The same query took 692 ms and 3,224 ms. Keep the existing 275 ms typing delay for ordinary queries while tracing input, index readiness, ranking, per-type lookups, server search and rendering in `SearchViewModel` and `SearchForViewModel`. Reuse identical in-flight lookups, bound concurrent work and cancel superseded edits. Publish the first permitted match promptly. Only the current query and profile may update the result list. Preserve focus when later matches merge. Compare repeated and distinct queries, corrections, empty results and slow Requests.

**Movies, TV Shows and details** — In `RecommendedViewModel`, `RecommendedRowsMemory`, the library views and `MovieViewModel`, measure restored rows, layout, focus handoff, detail fetch and track selection. Reuse verified rows, keep focus stable and rebind only the cards that changed. Defer optional detail work only where it blocks interaction. Play must always target the selected title with current access, resume and track choices.

**Filters and Requests** — Check the local All, Movies and Shows changes for unnecessary list rebuilds and focus resets. Preserve the measured 2,296 / 1,737 / 559 totals for that fixture. Refresh those expectations when the fixture changes. Protect Back to the service tile and the first cached Requests entry, previously 73 ms and 208 ms. Preserve the full status refresh and retry deadlines across restarts.

## Delivery and stop criteria

1. Establish the baseline first. Start the server feasibility experiment alongside the Home work. Deliver Home, Collections, streaming validation, and search/navigation as independently reversible changes. Keep the client improvements moving if the server experiment needs more work.
2. For each change compare identical routes with the feature on and off. Include before and after timings, failures, request counts, frame stalls and memory. Reject stale or unauthorized cards, incorrect actions, focus loss, repeated sign-ins or new full-screen waits. Investigate repeated regressions over 10% on unaffected paths before combining changes.
3. Roll back an unsuccessful experiment independently. Keep the existing server contract and cache reader usable, and isolate new cache formats so older builds can ignore them. Any production change on Unraid or NC1 requires separate owner approval. NC1 changes must use the infrastructure repository through the ThinkCentre operations account.
4. After implementation approval, build the arm64 Alpha on the original worker and install in place through the ThinkCentre over the home network. Leave the app unopened for owner verification. Any additional device testing requires an explicit request. Keep repeated launches in the isolated environment. No customer release is included.

**Finish** when the target routes meet their agreed budgets without correctness regressions, or report the remaining measured bottleneck and the tradeoff before pursuing more work. A faster loading indicator alone does not count as a faster page.

## Evidence and operating instructions

- [Shield comparison and sample selection](https://app.notion.com/p/3daabaa146c081209e3ace69dd9886b4)
- [Earlier navigation review](https://app.notion.com/p/435abaa146c0812c8c3af2828f27b015)
- [Isolated benchmark and Alpha installation](weaselplex-alpha.md#isolated-cold-start-benchmarks)
- [Profile and content rules](kid-profiles/contract.md)
