# WeaselPlex Collections first group · offline results · 2026-12-16

**Keep the full read authoritative.** On stock Jellyfin 10.11.5 the raw tag filter admitted three extra cards per profile in the edge cases. Reapplying the app's exact first-group rule recovered the same ordered card objects in this fixture. The standard app path saved 72–74% of first-response bytes but won just 6 of 12 timing pairs for each profile. That gives little evidence for faster first focus. Adding the group read before loading all groups increased the amount of work.

[Test script](../scripts/bench-jellyfin-collections-group.py) · [Shield results](weaselplex-shield-followup-2026-12-16.md)

## What was compared

The pinned image ran on one CPU with external networking disabled, synthetic data and generated primary and backdrop images. All requests stayed on container loopback. The process completed with zero service errors and removed its own server. To reproduce beside the existing collections, collections-folder and header scripts, run `python3 -B scripts/bench-jellyfin-collections-group.py --samples 12`.

* Both reads used the same signed-in synthetic member, that member's Collections folder from UserViews as both parentId and excludeItemIds, SortName ascending, no paging, no totals, user data off, Tags and Overview, Primary/Thumb/Backdrop/Logo and imageTypeLimit=1. Only the group read added the single URL-encoded tag `WeaselPlex Group: New & Trending`. This uses the same fields as the unmanaged adult folder request at tree `95b3f0a2` under both permission policies and on the recursive control. The app can request a different projection for limited or recursive opens.
* Direct typed used includeItemTypes=BoxSet and recursive=false. Direct folder removed only includeItemTypes and retained only BoxSet rows locally. Recursive typed changed only recursive to true under the same parent. The app result includes the typed request and the actual direct-folder retry when a CollectionFolder and zero BoxSets came back. This uses those two adjacent HTTP samples, with no extra trial or assumed retry on empty.
* The full app response supplied the reference bucket. The first nonempty, case-sensitive `WeaselPlex Group: ` tag wins, in returned tag order. New & Trending ranks first if present. Within a group the server's order is preserved. Comparisons used ordered IDs and whole returned objects including tags, descriptions and artwork. An independent untimed read verified the forced SortName values, one name out of title order and an equal-key pair. No client re-sort or ID tie-breaker was applied.
* Each profile and fixture had one excluded warmup followed by 12 pairs with alternating scope order. The recursive control rotated before and after the direct calls. There were no changes in timed replies compared with warmup. Timings are directional on a shared worker. They exclude parent lookup, status, remote latency, app decoding, layout, focus and artwork loads. No CPU comparison was made.

## Correctness

Direct typed returned four non-BoxSet rows, including three CollectionFolder rows, with and without the tag in every state. It cannot supply a usable group here. Direct folder, the app fallback and recursive typed agreed on all full lists and on the results below. Scope equivalence on this flat fixture does not establish equivalence for other servers or nested folders.

| Fixture | Profile | Full | Expected bucket | Raw tagged BoxSets | After local rule |
| --- | --- | ---: | ---: | ---: | ---: |
| Standard | Adult | 30 | 5 | 5 | 5 |
| Standard | Limited | 24 | 4 | 4 | 4 |
| Target blocked | Limited | 20 | 0 | 0 | 0 |
| Edge cases | Adult | 30 | 6 | 9 | 6 |
| Edge cases | Limited | 24 | 5 | 8 | 5 |

* An unrelated first tag followed by the exact group was included. An untagged item was absent. Target first followed by another group stayed in the bucket.
* Target **after another valid group**, a lowercased prefix and a lowercased group name all passed the server filter. All three were correctly excluded by the local rule. Both tied cards retained their original order. Equality here is an observation for this server and data.
* No restricted collection appeared. Blocking the target for the limited member left 20 other cards, so a tagged empty response cannot describe the first visible group or an empty folder. This policy change was a single untimed check.
* Separate untimed status requests used ChildCount and CanDelete, images off, normal user data. The two working routes returned the same IDs as their respective first passes, with expected visible counts, favorites and played state. Delete was explicitly false for both members and all matching status objects were identical between full and tagged. Neither test member had delete rights. The first pass supplied no counts, delete flags or user data.

