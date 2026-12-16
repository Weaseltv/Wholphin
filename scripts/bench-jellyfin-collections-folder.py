#!/usr/bin/env python3
"""Compare the two grouped Collections reads on an isolated Jellyfin 10.11.5.

First means the list needed to display cards on a cache miss. Total sums the
two sequential loopback HTTP calls within each visit. This excludes the parent
lookup, Android work, artwork downloads and network latency outside the lab.
Warmups are separate. The server process and its caches persist across rounds.
Stock 10.11.5 can return the library roots for the app's direct, typed request.
Check for this first and keep that failed probe out of the measurements. Run
two explicit controls with identical, independently verified cards and marks.
"""
import argparse
from pathlib import Path
import random
import runpy
import signal
import statistics
import sys

# Reuse the pinned image, loopback client, ephemeral accounts and teardown.
lab = runpy.run_path(str(Path(__file__).with_name("bench-jellyfin-collections.py")))
emit = lab["emit"]
ROLES = ("viewer", "limited")
BLOCK = "Synthetic restricted"
GROUPS = ("Studios", "New & Trending", "Local picks", "TV Binges", None, "Sports")


def fixture(s, count, width):
    """Share a varied pool of titles, averaging width links per box set."""
    lab["seed"](s, 2 * width, width // 2)
    items = s.get("/Items", dict(includeItemTypes="Movie,Series", recursive="true",
                                 enableImages="false", enableUserData="false"))["Items"]
    ids = {item["Name"]: item["Id"] for item in items}
    names = sorted(ids)
    if len(names) != 2 * width + 2 + width // 2:
        raise RuntimeError("Incomplete movie and series fixture")

    def restricted(name):
        return name.startswith("Film") and int(name[-4:]) % 4 == 1

    family = [name for name in names if name.startswith("Film") and not restricted(name)]
    expected = {role: {} for role in ROLES}
    s.restrict("limited", [BLOCK])
    # Reverse creation order to make a missing SortName sort observable.
    for i in reversed(range(count)):
        size = (width // 2, width // 2, width, 3 * width // 2, 3 * width // 2)[i % 5]
        members = (family[i * size:(i + 1) * size] if i < 2
                   else random.Random(i).sample(names, size))
        title = f"Collection {i:03d}"
        overview = f"Synthetic selection {i:03d}"
        group = GROUPS[i % len(GROUPS)]
        tags = ["WeaselPlex Group: " + group] if group else []
        if i % 5 == 4:
            tags.append(BLOCK)
        cid = s.post("/Collections", params=dict(name=title,
                     ids=",".join(ids[name] for name in members)))["Id"]
        path = "/Items/" + cid
        item = s.get(path)
        item.update(Tags=tags, Overview=overview)
        s.post(path, item)
        for position, role in enumerate(ROLES):
            if role == "limited" and BLOCK in tags:
                continue
            params = dict(userId=s.users[role])
            favorite = i == 1 - position
            if favorite:
                s.call("POST", "/UserFavoriteItems/" + cid, params, user=role)
            if i == position:
                for name in members:
                    s.call("POST", "/UserPlayedItems/" + ids[name], params, user=role)
            visible = sum(role == "viewer" or not restricted(name) for name in members)
            expected[role][cid] = dict(Name=title, Type="BoxSet", Tags=sorted(tags), Overview=overview,
                                       ChildCount=visible, IsFavorite=favorite, Played=i == position)
    return expected


def requests(s, role, mode):
    uid = s.users[role]
    views, _ = s.call("GET", "/UserViews", dict(userId=uid), user=role)
    folders = [v["Id"] for v in views["Items"] if v.get("CollectionType") == "boxsets"]
    if len(folders) != 1:
        raise RuntimeError(f"Expected one Collections folder for {role}")
    parent = folders[0]
    common = dict(userId=uid, parentId=parent, excludeItemIds=parent, includeItemTypes="BoxSet",
                  recursive="false", sortBy="SortName", sortOrder="Ascending", enableTotalRecordCount="false")
    if mode == "direct-folder":
        del common["includeItemTypes"]
    elif mode == "typed-recursive":
        common["recursive"] = "true"
    elif mode != "typed-direct":
        raise ValueError(mode)
    cards = dict(**common, enableUserData="false", enableImageTypes="Primary,Thumb,Backdrop,Logo")
    status = dict(**common, enableImages="false")
    # CollectionFolderViewModel with PerfFeatures.collections, before at c4ac6343.
    return {
        "before": (dict(**cards, fields="Tags,ChildCount,CanDelete,Overview"), status),
        "after": (dict(**cards, fields="Tags,CanDelete,Overview"), dict(**status, fields="ChildCount")),
    }


def visit(s, role, variant, queries, expected):
    order = sorted(expected, key=lambda cid: expected[cid]["Name"])
    passes = []
    metrics = {}
    for phase, params in zip(("first", "status"), queries):
        result, metrics[phase] = s.call("GET", "/Items", params, user=role)
        rows = result["Items"]
        if [r["Id"] for r in rows] != order:
            raise RuntimeError(f"{role} {variant} {phase} unexpected membership or order ({len(rows)} cards)")
        passes.append(rows)
    cards, statuses = passes
    for card, status in zip(cards, statuses):
        want = expected[card["Id"]]
        where = f"{role} {variant} {want['Name']}"
        if (any(card.get(k) != want[k] for k in ("Name", "Type", "Overview"))
                or sorted(card.get("Tags") or []) != want["Tags"] or card.get("UserData") is not None):
            raise RuntimeError(f"{where} incorrect first-pass metadata")
        source, other = (card, status) if variant == "before" else (status, card)
        if source.get("ChildCount") != want["ChildCount"] or other.get("ChildCount") is not None:
            raise RuntimeError(f"{where} expected {want['ChildCount']} titles on the count pass")
        marks = status.get("UserData") or {}
        for key in ("IsFavorite", "Played"):
            if marks.get(key) != want[key]:
                raise RuntimeError(f"{where} incorrect {key}")
    metrics["total"] = {k: round(metrics["first"][k] + metrics["status"][k], 3)
                        for k in ("ms", "cpu", "bytes")}
    # Compare the entire first projection (including CanDelete and image tags)
    # and all user data, ignoring only where the independently checked count arrived.
    return metrics, [{k: v for k, v in card.items() if k != "ChildCount"} for card in cards], [
        row["UserData"] for row in statuses]


def modes(s, role, expected):
    direct = requests(s, role, "typed-direct")["before"][0]
    rows = s.call("GET", "/Items", direct, user=role)[0]["Items"]
    if [r["Id"] for r in rows] == sorted(expected, key=lambda cid: expected[cid]["Name"]):
        return ("typed-direct",)
    # Require the exact known root names, including the built-in Playlists folder.
    if sorted(row["Name"] for row in rows) != ["Collections", "Playlists", "films", "shows"]:
        raise RuntimeError(f"{role} unexpected direct listing")
    emit(role=role, probe="typed-direct", libraryRoots=len(rows), accepted=False)
    return ("direct-folder", "typed-recursive")


def measure(s, role, mode, expected, samples):
    shapes = requests(s, role, mode)
    pairs = []
    for turn in range(samples + 1):
        pair = {}
        reference = None
        for variant in (reversed(shapes) if turn % 2 else shapes):
            pair[variant], cards, marks = visit(s, role, variant, shapes[variant], expected)
            if reference is not None and reference != (cards, marks):
                raise RuntimeError(f"{role} first-pass projection or status mismatch")
            reference = (cards, marks)
        pairs.append(pair)
        print(f"{role} {turn}/{samples}", file=sys.stderr, flush=True)
    warmup, *timed = pairs
    for phase in ("first", "status", "total"):
        medians = {variant: {k: statistics.median(p[variant][phase][k] for p in timed)
                             for k in ("ms", "cpu", "bytes")} for variant in shapes}
        deltas = [p["after"][phase]["ms"] - p["before"][phase]["ms"] for p in timed]
        emit(role=role, mode=mode, phase=phase, cards=len(expected), links=sum(r["ChildCount"] for r in expected.values()),
             n=samples, failures=0, median=medians, pairedMedianDeltaMs=round(statistics.median(deltas), 3),
             warmup={v: warmup[v][phase] for v in shapes},
             samples=[{v: p[v][phase] for v in p} for p in timed])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--small", action="store_true", help="10 sets averaging eight titles instead of 40 averaging 20")
    parser.add_argument("--samples", type=int, default=6, help="Paired rounds per viewer after warmup")
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("Expected at least one measured round")
    with lab["offline"]() as s:
        s.configure()
        expected = fixture(s, 10, 8) if args.small else fixture(s, 40, 20)
        for role in ROLES:
            for mode in modes(s, role, expected[role]):
                measure(s, role, mode, expected[role], args.samples)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        main()
    except (Exception, KeyboardInterrupt) as exc:
        emit(failures=1, stopped=str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)
        sys.exit(1)
