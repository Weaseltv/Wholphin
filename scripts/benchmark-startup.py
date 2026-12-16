#!/usr/bin/env python3
"""Run isolated WeaselPlex navigation trials on a local emulator. Output is JSON Lines."""
import argparse
import contextlib
import json
import math
import re
import queue
import threading
import secrets
import statistics
import subprocess
import time
from pathlib import Path

from benchmark_fixture import Fixture, MEDIA, REQUESTS, serve

PACKAGE = "tv.theweasel.weaselplex.benchmark"
COMPONENT = PACKAGE + "/com.github.damontecres.wholphin.MainActivity"
DRAWER_ROUTES = {"drawer_movies": "movies", "drawer_shows": "shows", "drawer_collections": "collections"}
ROUTES = ("chooser", "home", "collections", "streaming", "filters", "movies", "shows",
          "details", "search", "empty", "requests", *DRAWER_ROUTES)
TRACE = re.compile(r"run=(\d+) event=([a-z][a-z0-9_]{0,47}) t_ms=(\d+) dt_ms=(\d+) "
                   r"requests=(\d+) bytes=(\d+) cancelled=(\d+) stalls=(\d+) heap_kb=(\d+)(?: frames=(\d+))?")
FIELDS = ("run", "event", "t_ms", "dt_ms", "requests", "bytes", "cancelled", "stalls", "heap_kb")


def emit(**data):
    print(json.dumps(data, separators=(",", ":")), flush=True)


def target(serial):
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise ValueError("Only a local test emulator is allowed")

    prefix = ["adb", "-H", "127.0.0.1", "-P", "5037", "-s", serial]

    def adb(*args):
        try:
            return subprocess.run(
                prefix + list(args),
                text=True, capture_output=True, check=True, timeout=120,
            ).stdout.strip()
        except (OSError, subprocess.SubprocessError) as exc:
            raise RuntimeError("Local ADB command failed") from exc

    is_emulator = any(adb("shell", "getprop", prop) == "1" for prop in ("ro.kernel.qemu", "ro.boot.qemu"))
    if not is_emulator or adb("shell", "getprop", "ro.hardware") not in {"ranchu", "goldfish"}:
        raise RuntimeError("Target is not a local test emulator")
    if not adb("shell", "pm", "path", PACKAGE).startswith("package:"):
        raise RuntimeError("Install the isolated benchmark build on the emulator first")
    touch = adb("shell", "dumpsys window | sed -n '/mInTouchMode=/p'")
    if "mInTouchMode=false" not in touch or "mInTouchMode=true" in touch:
        raise RuntimeError("Can't confirm touch mode is off. Use the emulator D-pad on the launcher before testing")
    adb.prefix = prefix
    return adb


def art_state(adb):
    """Only preserve compiler state. Discard paths, installation metadata and timestamps."""
    info = adb("shell", "dumpsys", "package", PACKAGE)
    states = re.findall(r"^\s*(x86_64|x86|arm64|arm):\s+\[status=([a-z0-9-]+)\]", info, re.M)
    return ",".join(sorted({abi + "/" + mode for abi, mode in states})) or "unreported"


def fingerprint(adb):
    apk = adb("shell", "pm", "path", PACKAGE)
    match = re.fullmatch(r"package:(/data/app/[A-Za-z0-9~_=./+-]+/base\.apk)", apk)
    if not match:
        raise RuntimeError("Expected one installed benchmark base APK")
    digest = adb("shell", "sha256sum", match[1]).split()
    if len(digest) != 2 or digest[1] != match[1] or not re.fullmatch("[0-9a-f]{64}", digest[0]):
        raise RuntimeError("Unable to identify installed benchmark APK")
    return digest[0]


@contextlib.contextmanager
def stream_log(adb, pid):
    """One PID-filtered stream. Never save unfiltered Android logs or start shells on each tick."""
    command = adb.prefix + ["exec-out", "logcat", "--pid=" + pid, "-v", "raw", "WPPerf:I", "WPBench:I", "*:S"]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          text=True, errors="replace") as proc:
        lines = queue.Queue()

        def read():
            for line in proc.stdout:
                lines.put(line.strip())
            lines.put(None)

        reader = threading.Thread(target=read, daemon=True)
        reader.start()
        try:
            yield lines
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
            reader.join(timeout=3)


