# Offline collection revision prototype

**Decision.** Keep the existing typed count and single bulk fetch on stock Jellyfin. The [local Jellyfin experiment](weaselplex-jellyfin-collections-2026-12-15.md) found a 1,416 ms median count on its 2,296-title fixture. The fast parent Etag missed changes to sort order and viewer access. This [phase 2 prototype](../scripts/benchmark_collection_revision.py) tests a proposed contract with synthetic data. It adds no endpoint, server extension or Android behavior.

Run with Python 3.10 or newer, using only the standard library.

```sh
python3 scripts/benchmark_collection_revision.py
```

## Proposed contract

The host supplies the authenticated viewer and effective access rules. Each collection or policy edit invalidates affected snapshots and pending writers before exposing the mutation. A worker captures immutable inputs, filters allowed movies and series, sorts them, counts them and hashes the ordered projection with its server, viewer, collection, policy, order and schema. Only the current build may publish. Restoring identical inputs can restore the same digest. A previous writer still cannot publish over a newer build.

| Result | Consumer behavior |
| --- | --- |
| Match | Reuse a complete saved list with that exact revision. |
| Changed or absent local list | Replace old cards with up to two permitted titles and totals for All, Movies and Shows. Fetch one complete list pinned to that revision before local filtering or reordering. |
| Obsolete bulk revision | Discard the partial result and start a fresh authorized read. |
| Rebuilding | No validated data. Wait or use an independent fresh authorized bulk query. |
| Denied | Clear visible data and refuse access. |
| Unavailable | Show a retry state. An outage provides no freshness evidence. |

A profile change or known invalidation clears the screen and supersedes pending replies. The tests include addition, removal, a swap outside the preview, changed sort metadata, equal-count permission changes, denied access, unavailable service, late writes and out-of-order delivery.

## Limits

Validation reads an access entry and a published snapshot without traversing its members. The prototype scans projection keys during invalidation, sorts each affected list at rebuild time and holds each projection in memory. The tests establish behavior only. They do not measure server costs or end-to-end latency.

The prototype deliberately requires retry during an outage. The current Android client retains its existing outage fallback. After successful parent verification, a transport or server failure during the count can still show an adult a saved list under 24 hours old. Its count describes the saved titles. A denial, rate limit, TLS error or profile change never qualifies.

A server integration would need exact host visibility and ordering, durable atomic invalidation across every writer and replica, and reliable handling of policy changes, lost events and restarts. The simulated screen receives invalidations explicitly. A real client cannot detect an unseen edit from an earlier response. Keep this capability disabled until those guarantees and the [performance criteria](weaselplex-navigation-performance.md#2-make-streaming-service-lists-usable-sooner) are verified.
