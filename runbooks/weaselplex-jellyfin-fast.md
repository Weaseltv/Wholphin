# WeaselPlex collection validation and the Jellyfin item cache

December 16, 2026 · [Earlier query comparison](weaselplex-jellyfin-collections-2026-12-15.md) · [Shield observations](weaselplex-shield-results-2026-12-16.md)

**Keep the existing live cache size.** On the same synthetic 2,296-title collection, raising `CacheSize` from 100 to 4,096 took a warm, authenticated, typed count from **1,795 to 30 ms** at the median. The rating-limited viewer went from **1,557 to 28 ms**. This uses an existing stock setting and keeps server visibility checks in place. An equal count still cannot certify the saved IDs or their order. The controlled experiment used a disposable server.

## Follow-up on the Shield workload

On December 16, the proxy recorded 167–172 KB responses to the previous zero-limit checks. The isolated server gave a 51-byte response. The next Android trial requests at most one item and the typed total, with images and user data off. This limits the response even where a zero limit returns every item. The page still requires a fresh count or a permitted fallback.

The [targeted header check](../scripts/bench-jellyfin-targeted-header.py) compares the authenticated tagged row to the same query with the selected box set ID added. On the disposable server the selected entry matched in every field including real image tags. The restricted viewer and the unrated-item rule matched the original result too. A removed service tag, no library access or a blocked tag returned no matching tile. Ten ordinary warm reads took 5.7 ms at the median with the ID and 11.6 ms without. The fixture has one service. These timings cannot predict the live service or Shield latency.

## Measurements

One Jellyfin 10.11.5 container ran on `srv1160496`. The first configuration used its one-processor default. The second had enough entries for the 1,737 movies, 559 series and some other library items. Both used the same database, generated users, policy and synthetic media as each other. These are local HTTP times. They exclude the external network, Android decoding, focus and rendering. The 500 ms goal measures all those steps together.

| Entries | Query | Viewer | Visible | Warmup ms | Median ms | Range ms | Median CPU ms | Body bytes |
| ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | Count | Ordinary | 2,296 | 2,068.4 | 1,795.1 | 1,157.5–2,287.0 | 1,775 | 51 |
| 100 | Count | Limited | 1,862 | 1,741.8 | 1,557.5 | 1,229.1–2,579.2 | 1,540 | 51 |
| 4,096 | Count | Ordinary | 2,296 | 1,887.2 | 30.4 | 26.5–71.5 | 30 | 51 |
| 4,096 | Count | Limited | 1,862 | 38.3 | 27.7 | 22.8–58.0 | 30 | 51 |
| 4,096 | Ordered items | Ordinary | 2,296 | 234.5 | 103.1 | 88.7–171.6 | 105 | 929,491 |
| 4,096 | Ordered items | Limited | 1,862 | 230.7 | 84.9 | 69.3–149.9 | 80 | 752,853 |
| 100 | Tagged Home row | Ordinary | 1 | 266.5 | 8.4 | 6.0–14.5 | 10 | 614 |
| 100 | Tagged Home row | Limited | 1 | 112.9 | 8.3 | 6.7–11.7 | 10 | 614 |
| 4,096 | Tagged Home row | Ordinary | 1 | 187.9 | 12.6 | 7.6–24.8 | 10 | 614 |
| 4,096 | Tagged Home row | Limited | 1 | 123.9 | 9.6 | 8.5–15.3 | 10 | 614 |

* **Cold counts still cost seconds.** Before the warmup column, one ordinary count per freshly restarted process took 2,881 ms at 100 and 2,670 ms at 4,096. The second ordinary count at 4,096 still took 1,887 ms. The limited viewer then benefited from the already loaded items while receiving its own filtered total.
* **Count** was the existing `GET /Items` for the authenticated viewer, with the collection parent, `Movie,Series`, no recursion, limit zero, totals on, images and user data off.
* **Ordered items** used the same viewer, parent, types and recursion, requested `Etag,SortName`, sorted by premiere date descending then sort name ascending, and disabled images, user data and totals. This unpaged response still transfers nearly a megabyte uncompressed for the ordinary viewer. Parsing or hashing on the client would cost more.
* **Tagged Home row** used the [existing reduced projection](weaselplex-jellyfin-header.md) and checked for the selected collection in the viewer's fresh listing. Only one service was tagged here. Asking for movies and series with the identical tag returned **zero**. A tag on a collection does not confer membership tags on its children.

Each row has ten observations after warmup. The two capacity settings ran in sequence. Background load, runtime warmup and the changed mix of requests can affect their exact medians. The ranges of count times did not overlap. These screening measurements cannot establish a 95th percentile or predict the active server's cache occupancy.