def trace(lines):
    events = []
    for line in lines.splitlines():
        if re.search(r"\b(connection_error|auth_error|rate_limited)\b", line):
            raise RuntimeError("App reported an HTTP, authentication or connection failure")
        match = TRACE.fullmatch(line)
        if match:
            events.append({key: int(x) if x.isdecimal() else x for key, x in
                           zip((*FIELDS, "frames"), match.groups()) if x is not None})
    return events


def launch(adb, fixture, route, mode, profile, timeout, *, verify_only=False):
    token = secrets.token_hex(8)
    fixture.check()
    result = adb("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-n", COMPONENT,
                 "--es", "sample", token, "--es", "route", route, "--es", "mode", mode,
                 "--es", "profile", profile, "--es", "membership", fixture.membership)
    fixture.check()
    total = re.search(r"^TotalTime:\s*(\d+)", result, re.M)
    # Software emulation can exceed Android's own launch clock before Application.onCreate.
    # Only an explicitly untimed diagnostic can keep waiting for the driver in that case.
    timed = "Status: ok" in result and total is not None
    if "Warning:" in result or "Error:" in result or not (timed or (verify_only and "Status: timeout" in result)):
        raise RuntimeError("Android did not report a fresh activity launch")
    pid = adb("shell", "pidof", PACKAGE)
    if not pid.isdecimal():
        raise RuntimeError("Benchmark process missing")
    deadline = time.monotonic() + timeout
    ready, events, build = None, [], None
    with stream_log(adb, pid) as lines:
        while time.monotonic() < deadline:
            fixture.check()
            if ready is not None and time.monotonic() - ready >= 1:
                break
            try:
                line = lines.get(timeout=.1)
            except queue.Empty:
                continue
            if line is None:
                raise RuntimeError("Log stream disconnected")
            events.extend(trace(line))
            match = re.fullmatch(token + r" started version=(\d+) disabled=([a-z,]+)(?: compilation=(debug|optimized))?", line)
            if match:
                build = dict(version_code=int(match[1]), disabled=match[2], compilation=match[3] or "debug")
            if line == token + " failed":
                raise RuntimeError("Benchmark driver rejected the sample")
            if line == token + " ready":
                ready = time.monotonic()
        else:
            markers = ",".join(e["event"] for e in events[-8:]) or "none"
            raise RuntimeError(f"No verified result before deadline. Last markers {markers}")
    fixture.check()
    if not build or adb("shell", "pidof", PACKAGE) != pid:
        raise RuntimeError("Missing benchmark build identity or process stopped")
    if not fixture.snapshot()["chooser"] and mode != "restore":
        raise RuntimeError("Missing synthetic chooser")
    if route != "chooser" and not any(e["event"] == "sample_ready" for e in events):
        raise RuntimeError("Incomplete timing trace")
    return None if verify_only else int(total[1]), events, build, token


def verify_home(adb, options):
    """One untimed first sign-in. No benchmark rows, pooling or retry on failure."""
    if adb("shell", "pm", "clear", PACKAGE) != "Success":
        raise RuntimeError("Cannot reset isolated package")
    fixture = Fixture("adult", 0)
    with routed(adb, fixture):
        _, events, build, _ = launch(adb, fixture, "home", "signin", "adult", options.timeout, verify_only=True)
        validate_build(build, options.variant)
        if fixture.snapshot()["signins"] != 1 or not any(e["event"] == "home_card_focused" for e in events):
            raise RuntimeError("Expected exactly one synthetic sign-in and focus on a Home card")
    emit(kind="diagnostic", home_verified=True, build=build)


ENDPOINTS = {"home": "home_card_focused", "collections": "first_focused_card",
             "movies": "first_focused_card", "shows": "first_focused_card",
             "details": "play_focused", "streaming": "streaming_title", "filters": "streaming_title",
             "requests": "requests_entry", "search": "search_result", "empty": "search_empty"}

