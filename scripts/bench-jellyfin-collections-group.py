#!/usr/bin/env python3
"""Compare the first Collections bucket to a tag-filtered read on offline Jellyfin.

Keep the unmanaged direct-adult projection fixed for both access policies and
all three routes. The app row includes the real 95b3f0a2 fallback only when
the typed reply contains a CollectionFolder and no BoxSet. No user input,
external network, existing library, or saved credentials. Run beside the
collections, collections-folder and header benchmarks (artwork helper only).

JSON Lines contain no IDs. Each "cases" vector records presence in the full
list, membership in its target bucket, presence in the tagged reply and
membership after local filtering. Other two-element arrays are full, tagged.
An empty target is a miss even when the two empty arrays compare equal.
The report records mismatches and any change in a timed reply. A service error terminates the experiment.
"""
import argparse
from pathlib import Path
import runpy
import signal
import statistics
import sys

HERE = Path(__file__).parent
folder = runpy.run_path(str(HERE / "bench-jellyfin-collections-folder.py"))
lab = folder["lab"]
emit = lab["emit"]
PREFIX = "WeaselPlex Group: "
TARGET = PREFIX + "New & Trending"
TYPED, DIRECT, RECURSIVE, APP = "typed-direct", "direct-folder", "typed-recursive", "app"
CASES = {1: "tie-a", 7: "tie-b-second-after-other-tag", 13: "early-sort", 19: "blocked",
         2: "second-after-group", 3: "suffix-case", 5: "prefix-case", 6: "two-groups-target-first",
         10: "untagged"}


def group(row):
    # CollectionGroups.group takes the first valid prefix in the returned order.
    return next((tag for tag in row.get("Tags") or [] if tag.startswith(PREFIX) and len(tag) > len(PREFIX)), None)


def boxes(rows):
    return [row for row in rows if row["Type"] == "BoxSet"]


def ids(rows):
    return [row["Id"] for row in rows]


def fixtures(s, expected, edges):
    index = {int(row["Name"].split()[-1]): cid for cid, row in expected["viewer"].items()}
    changes = {
        2: dict(Tags=[PREFIX + "Moods & Picks", TARGET]),
        3: dict(Tags=[PREFIX + "new & trending"]),
        5: dict(Tags=["weaselplex group: New & Trending"]),
        6: dict(Tags=[TARGET, PREFIX + "TV Binges"]),
    } if edges else {
        1: dict(ForcedSortName="Zulu tie"),
        7: dict(ForcedSortName="Zulu tie", Tags=["A secondary marker", TARGET]),
        13: dict(ForcedSortName="Alpha first"),
    }
    for i, fields in changes.items():
        path = "/Items/" + index[i]
        item = s.get(path)
        item.update(fields)
        s.post(path, item)
    if not edges:
        artwork = runpy.run_path(str(HERE / "bench-jellyfin-header.py"))["artwork"]
        artwork(s, index[1], "Primary", "64x96", "blue")
        artwork(s, index[1], "Backdrop", "160x90", "green")
    # Untimed, independent sort keys. Never ask for SortName on the timed projection.
    data = s.get("/Items", dict(includeItemTypes="BoxSet", recursive="true",
                                enableUserData="false", fields="SortName,Tags"))["Items"]
    keys = {row["Id"]: row["SortName"].lower() for row in data}
    if set(keys) != set(index.values()):
        raise RuntimeError("Incomplete synthetic collection fixture")
    tags = {row["Id"]: row.get("Tags") or [] for row in data}
    emit(fixture="edge" if edges else "standard", sets=len(keys),
         tied=keys[index[1]] == keys[index[7]], forcedFirst=keys[index[13]] == min(keys.values()),
         tagsAsWritten={CASES[i]: tags[index[i]] == fields["Tags"]
                        for i, fields in changes.items() if "Tags" in fields})
    return index, keys, tags


def shapes(s, role):
    first, status = folder["requests"](s, role, TYPED)["after"]
    first.update(fields="Tags,Overview", imageTypeLimit=1)
    status.update(fields="ChildCount,CanDelete")
    return first, status


def read(s, role, params):
    data, metric = s.call("GET", "/Items", params, user=role)
    return data["Items"], {key: metric[key] for key in ("ms", "bytes")}


def pair(s, role, first, turn):
    # Keep both direct calls adjacent. Reverse the two scopes and rotate the
    # recursive control around them. No concurrent requests to the one CPU.
    replies, costs = {}, {}
    for scope in (("group", "full") if turn % 2 else ("full", "group")):
        request = dict(first, tags=TARGET) if scope == "group" else first
        direct = {k: v for k, v in request.items() if k != "includeItemTypes"}
        queries = [(TYPED, request), (DIRECT, direct)]
        queries.insert(0 if turn % 4 < 2 else 2, (RECURSIVE, dict(request, recursive="true")))
        for mode, params in queries:
            rows, metric = read(s, role, params)
            replies.setdefault(mode, {})[scope] = rows
            costs.setdefault(mode, {})[scope] = metric
        typed = replies[TYPED][scope]
        retry = not boxes(typed) and any(row["Type"] == "CollectionFolder" for row in typed)
        replies.setdefault(APP, {})[scope] = replies[DIRECT if retry else TYPED][scope]
        costs.setdefault(APP, {})[scope] = {
            k: round(v + (costs[DIRECT][scope][k] if retry else 0), 3)
            for k, v in costs[TYPED][scope].items()
        }
    return replies, costs


def compare(rows, target):
    have, want = ids(rows), ids(target)
    return dict(missing=len(set(want) - set(have)), extra=len(set(have) - set(want)),
                duplicates=len(have) - len(set(have)), orderedIds=have == want, identical=rows == target)


