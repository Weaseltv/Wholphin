# WeaselPlex collection validation on Jellyfin 10.11.5

December 15, 2026 · [Navigation plan, phase 2](weaselplex-navigation-performance.md#2-make-streaming-service-lists-usable-sooner)

**Keep the existing typed, user-scoped count for stock servers.** On this local 2,296-title fixture it took 1,416 ms at the median. A sorted first title with a count took 1,432 ms. Asking only for the parent’s `ChildCount` took 1,721 ms and included a linked episode that the streaming list excludes. The 8.8 ms parent `Etag` missed both a reorder and a same-size access change. No tested shortcut reliably validated a saved list.

## What the measurements cover

The disposable server ran on `srv1160496`, a shared four-vCPU worker. Docker gave it one CPU, 1,280 MiB of memory, a read-only image, temporary in-memory storage and only its own loopback. The driver used two synthetic, non-administrator viewers. A separate temporary administrator created the library and applied edits. Both libraries had internet providers, image downloads and real-time monitoring disabled. Each movie or episode was a local stub referencing one generated one-second black clip. NFO files supplied names, premiere dates, sort ties, tags and US ratings. The 1,737 movies and 559 series have 2,296 top-level IDs. One series has two episodes.

Each request used its viewer’s login and user ID. The driver verified the ordered results against the fixture after server-side visibility rules and before any WeaselPlex kid filters. It alternated and rotated the seven request types, one at a time. The first request of each type in each state was a warmup. The timed samples follow setup and exploratory requests, so the warmups do not describe a cold server. The separate parent projection ran after the main comparison.

All 860 measured requests and 86 warmups completed without HTTP, connection or typed-list assertion failures. Each method has ten timed observations per reported state. The mismatches below are incorrect validation signals in successful responses. Times are in milliseconds. Curl measured loopback HTTP time through the last byte, excluding Docker startup, host JSON parsing and client hashing. First byte and body bytes are medians. CPU is the median change in Jellyfin process CPU time, sampled in 10 ms ticks around each request. It includes any background work during that interval. A zero can mean below that resolution. The driver did not request compression.

This isolates local serving costs. It cannot apportion the earlier Shield delay between Jellyfin, NC1, the network, Android decoding and binding. There were no production calls or device actions. The synthetic files, sparse metadata, absent artwork, one-CPU cap and shared worker limit extrapolation. These samples support screening only, with no 95th-percentile or end-to-end claim.

## Request definitions

| Request | Query |
| --- | --- |
| Current count | `GET /Items` with the collection as parent, `Movie,Series`, nonrecursive, limit zero, totals on, images and user data off. This follows `StreamingQuickListService.memberCount`. |
| Sorted first + count | Same filter, limit one, premiere date descending then sort name ascending. |
| Parent metadata | `GET /Items/{collectionId}` as in `CollectionViewModel`. Check both child and recursive counts. |
| ChildCount | `GET /Items?ids={collectionId}&fields=ChildCount` with images, user data and totals off. |
| Parent Etag fields | Same ID query requesting `Etag,DateLastSaved,DateLastRefreshed,DateLastMediaAdded`. |
| Lean ordered list | Same filters and order as the bulk list, no requested fields, images or user data. Jellyfin still returns item objects. |
| App bulk list | One unpaged `GET /Items` with the typed parent filter, the same two sort keys, totals off and `Overview,SortName,MediaSourceCount,CanDelete,ProviderIds`. |
| Parent with tags | Separate parent ID query with `Tags,Overview,SortName,Etag,ProviderIds`, user data and totals off. |

## Large collection

### 2,296 titles

| Request | Warmup | Median | Range | First byte | CPU | Bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Current count | 1,633.9 | 1,416.3 | 1,302.3–1,820.3 | 1,416.2 | 1,365 | 51 |
| Sorted first + count | 1,415.2 | 1,431.9 | 1,264.4–1,725.5 | 1,431.9 | 1,360 | 387 |
| Parent metadata | 7,154.9 | 6,838.6 | 6,501.9–9,575.8 | 6,838.6 | 6,670 | 1,292 |
| ChildCount | 1,774.4 | 1,721.4 | 1,552.0–2,276.3 | 1,721.3 | 1,635 | 409 |
| Parent Etag fields | 7.0 | 8.8 | 4.7–21.6 | 8.8 | 0 | 485 |
| Lean ordered list | 1,727.4 | 1,466.4 | 1,345.4–4,155.2 | 1,443.2 | 1,445 | 768,771 |
| App bulk list | 2,065.0 | 2,150.3 | 1,976.6–2,607.7 | 2,109.7 | 2,090 | 1,417,061 |
| Parent with tags | 46.2 | 7.9 | 4.4–14.3 | 7.8 | 10 | 572 |

### 1,862 permitted

| Request | Warmup | Median | Range | First byte | CPU | Bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Current count | 1,670.2 | 1,341.0 | 1,237.1–2,325.7 | 1,341.0 | 1,320 | 51 |
| Sorted first + count | 1,416.2 | 1,545.0 | 1,292.1–3,833.7 | 1,544.9 | 1,510 | 387 |
| Parent metadata | 6,821.4 | 6,799.9 | 6,290.2–7,484.9 | 6,799.8 | 6,625 | 1,292 |
| ChildCount | 1,679.9 | 1,580.9 | 1,526.0–2,539.6 | 1,580.4 | 1,565 | 409 |
| Parent Etag fields | 5.1 | 7.5 | 3.9–12.6 | 7.5 | 0 | 485 |
| Lean ordered list | 1,619.0 | 1,374.9 | 1,233.1–1,998.4 | 1,359.2 | 1,335 | 622,513 |
| App bulk list | 2,157.0 | 2,080.8 | 1,848.7–2,215.8 | 2,054.9 | 2,045 | 1,150,585 |
| Parent with tags | 42.4 | 5.3 | 4.6–7.3 | 5.2 | 5 | 572 |

The count returned 51 bytes, with nearly all the elapsed time before the first byte. Jellyfin itself used a median 1,365 ms of CPU for the unrestricted count. Neither profile got a cheaper equivalent from the first-item or child-count queries. Both ordered-list requests matched every expected ID and position. The lean list still transferred about 769 kB for the unrestricted profile and took 1,466 ms. Hashing it on Android would still require the full read. The restricted profile excluded all 434 R-rated movies. Its 1,862 results comprised 1,303 movies and 559 series.

**A separate opportunity is parent confirmation.** After setting the synthetic collection’s streaming tag and overview, the small parent projection matched the full metadata for ID, name, type, tags, overview and the empty image fields. It took 7.9 ms and 5.3 ms at the median. This merits a separate trial for a known streaming tile if it replaces the existing parent request. Keep the typed membership check. Verify real artwork, missing or removed tags, hidden collections and denied access before adopting a partial DTO. The test did not verify a complete replacement for parent details. The app starts requests concurrently, so these costs cannot be added to predict time to focus.

## Change detection

A separate collection in the same server started with 24 movies and eight series. The other profile had a rating ceiling. All edits used the original viewer’s perspective, with two changes to that same viewer’s permissions at the end. Identical numbers in each of the last three columns mean identical values within that column. The result keys are SHA-256 digests scoped by viewer, collection, filter, order and the returned IDs. Both full queries gave the same key in each state. The first title itself was always `Film0000`.

A fresh standalone `--small` run with 700 further measured requests and zero failures reproduced both same-size misses and the linked-episode mismatch. The tables use only the original run.

| State | App count | ChildCount field | Metadata ChildCount | Recursive | Parent Etag | First result key | Ordered list key |
| --- | ---: | ---: | ---: | ---: | --- | --- | --- |
| Original | 32 | 32 | 32 | 33 | 1 | 1 | 1 |
| Other profile | 26 | 26 | 26 | 27 | 1 | 2 | 2 |
| Add a movie | 33 | 33 | 33 | 34 | 2 | 1 | 3 |
| Remove it | 32 | 32 | 32 | 33 | 3 | 1 | 1 |
| Swap movies | 32 | 32 | 32 | 33 | 4 | 1 | 4 |
| Edit premiere date | 32 | 32 | 32 | 33 | 4 | 1 | 5 |
| Link an episode | 32 | 33 | 33 | 33 | 5 | 1 | 5 |
| Unlink episode | 32 | 32 | 32 | 33 | 6 | 1 | 5 |
| Restrict viewer | 25 | 25 | 25 | 26 | 6 | 1 | 6 |
| Swap blocked tags | 25 | 25 | 25 | 26 | 6 | 1 | 7 |

- Adding one movie raised the typed count to 33. Removing it restored the original 32 and order. Replacing `Film0023` with `Film0026` between reads changed the parent `Etag` and the full ordered IDs. Counts and the first result missed the swap.
- Moving the replacement movie earlier by editing its premiere date changed the ordered list without changing membership, counts, first result or parent `Etag`.
- Directly linking an episode made both `ChildCount` responses say 33 over 32 eligible titles. The recursive count was already 33 because one series had a second episode. Neither field has the app’s type semantics.
- A rating ceiling and one blocked tag reduced the viewer’s list from 32 to 25. Switching the blocked tag from `filter0010` to `filter0011` exposed one movie and hid another. All counts, the first result and the parent `Etag` matched the preceding state. Reusing that snapshot could expose a title the viewer had lost access to.
- The ID query never supplied `DateLastSaved` or `DateLastRefreshed`. Its `DateLastMediaAdded` stayed at year 1. None of the measured responses supplied an HTTP `ETag` header. The parent value in the table came from the JSON body.

### Revision feasibility

The ordered digest demonstrates the information a reliable validator needs for these cases, but computing it on each open requires enumerating the visible members again. A collection writer can see explicit membership edits. It also needs authoritative invalidation for child sort and visibility metadata, library permissions and the viewer’s effective policy. No tested stock response provided all of those changes in bounded work.

A future server capability would need to maintain that state as changes occur, bind it to the authenticated viewer, collection, filter, visibility rules and order, and return the revision with the same snapshot. Unknown or rebuilding state must force a fresh authorized read. The lab did not implement a server extension or establish that all necessary invalidations are available.

Keep the single bulk fetch on a mismatch, existing profile and kid checks, and session-change cancellation. Count equality alone cannot certify unchanged access or order. When the app knows permissions or the active profile changed, discard the old data and revalidate. Treat denied access separately from a transport outage. Avoid adding a second routine probe or replacing the count with a digest over a downloaded list.

### Median times by state

| State | Count | First | Metadata | ChildCount | Etag | Lean | Bulk |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Original | 2.4 | 2.2 | 3.8 | 32.1 | 3.6 | 3.2 | 14.4 |
| Other profile | 2.0 | 2.2 | 3.2 | 29.7 | 2.9 | 2.7 | 15.9 |
| Add a movie | 2.0 | 2.2 | 4.1 | 33.0 | 3.1 | 2.7 | 14.3 |
| Remove it | 2.6 | 4.1 | 3.3 | 30.5 | 4.9 | 2.9 | 14.2 |
| Swap movies | 2.8 | 2.0 | 3.8 | 29.7 | 3.5 | 2.8 | 13.9 |
| Edit premiere date | 2.4 | 2.7 | 4.0 | 33.3 | 3.3 | 3.0 | 14.3 |
| Link an episode | 3.8 | 3.3 | 4.5 | 31.9 | 3.1 | 2.5 | 15.4 |
| Unlink episode | 2.0 | 2.4 | 4.2 | 55.3 | 4.4 | 3.7 | 19.6 |
| Restrict viewer | 3.3 | 2.7 | 4.2 | 39.1 | 4.7 | 2.7 | 37.6 |
| Swap blocked tags | 2.8 | 2.4 | 3.7 | 33.2 | 5.9 | 2.7 | 24.2 |

## Reproduce locally

The [benchmark](../scripts/bench-jellyfin-collections.py) uses Python 3, the local Docker Unix socket and a pinned Jellyfin image. Obtain the image once if needed. The benchmark itself never pulls images or accepts a server address, an existing container or user credentials.

```sh
docker pull jellyfin/jellyfin@sha256:6d819e9ab067efcf712993b23455cc100ee5585919bb297ea5a109ac00cb626e
python3 scripts/bench-jellyfin-collections.py
```

Use `--small` for just the mutation cases on a smaller library. The default is ten samples after one warmup. Progress goes to stderr and JSON Lines go to stdout. The script stops on the first HTTP, connection or validation error and removes its own server. All timings below use the order each method was observed, rounded to 0.1 ms.

## Individual samples

<details>
<summary>2,296 titles</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 1633.9 | 1416.3 | 1302.3–1820.3 | 1302.3, 1820.3, 1637.3, 1469.8, 1332.9, 1379.3, 1445.8, 1343.2, 1759.9, 1386.8 |
| Sorted first + count | 1415.2 | 1431.9 | 1264.4–1725.5 | 1529.0, 1312.9, 1594.9, 1264.4, 1340.5, 1387.8, 1725.5, 1360.2, 1679.8, 1476.1 |
| Parent metadata | 7154.9 | 6838.6 | 6501.9–9575.8 | 6569.1, 9575.8, 6501.9, 6796.9, 7923.3, 6831.5, 6770.1, 7450.3, 6917.2, 6845.7 |
| ChildCount | 1774.4 | 1721.4 | 1552.0–2276.3 | 1716.4, 2276.3, 1806.5, 1752.9, 1552.0, 2008.8, 1726.4, 1696.7, 1572.6, 1665.1 |
| Parent Etag fields | 7.0 | 8.8 | 4.7–21.6 | 12.7, 20.6, 6.3, 21.6, 8.6, 4.7, 6.0, 12.9, 9.1, 7.5 |
| Lean ordered list | 1727.4 | 1466.4 | 1345.4–4155.2 | 1503.3, 4155.2, 1429.5, 1698.0, 1361.4, 1627.5, 1349.7, 1352.4, 1345.4, 1607.5 |
| App bulk list | 2065.0 | 2150.3 | 1976.6–2607.7 | 2000.6, 2607.7, 2270.4, 2018.7, 1976.6, 2421.0, 2030.3, 2015.9, 2340.0, 2453.0 |
| Parent with tags | 46.2 | 7.9 | 4.4–14.3 | 5.9, 14.3, 9.5, 4.4, 5.0, 9.2, 12.7, 7.8, 8.0, 6.6 |

</details>

<details>
<summary>1,862 permitted</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 1670.2 | 1341.0 | 1237.1–2325.7 | 1348.5, 1333.5, 1534.7, 1365.5, 1237.1, 2325.7, 1272.5, 1251.1, 1250.6, 1727.7 |
| Sorted first + count | 1416.2 | 1545.0 | 1292.1–3833.7 | 1554.4, 1343.4, 1710.2, 1360.6, 1292.1, 1790.2, 1799.5, 1322.3, 1535.6, 3833.7 |
| Parent metadata | 6821.4 | 6799.9 | 6290.2–7484.9 | 6598.1, 6811.1, 6553.5, 7345.2, 6788.6, 7001.4, 6774.1, 6290.2, 6936.5, 7484.9 |
| ChildCount | 1679.9 | 1580.9 | 1526.0–2539.6 | 1579.8, 2539.6, 1526.0, 1594.4, 1656.6, 1756.8, 1527.2, 1580.2, 1539.3, 1581.7 |
| Parent Etag fields | 5.1 | 7.5 | 3.9–12.6 | 12.6, 6.7, 8.4, 5.9, 10.0, 9.7, 4.3, 3.9, 4.7, 10.5 |
| Lean ordered list | 1619.0 | 1374.9 | 1233.1–1998.4 | 1399.0, 1998.4, 1440.5, 1741.8, 1350.7, 1828.3, 1321.9, 1258.3, 1233.1, 1318.4 |
| App bulk list | 2157.0 | 2080.8 | 1848.7–2215.8 | 2137.5, 2063.5, 2046.8, 1848.7, 2098.1, 2099.8, 2132.9, 2215.8, 2058.4, 2007.9 |
| Parent with tags | 42.4 | 5.3 | 4.6–7.3 | 7.3, 4.6, 4.6, 5.2, 5.3, 6.2, 5.4, 5.8, 5.1, 4.6 |

</details>

<details>
<summary>Original</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 29.3 | 2.4 | 1.6–7.0 | 2.7, 1.7, 1.6, 2.9, 2.1, 1.9, 7.0, 3.1, 1.7, 5.6 |
| Sorted first + count | 29.4 | 2.2 | 1.7–6.0 | 1.8, 3.5, 4.9, 1.8, 1.7, 6.0, 2.0, 3.2, 2.4, 2.0 |
| Parent metadata | 28.4 | 3.8 | 2.7–4.6 | 3.1, 4.4, 4.6, 3.7, 3.8, 2.7, 4.0, 3.1, 4.0, 3.5 |
| ChildCount | 62.6 | 32.1 | 24.6–62.8 | 43.7, 35.9, 62.8, 30.5, 38.9, 24.6, 33.7, 29.8, 28.5, 25.6 |
| Parent Etag fields | 3.9 | 3.6 | 2.4–9.0 | 4.7, 2.4, 7.6, 3.2, 5.8, 3.2, 3.1, 9.0, 3.0, 4.0 |
| Lean ordered list | 3.1 | 3.2 | 2.4–6.2 | 4.9, 2.4, 3.2, 3.2, 2.6, 2.8, 2.4, 3.5, 5.0, 6.2 |
| App bulk list | 21.5 | 14.4 | 11.0–16.5 | 11.0, 14.4, 14.8, 16.5, 14.3, 15.3, 15.3, 14.1, 14.0, 13.9 |

</details>

<details>
<summary>Other profile</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 2.6 | 2.0 | 1.7–6.9 | 1.8, 6.9, 1.7, 2.2, 1.7, 2.6, 1.8, 2.3, 1.7, 3.7 |
| Sorted first + count | 2.7 | 2.2 | 1.7–2.4 | 1.7, 1.8, 2.1, 2.4, 2.3, 2.2, 1.7, 2.4, 2.0, 2.3 |
| Parent metadata | 3.1 | 3.2 | 2.6–8.3 | 2.6, 3.0, 3.0, 3.4, 3.4, 3.3, 3.4, 8.3, 3.1, 3.2 |
| ChildCount | 58.5 | 29.7 | 21.8–59.2 | 21.8, 39.2, 39.0, 29.8, 58.6, 59.2, 29.7, 26.6, 29.6, 26.2 |
| Parent Etag fields | 4.2 | 2.9 | 2.5–6.0 | 2.9, 6.0, 2.8, 2.8, 3.0, 3.7, 3.1, 3.3, 2.5, 2.5 |
| Lean ordered list | 3.1 | 2.7 | 2.2–11.1 | 2.8, 2.2, 2.6, 11.1, 2.3, 5.4, 2.8, 2.3, 2.2, 3.6 |
| App bulk list | 14.8 | 15.9 | 12.0–28.4 | 16.5, 13.9, 12.0, 13.4, 13.9, 16.0, 15.8, 17.0, 25.7, 28.4 |

</details>

<details>
<summary>Add a movie</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 51.0 | 2.0 | 1.7–5.1 | 3.1, 3.5, 2.6, 1.8, 2.0, 1.7, 2.0, 1.8, 5.1, 2.0 |
| Sorted first + count | 1.9 | 2.2 | 1.9–4.0 | 3.4, 1.9, 2.3, 2.0, 2.2, 2.9, 3.0, 4.0, 1.9, 2.1 |
| Parent metadata | 5.3 | 4.1 | 2.9–7.6 | 2.9, 3.7, 4.0, 5.9, 4.9, 3.2, 5.1, 7.6, 4.2, 3.1 |
| ChildCount | 25.5 | 33.0 | 24.8–76.8 | 35.0, 31.0, 35.1, 28.9, 26.6, 46.2, 28.7, 24.8, 42.9, 76.8 |
| Parent Etag fields | 3.1 | 3.1 | 2.8–3.8 | 3.0, 2.8, 3.1, 3.3, 2.8, 3.5, 3.2, 3.6, 2.9, 3.8 |
| Lean ordered list | 3.0 | 2.7 | 2.2–3.8 | 2.6, 2.7, 3.1, 2.7, 2.5, 3.8, 2.8, 3.0, 2.2, 2.6 |
| App bulk list | 25.8 | 14.3 | 12.8–30.0 | 12.9, 24.5, 14.3, 14.0, 12.8, 14.2, 30.0, 15.3, 13.2, 23.0 |

</details>

<details>
<summary>Remove it</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 36.4 | 2.6 | 1.8–6.3 | 6.3, 3.2, 4.4, 4.2, 3.5, 1.8, 1.9, 1.9, 1.9, 1.9 |
| Sorted first + count | 2.0 | 4.1 | 2.1–5.1 | 4.7, 3.9, 4.4, 3.2, 2.3, 4.2, 5.1, 4.3, 3.9, 2.1 |
| Parent metadata | 4.0 | 3.3 | 2.9–5.0 | 3.1, 3.9, 3.4, 3.2, 3.4, 3.9, 5.0, 2.9, 3.0, 2.9 |
| ChildCount | 26.1 | 30.5 | 27.2–56.3 | 29.4, 56.3, 27.2, 52.0, 27.3, 28.9, 30.2, 33.6, 30.9, 44.0 |
| Parent Etag fields | 2.9 | 4.9 | 2.7–8.0 | 3.2, 5.6, 3.4, 6.1, 5.7, 4.3, 3.0, 5.5, 8.0, 2.7 |
| Lean ordered list | 3.0 | 2.9 | 2.0–5.0 | 2.3, 2.7, 2.2, 4.3, 3.0, 3.0, 2.8, 5.0, 4.7, 2.0 |
| App bulk list | 13.6 | 14.2 | 11.2–17.7 | 14.7, 13.5, 16.0, 17.7, 12.9, 12.1, 11.2, 14.6, 14.1, 14.2 |

</details>

<details>
<summary>Swap movies</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 33.2 | 2.8 | 1.7–5.0 | 2.1, 5.0, 2.5, 1.7, 4.4, 2.7, 2.9, 1.8, 4.6, 3.8 |
| Sorted first + count | 3.4 | 2.0 | 1.8–2.8 | 1.8, 2.8, 2.0, 1.9, 1.8, 2.8, 2.2, 2.0, 1.9, 2.1 |
| Parent metadata | 2.9 | 3.8 | 2.6–6.1 | 2.6, 3.4, 4.3, 4.1, 5.4, 3.8, 3.8, 3.1, 6.1, 3.8 |
| ChildCount | 26.8 | 29.7 | 24.7–39.2 | 39.2, 24.7, 26.6, 36.9, 31.5, 37.8, 27.3, 27.9, 27.9, 34.8 |
| Parent Etag fields | 3.3 | 3.5 | 3.0–9.6 | 9.6, 4.1, 3.2, 3.4, 3.4, 3.1, 4.5, 3.8, 3.0, 3.6 |
| Lean ordered list | 2.3 | 2.8 | 2.3–6.0 | 6.0, 4.3, 4.1, 2.9, 2.7, 2.5, 2.3, 2.3, 2.8, 2.5 |
| App bulk list | 14.8 | 13.9 | 12.3–19.5 | 13.2, 13.5, 12.3, 16.1, 14.3, 15.5, 19.5, 13.3, 13.7, 14.1 |

</details>

<details>
<summary>Edit premiere date</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 2.1 | 2.4 | 1.8–10.8 | 4.6, 3.1, 2.8, 1.8, 1.8, 3.0, 2.1, 10.8, 1.9, 1.8 |
| Sorted first + count | 3.0 | 2.7 | 1.6–7.3 | 1.9, 2.7, 2.7, 2.0, 4.2, 1.9, 7.3, 3.8, 1.6, 3.8 |
| Parent metadata | 5.2 | 4.0 | 2.7–7.1 | 3.0, 6.1, 2.7, 3.3, 7.1, 4.8, 7.1, 6.2, 3.0, 3.0 |
| ChildCount | 31.4 | 33.3 | 22.1–77.5 | 27.0, 34.5, 41.7, 77.5, 32.2, 30.5, 46.9, 42.5, 26.5, 22.1 |
| Parent Etag fields | 3.3 | 3.3 | 2.5–10.8 | 2.5, 2.5, 3.3, 3.3, 3.6, 5.6, 2.7, 5.3, 10.8, 2.7 |
| Lean ordered list | 3.4 | 3.0 | 2.4–4.7 | 2.7, 2.4, 3.8, 3.1, 3.3, 2.9, 4.7, 2.4, 2.4, 4.3 |
| App bulk list | 24.5 | 14.3 | 10.7–40.2 | 18.2, 14.7, 40.2, 16.0, 10.7, 12.7, 11.7, 17.9, 13.9, 12.2 |

</details>

<details>
<summary>Link an episode</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 30.5 | 3.8 | 1.8–9.2 | 3.8, 3.7, 2.3, 1.9, 5.2, 9.2, 2.9, 1.8, 5.9, 4.4 |
| Sorted first + count | 1.9 | 3.3 | 1.8–4.7 | 3.5, 2.3, 4.6, 3.2, 1.8, 3.4, 4.7, 2.1, 4.3, 2.0 |
| Parent metadata | 4.5 | 4.5 | 2.9–7.0 | 7.0, 5.0, 4.6, 3.2, 4.4, 4.2, 2.9, 5.9, 3.0, 5.9 |
| ChildCount | 33.6 | 31.9 | 24.4–55.0 | 31.7, 31.3, 43.2, 26.6, 30.2, 32.1, 50.1, 32.9, 24.4, 55.0 |
| Parent Etag fields | 3.5 | 3.1 | 2.8–8.6 | 2.8, 4.3, 3.5, 2.9, 3.3, 3.0, 2.9, 2.8, 8.6, 4.7 |
| Lean ordered list | 4.3 | 2.5 | 2.2–5.8 | 2.3, 3.2, 3.3, 2.2, 2.2, 2.4, 2.5, 2.2, 2.8, 5.8 |
| App bulk list | 12.9 | 15.4 | 11.7–49.6 | 19.3, 13.8, 13.9, 17.6, 12.6, 16.8, 13.1, 18.6, 49.6, 11.7 |

</details>

<details>
<summary>Unlink episode</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 7.1 | 2.0 | 1.7–3.8 | 2.0, 1.7, 3.8, 3.5, 1.9, 1.9, 2.0, 1.9, 3.2, 1.9 |
| Sorted first + count | 34.1 | 2.4 | 2.0–5.8 | 2.1, 2.2, 2.0, 3.8, 5.8, 2.1, 3.6, 2.2, 2.6, 4.0 |
| Parent metadata | 4.2 | 4.2 | 2.8–26.9 | 2.8, 4.3, 4.1, 6.4, 4.4, 3.8, 3.4, 3.9, 26.9, 9.3 |
| ChildCount | 29.8 | 55.3 | 27.2–102.0 | 27.2, 71.4, 38.5, 58.9, 33.8, 55.8, 70.4, 43.9, 54.7, 102.0 |
| Parent Etag fields | 4.6 | 4.4 | 2.8–7.1 | 4.4, 7.1, 4.0, 4.0, 3.5, 2.8, 5.5, 7.0, 6.3, 4.4 |
| Lean ordered list | 2.8 | 3.7 | 2.6–8.9 | 4.3, 3.4, 4.1, 2.8, 3.3, 2.6, 6.0, 4.0, 2.6, 8.9 |
| App bulk list | 25.0 | 19.6 | 12.5–23.0 | 20.4, 23.0, 22.2, 14.1, 19.0, 18.6, 20.1, 12.5, 20.8, 19.1 |

</details>

<details>
<summary>Restrict viewer</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 3.6 | 3.3 | 1.9–8.2 | 8.2, 2.1, 5.8, 2.5, 2.0, 5.7, 4.0, 2.0, 4.0, 1.9 |
| Sorted first + count | 4.4 | 2.7 | 2.0–6.1 | 2.3, 3.0, 2.0, 2.2, 2.4, 3.0, 6.1, 4.4, 2.5, 3.8 |
| Parent metadata | 9.6 | 4.2 | 2.8–8.2 | 3.3, 3.9, 3.7, 4.4, 3.3, 2.8, 6.1, 8.2, 4.7, 5.0 |
| ChildCount | 52.9 | 39.1 | 25.0–76.1 | 29.7, 76.1, 26.4, 64.4, 46.0, 42.2, 36.0, 32.7, 44.9, 25.0 |
| Parent Etag fields | 7.6 | 4.7 | 3.3–13.2 | 3.3, 13.2, 3.6, 3.9, 4.7, 6.1, 6.8, 3.7, 6.1, 4.8 |
| Lean ordered list | 6.4 | 2.7 | 2.4–9.1 | 2.8, 4.0, 3.3, 2.6, 2.4, 2.7, 2.8, 9.1, 2.6, 2.6 |
| App bulk list | 77.6 | 37.6 | 20.8–76.1 | 44.2, 76.1, 20.8, 48.7, 38.4, 36.8, 35.1, 33.0, 26.0, 47.1 |

</details>

<details>
<summary>Swap blocked tags</summary>

| Request | Warmup | Median | Range | Ten measurements in order (ms) |
| --- | ---: | ---: | ---: | --- |
| Current count | 1.9 | 2.8 | 1.7–10.0 | 1.8, 2.0, 1.7, 3.8, 3.3, 1.9, 4.3, 3.8, 10.0, 2.2 |
| Sorted first + count | 2.7 | 2.4 | 1.7–4.6 | 2.1, 2.5, 3.4, 2.4, 4.2, 1.7, 4.6, 4.0, 2.2, 2.1 |
| Parent metadata | 2.8 | 3.7 | 2.5–5.7 | 3.4, 4.1, 3.0, 5.7, 3.0, 3.0, 2.5, 5.5, 4.0, 5.3 |
| ChildCount | 31.7 | 33.2 | 28.5–41.5 | 34.6, 41.5, 38.0, 31.8, 31.6, 29.4, 29.3, 38.1, 35.7, 28.5 |
| Parent Etag fields | 3.3 | 5.9 | 3.2–13.2 | 8.9, 6.0, 5.8, 3.5, 6.4, 3.2, 3.7, 6.6, 13.2, 4.5 |
| Lean ordered list | 3.6 | 2.7 | 2.2–8.4 | 5.4, 2.3, 2.2, 2.2, 4.2, 2.3, 3.7, 3.0, 8.4, 2.4 |
| App bulk list | 54.2 | 24.2 | 17.6–31.1 | 17.6, 31.1, 22.9, 29.5, 20.6, 21.6, 29.1, 26.8, 25.5, 19.3 |

</details>