# Primary flag for each action and other flags that can directly change the timed bind.
# Requests is an unguarded control. A different build can still affect background work.
ROUTE_FLAGS = {
    "chooser": {"home"}, "home": {"home", "streaming"}, "streaming": {"streaming"},
    "filters": {"streaming"}, "collections": {"collections", "group", "navigation"},
    "movies": {"navigation", "streaming"}, "shows": {"navigation", "streaming"},
    "details": {"navigation", "streaming"}, "search": {"search", "streaming"},
    "empty": {"search"}, "requests": set(),
}
# The control queue is empty. Only destinations which bind posters during the measured
# action exercise the independent card hierarchy switch.
for card_route in ("home", "streaming", "filters", "collections", "movies", "shows", "details", "search"):
    ROUTE_FLAGS[card_route].add("cards")
for drawer_route, library_route in DRAWER_ROUTES.items():
    ENDPOINTS[drawer_route] = ENDPOINTS[library_route]
    ROUTE_FLAGS[drawer_route] = ROUTE_FLAGS[library_route]


def metrics(events, route, state, profile, membership="same"):
    if route == "chooser":
        return []
    name = "benchmark_" + route
    if profile == "switched":
        name = "benchmark_switch"
    elif route == "home" and state != "warm":
        name = "process_launch"
    elif route in ("search", "empty"):
        name = "benchmark_edit"
    actions = [name] if route != "filters" else ["benchmark_filter_" + n for n in "120"]
    if route == "filters":
        # Verify the full list that the final set of button presses starts from.
        # A warm trial also opens the page once to prime it.
        opens = [e["run"] for e in events if e["event"] == name]
        opened = [e for e in events if opens and e["run"] == opens[-1]]
        opening = [e["event"] for e in opened]
        if "streaming_tile_joined" in opening:
            raise RuntimeError("Unexpected prepared streaming tile")
        if ("streaming_publish" not in opening or "first_membership_verified" not in opening
                or opening.index("streaming_publish") >= opening.index("first_membership_verified")):
            raise RuntimeError("Missing verified list before filters")
        events = events[1 + max(i for i, e in enumerate(events) if e["run"] == opens[-1]
                                and e["event"] == "first_membership_verified"):]
        if [e["event"] for e in events if e["event"].startswith("benchmark_filter_")] != actions:
            raise RuntimeError("Expected one Movies, Shows and All sequence on the final visit")
    result = []
    for action in actions:
        starts = [e for e in events if e["event"] == action]
        if not starts:
            raise RuntimeError("Missing action timing")
        run = [e for e in events if e["run"] == starts[-1]["run"]]
        end = "filter_ready" if route == "filters" else "sample_ready"
        if not any(e["event"] == end for e in run):
            raise RuntimeError("No verified action completion")
        endpoint = ENDPOINTS[route]
        markers = [e["event"] for e in run]
        # A type button can select a verified list synchronously without a service
        # publication. Both paths bind the new grid and report a title at pre-draw.
        anchor = {"streaming": "streaming_publish", "filters": "streaming_grid_bound"}.get(route)
        if anchor and anchor not in markers:
            raise RuntimeError(f"Missing streaming stage {anchor}")
        if profile == "switched" and "profile_picked" not in markers:
            raise RuntimeError("Missing saved-profile chooser action")
        if route in DRAWER_ROUTES and markers.count("drawer_clicked") != 1:
            raise RuntimeError("Missing side-menu selection")
        start = markers.index(anchor) if anchor else 0
        if endpoint not in markers[start:]:
            raise RuntimeError(f"Missing actionable marker {endpoint}")
        visible = markers.index(endpoint, start)
        if route in DRAWER_ROUTES and markers.index("drawer_clicked") >= visible:
            raise RuntimeError("Card focus came before side-menu selection")
        if route == "filters" and "streaming_publish" in markers and markers.index("streaming_publish") > visible:
            raise RuntimeError("Filter check accepted a title before the selected list arrived")
        if route == "filters" and visible > markers.index(end):
            raise RuntimeError("Filter check completed before the selected titles were drawn")
        elapsed = run[visible]["dt_ms"]
        if route == "home" and profile == "adult":
            saved = any(e["event"] == "saved_home_ready" for e in run)
            if state == "disk" and not saved:
                raise RuntimeError("Saved Home did not render")
            if state == "empty" and saved:
                raise RuntimeError("Unexpected Home snapshot")
        if route == "streaming":
            if "streaming_tile_joined" in markers:
                raise RuntimeError("Unexpected prepared streaming tile")
            if "first_membership_verified" not in markers:
                raise RuntimeError("Missing first streaming publication verification")
            expected = "streaming_bulk_start" if membership != "same" or state == "empty" else (
                "streaming_disk_hit" if state == "disk" else "streaming_memory_hit")
            if not any(e["event"] == expected for e in run):
                raise RuntimeError("Streaming cache state did not match scenario")
        observation = dict(action=action, endpoint=endpoint, ms=elapsed, timeline=run)
        if route in {"search", "empty"}:
            observation["index_wait"] = "observed" if "search_index_wait" in markers else "none_recorded"
        if route == "details":
            if "details_verified" not in markers or markers.index("details_verified") > markers.index(end):
                raise RuntimeError("Movie details were not verified before completion")
            observation["details"] = "remembered" if "movie_remembered" in markers else "fresh"
            observation["verified_ms"] = max(elapsed, run[markers.index("details_verified")]["dt_ms"])
        held = "library_reused" in markers
        library = DRAWER_ROUTES.get(route, route)
        if library in {"collections", "movies", "shows"}:
            if held and state != "warm":
                raise RuntimeError("Unexpected retained page on first visit")
            if state == "warm":
                # Retaining a view and rebuilding it from saved rows are separate
                # cases. Both need a fresh card focus on this navigation trip.
                observation["page"] = "retained" if held else "rebuilt"
        if library == "collections" and not held:
            expected = "collections_memory" if state == "warm" else "collections_cold"
            if not any(e["event"] == expected for e in run):
                raise RuntimeError("Collections cache state did not match scenario")
        if library == "collections":
            if "collections_verified" not in markers or markers.index("collections_verified") >= markers.index(end):
                raise RuntimeError("Complete Collections grid was not verified before completion")
            prefix = "collections_prefix_verified" in markers
            if prefix and (state == "warm" or "collections_group_shown" not in markers
                           or not markers.index("collections_group_shown") < markers.index("collections_prefix_verified")
                           < markers.index("collections_verified")):
                raise RuntimeError("Unexpected partial Collections grid")
            observation["opening"] = "group" if prefix else "complete"
            observation["complete_ms"] = max(elapsed, run[markers.index("collections_verified")]["dt_ms"])
        result.append(observation)
    if route == "filters":
        # Preserve the opening proof for offline validation, outside the measured
        # filter timelines, so it never contributes to their traffic or latency.
        result[0]["verified_open"] = opened
    return result