## What the larger cache preserved

All 100 timed requests, 10 warmups and two first counts succeeded. The following additional checks used the actual large collection at 4,096 entries. For each visible state the driver read the tagged tile, count, ordered response and app bulk response in that order. The count matched the expected number. Both unpaged responses matched every expected ID and position. The limited profile excluded 434 movies. All visible states contained exactly 559 series. Each row below is a single observation. A changed value compares with the preceding row.

| State | Total | Count ms | Tile Etag changed | IDs or order changed | Ordered fields changed |
| --- | ---: | ---: | --- | --- | --- |
| Other profile, rating ceiling 5 | 1,862 | 30.8 | — | — | — |
| Original viewer | 2,296 | 44.6 | No | Yes | Yes |
| Add spare movie | 2,297 | 4,654.6 | Yes | Yes | Yes |
| Remove spare movie | 2,296 | 5,106.4 | Yes | Yes | Yes |
| Replace one movie with another | 2,296 | 5,768.5 | Yes | Yes | Yes |
| Move replacement earlier by premiere date | 2,296 | 23.3 | Yes | Yes | Yes |
| Change just its overview | 2,296 | 10.1 | No | No | Yes |
| Link an episode | 2,296 | 2,695.0 | Yes | No | No |
| Unlink episode | 2,296 | 877.8 | Yes | No | No |
| Apply ceiling 5 and block one movie tag | 1,861 | 8.6 | Yes | Yes | Yes |
| Block a different movie tag | 1,861 | 17.2 | No | Yes | Yes |
| Move that tag between movies, keep policy fixed | 1,861 | 19.1 | No | Yes | Yes |