def check(replies, expected, fixture):
    index, keys, tags = fixture
    reference = boxes(replies[APP]["full"])
    # The target ranks first when present. Empty is a miss, never a preview.
    target = [row for row in reference if group(row) == TARGET]
    notes = {}
    for mode, reply in replies.items():
        full, raw = boxes(reply["full"]), boxes(reply["group"])
        filtered = [row for row in raw if group(row) == TARGET]
        local = [row for row in full if group(row) == TARGET]
        sorts = [keys.get(row["Id"], "") for row in full]
        by_id = {row["Id"]: row for row in full}
        valid = (len(full) == len(expected) and set(by_id) == set(expected)
                 and sorts == sorted(sorts) and all(sorts))
        bad = sum(any(row.get(k) != expected.get(row["Id"], {}).get(k) for k in ("Name", "Overview"))
                  or (row.get("Tags") or []) != tags.get(row["Id"])
                  or any(row.get(k) is not None for k in ("UserData", "ChildCount", "CanDelete"))
                  for row in full)
        # Both ID equality and full projection equality include tie order.
        notes[mode] = dict(
            full=len(full), tagged=len(raw), filtered=len(filtered), target=len(target),
            nonBoxes=[len(reply[k]) - len(boxes(reply[k])) for k in ("full", "group")],
            folderRoots=[sum(r["Type"] == "CollectionFolder" for r in reply[k]) for k in ("full", "group")],
            fullMembershipAndSort=valid, metadataErrors=bad, fullMatchesApp=full == reference,
            unauthorized=[len(set(ids(rows)) - set(expected)) for rows in (full, raw)],
            rawVsApp=compare(raw, target), filteredVsApp=compare(filtered, target),
            filteredVsOwnBucket=compare(filtered, local) if valid else None,
            art=bool(by_id.get(index[1], {}).get("ImageTags", {}).get("Primary")
                     and by_id[index[1]].get("BackdropImageTags")),
            cases={name: [index[n] in by_id, group(by_id.get(index[n], {})) == TARGET,
                          index[n] in ids(raw), index[n] in ids(filtered)] for n, name in CASES.items()},
        )
    return notes


def check_status(s, role, status, replies, expected):
    # Separate validation only. Never use the delayed pass to infer first-card cost.
    checks = {}
    for mode in (TYPED, DIRECT, RECURSIVE):
        if not boxes(replies[mode]["full"]):
            continue
        params = dict(status)
        if mode == DIRECT:
            del params["includeItemTypes"]
        if mode == RECURSIVE:
            params["recursive"] = "true"
        full = boxes(read(s, role, params)[0])
        tagged = boxes(read(s, role, dict(params, tags=TARGET))[0])
        by_id = {r["Id"]: r for r in full}
        checks[mode] = dict(
            fullIds=ids(full) == ids(boxes(replies[mode]["full"])),
            groupIds=ids(tagged) == ids(boxes(replies[mode]["group"])),
            wrongCount=sum(r.get("ChildCount") != expected.get(r["Id"], {}).get("ChildCount") for r in full),
            wrongMarks=sum(any((r.get("UserData") or {}).get(k) != expected.get(r["Id"], {}).get(k)
                               for k in ("Played", "IsFavorite")) for r in full),
            deleteAllowed=sum(r.get("CanDelete") is True for r in full),
            deleteMissing=sum(r.get("CanDelete") is None for r in full),
            statusChanges=sum(by_id.get(r["Id"]) != r for r in tagged),
        )
    return checks


def median(numbers):
    return round(statistics.median(numbers), 3)


def measure(s, role, state, expected, fixture, samples):
    first, status = shapes(s, role)
    replies, warmup = pair(s, role, first, 0)
    notes = check(replies, expected, fixture)
    emit(state=state, role=role, expected=len(expected), checks=notes,
         status=check_status(s, role, status, replies, expected))
    rounds = []
    for turn in range(1, samples + 1):
        current, costs = pair(s, role, first, turn)
        if current != replies:
            emit(state=state, role=role, changedRound=turn, checks=check(current, expected, fixture))
        rounds.append(costs)
    for mode in (TYPED, DIRECT, RECURSIVE, APP):
        if not rounds:
            continue
        values = [r[mode] for r in rounds]
        deltas = [v["group"]["ms"] - v["full"]["ms"] for v in values]
        emit(state=state, role=role, mode=mode, n=samples,
             median={scope: {k: median(v[scope][k] for v in values) for k in ("ms", "bytes")}
                     for scope in ("group", "full")},
             pairedMedianGroupMinusFullMs=median(deltas), faster=sum(d < 0 for d in deltas),
             groupThenFullMs=median(v["group"]["ms"] + v["full"]["ms"] for v in values),
             warmup=warmup[mode], samples=values)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--samples", type=int, default=10, help="Paired rounds per role, excluding warmup")
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("Expected at least one paired round")
    with lab["offline"]() as s:
        s.configure()
        expected = folder["fixture"](s, 30, 8)
        fixture = fixtures(s, expected, False)
        for role in folder["ROLES"]:
            measure(s, role, "standard", expected[role], fixture, args.samples)
        # No target left for this member, but other groups are still visible.
        s.restrict("limited", [folder["BLOCK"], TARGET])
        allowed = {cid: r for cid, r in expected["limited"].items() if TARGET not in fixture[2][cid]}
        measure(s, "limited", "hidden", allowed, fixture, 0)
        s.restrict("limited", [folder["BLOCK"]])
        fixture = fixtures(s, expected, True)
        for role in folder["ROLES"]:
            measure(s, role, "edge", expected[role], fixture, args.samples)
    emit(complete=True, serviceErrors=0, teardown=True)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        main()
    except (Exception, KeyboardInterrupt) as exc:
        emit(stopped=str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)
        sys.exit(1)