@contextlib.contextmanager
def routed(adb, fixture):
    # A distinct server pair per process isolates outstanding delayed writes and open
    # streams. Only expected disconnects during our own force-stop are suppressed.
    with contextlib.ExitStack() as stack:
        for service in (MEDIA, REQUESTS):
            port = stack.enter_context(serve(fixture, service))
            adb("reverse", "--no-rebind", f"tcp:{service}", f"tcp:{port}")
            stack.callback(adb, "reverse", "--remove", f"tcp:{service}")
        stack.callback(adb, "shell", "am", "force-stop", PACKAGE)
        stack.callback(fixture.closing.set)
        yield
        fixture.check()
    fixture.check()


def check_membership(counts, state, membership):
    # A warm process includes the initial uncached visit and the measured reopen.
    expected = {"empty": (0, 1), "warm": (1, 1), "disk": (1, int(membership != "same"))}
    if (counts.get("validation", 0), counts.get("members", 0)) != expected[state]:
        raise RuntimeError("Unexpected validation or full membership request count")


def prepare_cache(adb, operation):
    """Only the emulator APK can check or reset its own cache, after primer shutdown."""
    if operation not in {"empty", "saved-home", "kid-home", "streaming-collections", "search-index"}:
        raise ValueError("Unknown fixture cache")
    component = PACKAGE + "/com.github.damontecres.wholphin.BenchmarkCache"
    try:
        result = adb("shell", "am", "instrument", "-w", "-r", "-e", "cache", operation, component)
        if ("INSTRUMENTATION_RESULT: benchmark_cache=ready" not in result.splitlines()
                or "INSTRUMENTATION_CODE: -1" not in result.splitlines()):
            raise RuntimeError("Isolated cache preparation failed")
    finally:
        adb("shell", "am", "force-stop", PACKAGE)