## Paired first-list times

Values are medians in milliseconds. The paired difference is group minus full within each round, then the median. Wins count faster group replies out of 12. The “Both” column sums the two first-list times within each round, then takes the median. It estimates serial work only. Body bytes are group / full and include roots where applicable. The app row is the most relevant comparison.

### Standard fixture

| Profile | Route | Group | Full | Paired difference | Wins | Both | Bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Adult | Typed roots only | 4.642 | 3.127 | +0.652 | 3 | 7.954 | 1,295 / 1,295 |
| Adult | Direct folder | 5.837 | 9.085 | -2.078 | 8 | 17.042 | 2,740 / 14,320 |
| Adult | Recursive typed | 8.591 | 15.090 | -6.869 | 10 | 23.682 | 2,740 / 14,319 |
| Adult | App with fallback | 10.488 | 12.558 | -0.141 | 6 | 23.728 | 4,035 / 15,615 |
| Limited | Typed roots only | 3.975 | 3.101 | +0.766 | 4 | 7.236 | 1,295 / 1,295 |
| Limited | Direct folder | 5.135 | 6.013 | -0.205 | 9 | 12.003 | 2,242 / 11,415 |
| Limited | Recursive typed | 10.640 | 14.688 | -4.364 | 11 | 27.587 | 2,242 / 11,414 |
| Limited | App with fallback | 9.823 | 9.242 | +0.293 | 6 | 19.381 | 3,537 / 12,710 |

### Edge fixture

| Profile | Route | Group | Full | Paired difference | Wins | Both | Bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Adult | Typed roots only | 3.635 | 3.792 | -0.443 | 7 | 8.813 | 1,295 / 1,295 |
| Adult | Direct folder | 6.743 | 8.447 | -2.186 | 9 | 15.404 | 4,709 / 14,432 |
| Adult | Recursive typed | 9.617 | 12.326 | -3.625 | 9 | 22.491 | 4,709 / 14,431 |
| Adult | App with fallback | 9.918 | 12.030 | -2.712 | 8 | 23.388 | 6,004 / 15,727 |
| Limited | Typed roots only | 3.873 | 3.060 | +0.728 | 4 | 7.699 | 1,295 / 1,295 |
| Limited | Direct folder | 5.186 | 6.238 | -0.970 | 8 | 13.546 | 4,211 / 11,527 |
| Limited | Recursive typed | 10.595 | 14.382 | -3.637 | 9 | 26.181 | 4,211 / 11,526 |
| Limited | App with fallback | 9.464 | 9.357 | -0.528 | 7 | 21.468 | 5,506 / 12,822 |

<details>
<summary>Individual app-path timing pairs, group / full in ms</summary>

Odd rounds read the group first. Even rounds read the full list first.

* Standard adult — 23.690/10.124, 10.538/20.327, 8.632/14.496, 15.068/15.059, 13.660/13.074, 8.972/13.438, 9.545/9.104, 11.290/10.227, 20.779/12.041, 6.620/9.600, 9.644/14.684, 10.437/10.729
* Standard limited — 7.853/9.654, 7.619/11.947, 8.933/8.104, 10.852/7.691, 30.272/8.363, 9.336/9.782, 13.103/10.367, 10.311/10.553, 13.430/8.600, 8.143/13.817, 11.154/8.042, 7.569/8.831
* Edge adult — 9.404/17.171, 8.937/12.049, 8.623/12.011, 8.111/13.641, 14.066/21.411, 10.179/8.608, 7.977/21.829, 14.985/11.931, 14.046/11.388, 11.356/13.667, 9.657/11.639, 11.367/9.122
* Edge limited — 11.141/9.301, 7.321/9.805, 6.856/7.674, 9.032/12.479, 6.107/15.692, 8.803/9.042, 22.013/9.412, 11.206/9.146, 8.742/18.946, 9.896/15.828, 14.045/7.832, 12.211/9.215

</details>
