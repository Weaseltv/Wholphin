#!/usr/bin/env python3
"""Compare Jellyfin's item-cache capacities on the same disposable, offline box set."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import importlib.util
from pathlib import Path
import signal
import subprocess
import sys
from time import perf_counter_ns


# Use the pinned lab, including its Docker isolation, failure handling and generated accounts.
sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("lab", Path(__file__).with_name("bench-jellyfin-collections.py"))
lab = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lab)

# Keep the tmpfs library through controlled Jellyfin restarts. The parent shell is now PID 1.
lab.BOOT = lab.BOOT.replace("exec /jellyfin/jellyfin", """
while true; do
    /jellyfin/jellyfin &
    echo $! >/tmp/jellyfin.pid
    wait "$!" || exit 1
done
""")
lab.CLIENT = lab.CLIENT.replace("/proc/1/stat", "/proc/$(cat /tmp/jellyfin.pid)/stat")
TAG = "WeaselPlex Streaming"


def restart(s, capacity):
    config = s.get("/System/Configuration")
    config["CacheSize"] = capacity
    s.post("/System/Configuration", config)
    # LibraryManager constructs its cache once. Wait for a different PID before probing readiness.
    lab.docker("exec", s.cid, "sh", "-ec", """
        pid=$(cat /tmp/jellyfin.pid)
        kill -TERM "$pid"
        for i in $(seq 1 60); do
            if [ "$(cat /tmp/jellyfin.pid)" != "$pid" ]; then break; fi
            sleep 1
        done
        test "$(cat /tmp/jellyfin.pid)" != "$pid"
    """ + lab.READY)
    if s.get("/System/Configuration")["CacheSize"] != capacity:
        raise RuntimeError("Jellyfin did not persist the requested cache size")


def memory(s, phase):
    # Includes the tmpfs library, not just the process. Report snapshots, not per-object estimates.
    data = lab.docker("exec", s.cid, "sh", "-ec", """
        awk '/^VmRSS:/ {print $2}' /proc/$(cat /tmp/jellyfin.pid)/status
        cat /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.peak
    """)
    rss, current, peak = map(int, data.split())
    lab.emit(phase=phase, rssMiB=round(rss / 1024, 1), cgroupMiB=round(current / 2**20, 1),
             peakMiB=round(peak / 2**20, 1))


def read(s, cid, role, method, expected):
    routes = lab.shapes(s.users[role], cid)
    if method == "ordered":
        path, params = routes["lean"]
        params["fields"] = "Etag,SortName"
    else:
        path, params = routes[method]
    data, metric = s.call("GET", path, params, user=role)
    items = data["Items"]
    if method == "current":
        if items or data["TotalRecordCount"] != len(expected):
            raise RuntimeError(f"Wrong {role} count for {method}")
    elif ([r["Id"] for r in items] != expected or
          any(r["Type"] not in ("Movie", "Series") for r in items)):
        raise RuntimeError(f"Wrong {role} typed membership or order for {method}")
    if method == "ordered" and not all(r.get("Etag") and r.get("SortName") for r in items):
        raise RuntimeError("Incomplete item projection")
    return items, metric


def measure(s, cid, expected, capacity, samples):
    # The first count after restarting the process is a separate observation.
    _, cold = read(s, cid, "viewer", "current", expected["viewer"])
    lab.emit(capacity=capacity, cold=cold)
    routes = [(role, "current") for role in expected]
    if capacity > 100:
        routes += [(role, "ordered") for role in expected]
    times = {route: [] for route in routes}
    for turn in range(samples + 1):
        offset = (turn // 2) % len(routes)
        order = routes[offset:] + routes[:offset]
        for role, method in reversed(order) if turn % 2 else order:
            _, metric = read(s, cid, role, method, expected[role])
            times[role, method].append(metric)
        print(f"CacheSize={capacity} round {turn}/{samples}", file=sys.stderr, flush=True)
    for (role, method), rows in times.items():
        lab.report(f"{capacity}-{role}", method, len(expected[role]), [], rows)
    memory(s, f"after-{capacity}")


def listing(s, role, kinds, cid=None):
    params = dict(userId=s.users[role], recursive="true", includeItemTypes=kinds, tags=TAG,
                  fields="Tags,Overview,SortName,Etag,ProviderIds,Genres,Taglines",
                  enableUserData="false", enableTotalRecordCount="false")
    if cid is not None:
        params["ids"] = cid
    result, metrics = s.call("GET", "/Items", params, user=role)
    return result["Items"], metrics


def open_pairs(s, ids, cid, initial, samples):
    """Run the two requests from each Android service open together on isolated loopback."""
    def check_fixture(stage):
        path, params = lab.shapes(s.users["viewer"], cid)["current"]
        reply = s.call("GET", path, params, user="viewer")[0]
        actual = reply["TotalRecordCount"]
        print(f"{stage} reference total {actual}/{len(initial)}", file=sys.stderr, flush=True)
        if actual != len(initial):
            raise RuntimeError(f"Fixture membership mismatch at {stage}")

    check_fixture("created")
    service_ids = {cid}
    for i in range(15):
        links = [ids[f"Film{i:04d}"], ids[f"Show{i % 8:04d}"]]
        service_ids.add(s.post("/Collections", params={"name": f"Other {i}", "ids": ",".join(links)})["Id"])
    if len(service_ids) != 16:
        raise RuntimeError("Expected 16 separate service tiles")
    for service in sorted(service_ids):
        path = "/Items/" + service
        tile = s.get(path)
        tile.update(Tags=[TAG], Overview="Synthetic service")
        s.post(path, tile)
    check_fixture("tagged")
    restart(s, 50_000)
    viewer = set(initial)
    limited = viewer - {mid for name, mid in ids.items() if name.startswith("Film") and int(name[-4:]) % 4 == 1}

    # Each client owns one pipe to a dedicated curl loop inside this same disposable container.
    # Neither per-request CPU reading can be attributed to one call while the calls overlap.
    with subprocess.Popen([*lab.DOCKER, "exec", "-i", s.cid, "bash", "-c", lab.CLIENT],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as pipe:
        second = lab.Lab(s.cid, pipe)
        second.auth, second.users = s.auth.copy(), s.users.copy()
        with ThreadPoolExecutor(max_workers=2) as pool:
            for role, expected in (("viewer", viewer), ("limited", limited)):
                path, count = lab.shapes(s.users[role], cid)["current"]
                for turn in range(samples + 1):
                    header = None
                    for candidate in ((False, True) if turn % 2 else (True, False)):
                        started = perf_counter_ns()
                        listing_task = pool.submit(listing, s, role, "BoxSet", cid if candidate else None)
                        count_task = pool.submit(second.call, "GET", path, dict(count, limit=int(candidate)), user=role)
                        tiles, head = listing_task.result()
                        reply, check = count_task.result()
                        elapsed = (perf_counter_ns() - started) / 1e6
                        target_ids = {cid} if candidate else service_ids
                        if len(tiles) != len(target_ids) or {t["Id"] for t in tiles} != target_ids:
                            raise RuntimeError("Unexpected visible services")
                        selected = next(t for t in tiles if t["Id"] == cid)
                        if TAG not in selected["Tags"] or (header is not None and selected != header):
                            raise RuntimeError("The service header changed within a pair")
                        header = selected
                        first = reply["Items"]
                        if (reply["TotalRecordCount"] != len(expected) or len(first) != int(candidate) or
                                any(t["Id"] not in expected or t["Type"] not in {"Movie", "Series"} for t in first)):
                            lab.emit(case="rejected", role=role, expected=len(expected), pair=turn,
                                     actual=reply["TotalRecordCount"], requested=int(candidate), items=len(first),
                                     allowed=all(t["Id"] in expected for t in first),
                                     typed=all(t["Type"] in {"Movie", "Series"} for t in first))
                            raise RuntimeError("Unexpected first member or authorized total")
                        lab.emit(case="service_open", role=role, expected=len(expected), pair=turn,
                                 variant="after" if candidate else "before", elapsed_ms=round(elapsed, 3),
                                 check_ms=check["ms"], check_bytes=check["bytes"],
                                 header_ms=head["ms"], header_bytes=head["bytes"])
    lab.emit(case="service_open", failures=0, measured_requests=samples * 8, warmup_requests=8)


def experiment(s, ids, cid, initial, samples):
    if s.get("/System/Configuration")["CacheSize"] != 100:
        raise RuntimeError("Unexpected initial item cache size")
    parent = "/Items/" + cid
    tile = s.get(parent)
    tile.update(Tags=[TAG], Overview="Synthetic service")
    s.post(parent, tile)
    names = {mid: name for name, mid in ids.items()}
    ordered = sorted(initial, key=lambda mid: (int(names[mid][-4:]) // 2, names[mid]))
    limited = [mid for mid in ordered if not (names[mid].startswith("Film") and int(names[mid][-4:]) % 4 == 1)]
    expected = {"viewer": ordered, "limited": limited}
    for capacity in (100, 4096):
        print(f"Restarting at CacheSize={capacity}", file=sys.stderr, flush=True)
        restart(s, capacity)
        memory(s, f"start-{capacity}")
        measure(s, cid, expected, capacity, samples)
        for role in expected:
            times = []
            for _ in range(samples + 1):
                tiles, metric = listing(s, role, "BoxSet")
                if [item["Id"] for item in tiles] != [cid]:
                    raise RuntimeError("Tagged service not listed")
                times.append(metric)
            lab.report(f"{capacity}-{role}", "tagged-tile", 1, [], times)
    matches, _ = listing(s, "viewer", "Movie,Series")
    lab.emit(query="same-tag-on-titles", matches=len(matches), linked=len(ordered))
    exercise(s, cid, ids, initial)


def exercise(s, cid, ids, initial):
    """Compare linked titles before/after real API edits while the item cache is warm."""
    members = set(initial)
    names = {mid: name for name, mid in ids.items()}
    days = {mid: int(name[-4:]) // 2 for mid, name in names.items()}
    extra, replacement = sorted(set(names) - members, key=names.get)
    path = f"/Collections/{cid}/Items"
    original_policy = s.get("/Users/" + s.users["viewer"])["Policy"]
    previous = None

    def check(state, role="viewer", *, restricted=False, blocked=None, overview=None):
        nonlocal previous
        tiles, _ = listing(s, role, "BoxSet")
        if [r["Id"] for r in tiles] != [cid]:
            raise RuntimeError("Service no longer visible in " + state)

        def permitted(mid):
            name = names[mid]
            return name != blocked and not (restricted and name.startswith("Film") and int(name[-4:]) % 4 == 1)

        expected = sorted(filter(permitted, members), key=lambda mid: (days[mid], names[mid]))
        _, count = read(s, cid, role, "current", expected)
        rows, ordered = read(s, cid, role, "ordered", expected)
        bulk, full = read(s, cid, role, "bulk", expected)
        for item in rows + bulk:
            expected_type = "Movie" if names[item["Id"]].startswith("Film") else "Series"
            if item["Type"] != expected_type:
                raise RuntimeError("Unexpected title type in " + state)
        if overview and next(r for r in bulk if r["Id"] == replacement).get("Overview") != overview:
            raise RuntimeError("Metadata edit missing from refreshed list")
        fields = ("Id", "Type", "PremiereDate", "SortName", "Name", "Etag")
        projection = [tuple(r.get(k) for k in fields) for r in rows]
        signals = (tiles[0]["Etag"], tuple(expected), tuple(projection))
        changes = [v != old for v, old in zip(signals, previous)] if previous else [None] * 3
        previous = signals
        lab.emit(state=state, role=role, count=len(rows), movies=sum(r["Type"] == "Movie" for r in rows),
                 tileChanged=changes[0], orderOrIdsChanged=changes[1], projectionChanged=changes[2],
                 countMs=count["ms"], orderedMs=ordered["ms"], bulkMs=full["ms"])

    def link(mid, remove=False):
        s.call("DELETE" if remove else "POST", path, {"ids": mid})
        if remove:
            members.remove(mid)
        else:
            members.add(mid)

    def update(mid, **changes):
        item_path = "/Items/" + mid
        item = s.get(item_path)
        item.update(changes)
        s.post(item_path, item)

    check("other-profile", "limited", restricted=True)
    check("original")
    link(extra)
    check("added")
    link(extra, remove=True)
    check("removed")
    link(ids["Film0023"], remove=True)
    link(replacement)
    check("swapped")
    update(replacement, PremiereDate="2023-12-30T00:00:00.0000000Z", ProductionYear=2023)
    days[replacement] = 2
    check("reordered")
    update(replacement, Overview="Changed synopsis")
    check("metadata", overview="Changed synopsis")
    episode = s.get("/Items", dict(parentId=ids["Show0000"], includeItemTypes="Episode",
                                   recursive="true", limit=1))["Items"][0]
    s.post(path, params={"ids": episode["Id"]})
    check("linked-episode")
    s.call("DELETE", path, {"ids": episode["Id"]})
    check("unlinked-episode")
    s.restrict("viewer", ["filter0010"])
    check("restricted", restricted=True, blocked="Film0010")
    s.restrict("viewer", ["filter0011"])
    check("policy-swap", restricted=True, blocked="Film0011")
    update(ids["Film0010"], Tags=["filter0011"])
    update(ids["Film0011"], Tags=[])
    check("tag-swap", restricted=True, blocked="Film0010")

    # A successful listing without the service ends validation. Never query unlisted parents.
    for name, changes in [("tile-blocked", dict(BlockedTags=[TAG])),
                          ("no-libraries", dict(EnableAllFolders=False, EnabledFolders=[]))]:
        s.post("/Users/" + s.users["viewer"] + "/Policy", {**original_policy, **changes})
        tiles, _ = listing(s, "viewer", "BoxSet")
        if tiles:
            raise RuntimeError("Expected no service tiles in " + name)
        lab.emit(state=name, visibleTiles=0)
    memory(s, "after-edits")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--small", action="store_true", help="Use 25 movies and eight series")
    parser.add_argument("--samples", type=int, default=10, help="Timed rounds after warmup")
    parser.add_argument("--open-pairs", action="store_true",
                        help="Compare concurrent service header and member-count requests at 50,000 cache entries")
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("Expected at least one measured round")
    with lab.offline() as s:
        s.configure()
        sizes = (25, 8) if args.small else (1737, 559)
        lab.seed(s, *sizes)
        run = open_pairs if args.open_pairs else experiment
        run(s, *lab.create(s, *sizes), args.samples)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        main()
    except (Exception, KeyboardInterrupt) as exc:
        lab.emit(failures=1, stopped=str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)
        sys.exit(1)