def trial(adb, options, *, verify_only=False):
    route, state, profile = options.route, options.state, options.profile
    flags = {"verify_only": True} if verify_only else {}
    if adb("shell", "pm", "clear", PACKAGE) != "Success":
        raise RuntimeError("Cannot reset isolated package")
    restore = state != "warm" and route != "chooser"
    setup_build = None
    if restore:
        setup = Fixture(profile, options.slow_ms)
        with routed(adb, setup):
            primer = route if state == "disk" else "home"
            _, _, setup_build, _ = launch(adb, setup, primer, "prime" if state == "disk" else "signin",
                                           profile, options.timeout, **flags)
            if setup.snapshot()["signins"] != (2 if profile == "switched" else 1):
                raise RuntimeError("Unexpected Quick Connect sign-ins during setup")
            if profile == "restricted" and setup.snapshot()["initiated"]:
                raise RuntimeError("Requests sign-in attempted for a restricted profile")
        saved = {"home": "kid-home" if profile == "restricted" else "saved-home",
                 "streaming": "streaming-collections", "filters": "streaming-collections",
                 "search": "search-index", "empty": "search-index"}
        if state == "disk" and profile != "switched" and route in saved:
            prepare_cache(adb, saved[route])
        if state == "empty":
            prepare_cache(adb, "empty")
    fixture = Fixture(profile, options.slow_ms, options.membership)
    with routed(adb, fixture):
        frame, events, build, token = launch(adb, fixture, route, "restore" if restore else state,
                                             profile, options.timeout, **flags)
        if setup_build and setup_build != build:
            raise RuntimeError("Build changed between setup and measurement")
        counts = fixture.snapshot()
        if restore and (not counts["verified"] or counts["signins"]):
            raise RuntimeError("Expected saved profile verification without a new sign-in")
        if state == "warm" and counts["signins"] != 1:
            raise RuntimeError("Unexpected number of synthetic profile sign-ins")
        if profile in {"restricted", "switched"} and counts["initiated"]:
            raise RuntimeError("Requests sign-in attempted for a restricted profile")
        if route == "requests" and not counts["status_refresh"]:
            raise RuntimeError("Missing Requests refresh")
        if counts["requests_signins"] > 1:
            raise RuntimeError("Repeated Requests sign-in")
        if route in {"streaming", "filters"}:
            check_membership(counts, state, options.membership)
        results = metrics(events, route, state, profile, options.membership)
    return dict(first_frame_ms=frame, actions=results, fixture=dict(counts), build=build, token=token)


def verify_route(adb, options):
    """One untimed, end-to-end functional check. Never return events or elapsed times for pooling."""
    apk = fingerprint(adb)
    result = trial(adb, options, verify_only=True)
    validate_build(result["build"], options.variant)
    if fingerprint(adb) != apk or result["first_frame_ms"] is not None:
        raise RuntimeError("Unexpected device build or timing in diagnostic")
    emit(kind="diagnostic", route=options.route, state=options.state, profile=options.profile,
         membership=options.membership, build=result["build"], apk_sha256=apk,
         fixture=result["fixture"], verified=[action["endpoint"] for action in result["actions"]])


def summary(values):
    result = dict(n=len(values))
    if values:
        result.update(median_ms=statistics.median(values), min_ms=min(values), max_ms=max(values))
    if len(values) >= 50:
        result["p95_ms"] = sorted(values)[math.ceil(.95 * len(values)) - 1]
    return result


WORK_FIELDS = ("requests", "bytes", "cancelled", "stalls", "heap_kb")