* Each ordered comparison used the returned ID, type, premiere date, sort name, name and per-item `Etag`. The [base Etag uses the item's save time](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/BaseItem.cs#L2533-L2546). The app bulk response confirmed the changed overview. This test covers that edit and does not establish a complete version for all card fields.
* The last two swaps each hid a previously permitted movie. Both left the count and parent Etag unchanged. The parent Etag happened to change during the premiere-date case here. The [earlier isolated edit](weaselplex-jellyfin-collections-2026-12-15.md#change-detection) left it unchanged. Collection refreshes can overlap the next read. No causal inference about individual parent Etag changes is needed to reject the shortcut.
* Blocking the service tag itself and disabling all libraries each gave an empty tagged listing. The driver stopped at the listing in both cases. It never used an unlisted ID as confirmation.
* **Budget for cold work after edits.** After the three movie membership edits even the first count took 4.65–5.77 s. The ordered read immediately after removal still took 3.42 s. The first ordinary bulk fetch before edits took 1.13 s. These samples include possible overlap with background refresh and do not establish a recovery interval. Keep one authorized bulk read for a mismatch. Retrying a slow query can add another full scan.

## Where the work goes

Jellyfin 10.11.5 [enumerates the children before pagination](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/Folder.cs#L951-L1040). For linked collections, the server [resolves individual items and checks the viewer's libraries](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/Folder.cs#L1554-L1618), then [filters visibility](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/Folder.cs#L1395-L1415). A zero limit saves item serialization. The server still visits the links.

[Link resolution](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/BaseItem.cs#L1766-L1823) can reuse an item ID. [LibraryManager](https://github.com/jellyfin/jellyfin/blob/v10.11.5/Emby.Server.Implementations/Library/LibraryManager.cs#L1357-L1377) looks up that ID in an in-process cache and retrieves the item on a miss. The [default capacity](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Model/Configuration/ServerConfiguration.cs#L180-L183) is 100 items per processor visible to .NET. [The constructor reads the setting](https://github.com/jellyfin/jellyfin/blob/v10.11.5/Emby.Server.Implementations/Library/LibraryManager.cs#L156) once. A sequential scan far larger than that cache can evict items before the next visit.

## Smallest next step

1. **Keep Android's existing typed count on stock servers.** Retain the fresh tagged parent check, profile and session boundaries, local kid rules and the distinction between denial and transport failure. A supplied list of previously known IDs cannot discover additions. [Supplying IDs selects a separate query path](https://github.com/jellyfin/jellyfin/blob/v10.11.5/MediaBrowser.Controller/Entities/Folder.cs#L915-L929). The large ordered read can verify the visible sequence, but sending it every time costs bandwidth and client work.
2. **Leave the live cache unchanged.** A separate read-only check found the media server reporting version 12.4.0 with 50,000 entries configured, already above both experiment settings. The setting alone cannot tell us how many titles are resident. The lab's container peaked at 361.9 MiB including tmpfs. Jellyfin RSS after the measured rounds was 283.5 MiB at 100 and 263.5 MiB at 4,096, reaching 336.9 MiB after edits. Garbage collection and other allocations vary, so these snapshots do not establish a memory saving or a production sizing rule.
3. **For exact membership validation**, a small optional server change could reuse the warmed, user-scoped `GetItems` path. Authorize the current viewer and tagged parent on every read. Resolve and sort all permitted movies and series once. Before DTO serialization compute a versioned digest over a canonical encoding of the server, viewer, effective policy, parent, filters, sort and ordered IDs, types and ordering fields. Include any metadata promised fresh, or a reliable version for each such field. Return the digest with the original full list from the same immutable result. On reopening, repeat the authorized calculation and compare with the saved digest. Return a match only for the same scope and complete list. On a mismatch send the freshly computed list with its new digest. Discard results if visibility, session or inputs change during the read. Fail closed on denial or uncertain state.

That last option recomputes the visible sequence on each open and needs no separate revision index. It still costs a full traversal. Only the ordinary ordered API call was measured here. The digest, consistency guarantees and server integration remain proposals. Compare with the [precomputed revision design](weaselplex-collection-revision.md) if cold or mixed-load costs dominate.

## Reproduction

With the [original lab's pinned image](weaselplex-jellyfin-collections-2026-12-15.md#reproduce-locally) already local, run `python3 scripts/bench-jellyfin-fast.py`. The [driver](../scripts/bench-jellyfin-fast.py) takes no address, credentials, container ID or data path. It keeps one isolated, disposable library through two Jellyfin restarts. Each restart sets `CacheSize` using the test administrator, ends only the synthetic Jellyfin process and waits for a new healthy process. The lab runs with a single CPU, 1,280 MiB, tmpfs storage, no host mounts and no network beyond its own loopback. The server and data disappear on exit. Use `--small --samples 1` for a functional check. Such a small set fits both caches.

The first count after each restart stands alone. One warmup per method and viewer precedes timed rounds with rotating and reversed request order. The tagged Home listing runs separately. Curl measures through the last byte on loopback. Server CPU uses 10 ms process ticks and can include concurrent internal work. JSON Lines include each sample, body bytes and memory readings from Linux cgroup v2. HTTP, transport and membership errors stop the run.

The large run started the isolated lab and seeded the library before loading the experiment function. The final standalone driver also checks each ID's exact media type against the fixture. A separate `--small --samples 1` run passed with those checks and reproduced both same-count access swaps. Its timings are excluded here.

<details>
<summary>Individual observations in milliseconds, rounded to one decimal</summary>

| Entries | Query | Viewer | Ten measurements in order |
| ---: | --- | --- | --- |
| 100 | Count | Ordinary | 1810.8, 1779.3, 1890.3, 1981.3, 2287.0, 1926.7, 1207.6, 1271.5, 1227.8, 1157.5 |
| 100 | Count | Limited | 1742.0, 1850.0, 1858.2, 2169.6, 2579.2, 1373.0, 1337.6, 1318.4, 1229.1, 1238.4 |
| 100 | Tagged Home row | Ordinary | 8.3, 6.8, 14.5, 6.0, 10.7, 7.7, 7.0, 9.5, 8.4, 13.1 |
| 100 | Tagged Home row | Limited | 9.6, 8.2, 8.3, 8.7, 7.4, 6.8, 6.7, 9.5, 11.7, 8.0 |
| 4,096 | Count | Ordinary | 30.6, 38.4, 71.5, 30.3, 29.8, 26.5, 27.8, 32.4, 27.4, 35.3 |
| 4,096 | Count | Limited | 46.5, 30.9, 38.5, 24.6, 24.7, 22.8, 30.1, 23.9, 58.0, 25.3 |
| 4,096 | Ordered items | Ordinary | 140.0, 121.7, 171.6, 94.6, 100.3, 98.4, 104.3, 102.0, 106.2, 88.7 |
| 4,096 | Ordered items | Limited | 149.9, 90.3, 126.5, 84.0, 78.0, 69.3, 85.9, 81.4, 119.2, 77.6 |
| 4,096 | Tagged Home row | Ordinary | 17.2, 12.1, 11.9, 9.2, 11.0, 24.8, 16.1, 13.1, 13.5, 7.6 |
| 4,096 | Tagged Home row | Limited | 9.7, 13.3, 8.5, 8.7, 8.6, 8.5, 13.0, 9.4, 15.3, 10.0 |

</details>