def endpoint_work(action):
    # Use the exact action endpoint. The driver's later sample_ready check can
    # already include work started after the viewer got control of the page.
    point = next(event for event in action["timeline"]
                 if event["event"] == action["endpoint"] and event["dt_ms"] == action["ms"])
    if any(type(point[key]) is not int or point[key] < 0 for key in WORK_FIELDS):
        raise ValueError("Invalid action counters")
    result = {key: point[key] for key in WORK_FIELDS}
    if "frames" in point:
        if type(point["frames"]) is not int or point["frames"] < point["stalls"]:
            raise ValueError("Invalid frame counter")
        result["frames"] = point["frames"]
    return result


def validate_build(build, variant):
    flags = build["disabled"]
    known = {"home", "streaming", "collections", "group", "search", "navigation", "cards"}
    if (type(build["version_code"]) is not int or build["version_code"] < 1
            or build.get("compilation", "debug") not in {"debug", "optimized"}
            or variant not in {"candidate", "baseline"}
            or (variant == "candidate") != (flags == "none")
            or (flags != "none" and not set(flags.split(",")) <= known)):
        raise ValueError("Build flags or version do not match benchmark label")


def record(values, state, row):
    if state != "warm":
        values.setdefault("first_frame", []).append(row["first_frame_ms"])
    for action in row["actions"]:
        values.setdefault(action["action"], []).append(action["ms"])
        if "verified_ms" in action:
            values.setdefault("verified_play_focus", []).append(action["verified_ms"])


def validate_batch(rows, seen):
    batch, footer = rows[0], rows[-1]
    if batch["kind"] != "batch" or footer["kind"] != "summary":
        raise ValueError("Missing batch header or summary")
    if not re.fullmatch("[a-f0-9]{64}", batch["apk_sha256"]):
        raise ValueError("Missing APK identity")
    if batch["slow_ms"] and batch.get("latency_model") != "media_reads_and_requests":
        raise ValueError("Incompatible fixture latency model")
    if not 1 <= batch["requested"] <= 100 or not 1 <= len(rows) - 2 <= batch["requested"]:
        raise ValueError("Unexpected batch size")
    values = {}
    failures = 0
    for i, row in enumerate(rows[1:-1], start=1):
        if row["sample"] != i or failures:
            raise ValueError("Invalid sequence of trials")
        if row["kind"] == "failure":
            failures += 1
            continue
        if row["kind"] != "sample" or row["token"] in seen or not re.fullmatch("[0-9a-f]{16}", row["token"]):
            raise ValueError("Invalid or repeated trial")
        seen.add(row["token"])
        if row["build"] != footer["build"]:
            raise ValueError("Build changed within a batch")
        validate_build(row["build"], batch["variant"])
        events = [e for action in row["actions"] for e in action.get("verified_open", []) + action["timeline"]]
        if not all(set(e) in (set(FIELDS), set(FIELDS) | {"frames"}) for e in events):
            raise ValueError("Incomplete event data")
        result = metrics(events, batch["route"], batch["state"], batch["profile"], batch["membership"])
        if result != row["actions"]:
            raise ValueError("Summary disagrees with measured actions")
        if batch["route"] in {"streaming", "filters"}:
            check_membership(row["fixture"], batch["state"], batch["membership"])
        record(values, batch["state"], row)
    if (failures != footer["failures"] or (not failures and len(rows) != batch["requested"] + 2)
            or footer["results"] != {k: summary(v) for k, v in values.items()}):
        raise ValueError("Incomplete or mismatched timing batch")
    return tuple(batch[k] for k in ("route", "state", "profile", "membership", "slow_ms", "device",
                                    "variant", "apk_sha256")) + (footer["build"], batch.get("art", "unreported"))


def summarize_files(paths, *, seen=None, report=True):
    """Pool like-for-like short batches of one build. Never infer CPU time from concurrent spans."""
    config = None
    if seen is None:
        seen = set()
    values, stages, intervals, work = {}, {}, {}, {}
    pages = set()
    paths_seen = {}
    failures = 0
    for path in paths:
        rows = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
        if not rows or rows[0].get("kind") != "batch" or rows[-1].get("kind") != "summary":
            raise ValueError("Expected one complete benchmark batch in each input")
        batch = rows[0]
        signature = validate_batch(rows, seen)
        if config is None:
            config = signature
        if config != signature:
            raise ValueError("Cannot combine different scenarios or build labels")
        failures += rows[-1]["failures"]
        for row in rows[1:-1]:
            if row["kind"] == "failure":
                continue
            if row["kind"] != "sample":
                raise ValueError("Expected samples between batch and summary")
            record(values, batch["state"], row)
            for action in row["actions"]:
                label = action["action"]
                counters = work.setdefault(label, {})
                for name, value in endpoint_work(action).items():
                    counters.setdefault(name, []).append(value)
                if "page" in action:
                    pages.add(action["page"])
                    if len(pages) > 1:
                        raise ValueError("Cannot pool retained and rebuilt page visits")
                for name in ("details", "index_wait", "opening"):
                    if name in action and paths_seen.setdefault(name, action[name]) != action[name]:
                        raise ValueError(f"Cannot pool different {name} paths")
                first = {}
                for event in action["timeline"]:
                    first.setdefault(event["event"], event["dt_ms"])
                for key, elapsed in first.items():
                    stages.setdefault(label + "/" + key, []).append(elapsed)
                    if key.endswith("_start"):
                        prefix = key[:-6]
                        end = next((first[prefix + suffix] for suffix in ("_ready", "_end", "_done")
                                    if prefix + suffix in first), None)
                        if end is not None and end >= elapsed:
                            intervals.setdefault(label + "/" + prefix, []).append(end - elapsed)
    pooled = dict(kind="pooled", variant=batch["variant"], route=batch["route"], state=batch["state"],
         profile=batch["profile"], membership=batch["membership"], slow_ms=batch["slow_ms"],
         apk_sha256=batch["apk_sha256"], build=rows[-1]["build"], art=batch.get("art", "unreported"),
         failures=failures, results={k: summary(v) for k, v in values.items()},
         endpoint_work={action: {name: dict(n=len(v), min=min(v), median=statistics.median(v), max=max(v))
                                 for name, v in counters.items()} for action, counters in work.items()},
         milestones={k: summary(v) for k, v in stages.items()},
         spans={k: summary(v) for k, v in intervals.items()})
    if pages:
        pooled["page"] = next(iter(pages))
    pooled.update(paths_seen)
    if report:
        emit(**pooled)
    return pooled


def compare_files(paths):
    groups = {"baseline": [], "candidate": []}
    for path in paths:
        with path.open() as stream:
            groups[json.loads(stream.readline())["variant"]].append(path)
    if not all(groups.values()):
        raise ValueError("Need both build labels")
    seen = set()
    a, b = (summarize_files(group, seen=seen, report=False) for group in groups.values())
    if (a["failures"] or b["failures"] or a["apk_sha256"] == b["apk_sha256"]
            or a["art"] == "unreported" or a["results"].keys() != b["results"].keys()
            or any(a[k] != b[k] for k in ("route", "state", "profile", "membership", "slow_ms", "art"))
            or a["build"]["version_code"] != b["build"]["version_code"]
            or a["build"].get("compilation", "debug") != b["build"].get("compilation", "debug")):
        raise ValueError("Unmatched trials, compilation modes, APKs or failures")
    active = sorted(set(a["build"]["disabled"].split(",")) & ROUTE_FLAGS[a["route"]])
    if not active and a["route"] != "requests":
        raise ValueError("The disabled features do not exercise the requested route")
    emit(kind="comparison", route=a["route"], state=a["state"], profile=a["profile"],
         purpose="feature" if active else "control", relevant_flags=active,
         membership=a["membership"], slow_ms=a["slow_ms"], art=a["art"],
         endpoint_work={p["variant"]: p["endpoint_work"] for p in (a, b)},
         builds={p["variant"]: dict(**p["build"], apk_sha256=p["apk_sha256"], page=p.get("page"),
                                   details=p.get("details"), index_wait=p.get("index_wait"),
                                   opening=p.get("opening")) for p in (a, b)},
         results={name: dict(baseline=before, candidate=b["results"][name],
                             median_delta_ms=b["results"][name]["median_ms"] - before["median_ms"])
                  for name, before in a["results"].items()})


def measure(args):
    adb = target(args.emulator)
    values, build = {}, None
    failures = 0
    apk = fingerprint(adb)
    art = art_state(adb)
    emit(kind="batch", apk_sha256=apk, art=art, route=args.route, state=args.state, profile=args.profile,
         latency_model="media_reads_and_requests",
         membership=args.membership, slow_ms=args.slow_ms, requested=args.runs, device="emulator", variant=args.variant)
    try:
        for sample in range(1, args.runs + 1):
            result = trial(adb, args)
            validate_build(result["build"], args.variant)
            if fingerprint(adb) != apk or art_state(adb) != art or (build and build != result["build"]):
                raise RuntimeError("Benchmark APK or compilation changed within the batch")
            build = result["build"]
            emit(kind="sample", sample=sample, **result)
            record(values, args.state, result)
    except (RuntimeError, OSError, ValueError) as exc:
        failures = 1
        emit(kind="failure", sample=sample, reason=str(exc))
        raise
    finally:
        emit(kind="summary", failures=failures, build=build, results={k: summary(v) for k, v in values.items()})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    selected = parser.add_mutually_exclusive_group(required=True)
    selected.add_argument("--self-check", action="store_true")
    selected.add_argument("--emulator")
    selected.add_argument("--verify-home", metavar="EMULATOR", help="one functional Home check, without timings")
    selected.add_argument("--verify-route", metavar="EMULATOR", help="one functional route check, without timings")
    selected.add_argument("--summarize", type=Path, nargs="+", metavar="FILE")
    selected.add_argument("--compare", type=Path, nargs="+", metavar="FILE")
    parser.add_argument("--variant", choices=("baseline", "candidate"), default="candidate")
    parser.add_argument("--runs", type=int, default=10)
    parser.add_argument("--route", choices=ROUTES, default="chooser")
    parser.add_argument("--state", choices=("empty", "disk", "warm"))
    parser.add_argument("--profile", choices=("adult", "restricted", "switched"), default="adult")
    membership = parser.add_mutually_exclusive_group()
    membership.add_argument("--membership", choices=("same", "added", "removed", "swapped", "restricted"), default="same")
    membership.add_argument("--changed", dest="membership", action="store_const", const="added")
    parser.add_argument("--slow-ms", type=int, default=0)
    parser.add_argument("--timeout", type=int, default=90)
    args = parser.parse_args()
    if args.self_check:
        from test_benchmark import self_check
        return self_check()
    if args.compare:
        try:
            return compare_files(args.compare)
        except (ValueError, RuntimeError, TypeError, KeyError, AttributeError, IndexError, OSError):
            parser.error("Use successful, matched baseline and candidate batches with the same compilation mode and ART state")
    if args.summarize:
        try:
            return summarize_files(args.summarize)
        except (ValueError, RuntimeError, TypeError, KeyError, AttributeError, IndexError, OSError):
            parser.error("Use complete JSONL batches of a single scenario and build label")
    if not 1 <= args.runs <= 100 or not 0 <= args.slow_ms <= 3000 or not 1 <= args.timeout <= 600:
        parser.error("Use 1–100 trials, 0–3000 ms delay and 1–600 s timeout")
    if args.verify_home:
        try:
            return verify_home(target(args.verify_home), args)
        except (RuntimeError, ValueError, OSError) as exc:
            parser.exit(1, f"{exc}\n")
    args.state = args.state or ("empty" if args.route == "chooser" else "disk")
    if args.profile != "adult" and args.route != "home":
        parser.error("Restricted and switched profiles are Home scenarios")
    if args.profile == "switched" and args.state != "disk":
        parser.error("Profile switches require both profiles saved to disk")
    if args.route == "chooser" and args.state != "empty":
        parser.error("Chooser requires an empty install")
    if args.membership != "same" and (args.route != "streaming" or args.state != "disk"):
        parser.error("Changed membership requires streaming with a saved list")
    try:
        if args.verify_route:
            return verify_route(target(args.verify_route), args)
        measure(args)
    except (ValueError, RuntimeError, OSError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
