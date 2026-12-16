#!/usr/bin/env python3
"""Measure WeaselPlex collection queries against a fresh offline Jellyfin. Output is JSON Lines."""
import argparse
import base64
import contextlib
import datetime
import hashlib
import io
import json
import secrets
import signal
import statistics
import subprocess
import sys
import tarfile
import time
from urllib.parse import urlencode

# Never accept a server, token, existing container, Docker context or data directory.
DOCKER = ["docker", "--host", "unix:///var/run/docker.sock"]
IMAGE = "jellyfin/jellyfin@sha256:6d819e9ab067efcf712993b23455cc100ee5585919bb297ea5a109ac00cb626e"
BOOT = """
mkdir -p /config/config
printf '%s' '{"Serilog":{"MinimumLevel":"Fatal","WriteTo":[]}}' > /config/config/logging.json
exec /jellyfin/jellyfin
"""
READY = """
for i in $(seq 1 120); do
    if curl -q --noproxy '*' -sf --max-time 2 http://127.0.0.1:8096/health | grep -qx Healthy; then exit 0; fi
    sleep 1
done
exit 1
"""
# Keep Docker startup and transfer outside curl's clock. Jellyfin is PID 1.
# A record separator cannot occur literally in a JSON string. Never pass credentials in argv.
CLIENT = r"""
set -u -o pipefail
ticks=$(getconf CLK_TCK)
while IFS= read -r message; do
    read -ra before < /proc/1/stat
    printf %s "$message" | base64 -d | curl -q --noproxy '*' --silent --max-time 90 --config - \
        --write-out $'\036%{http_code} %{time_starttransfer} %{time_total} %header{etag}\036'
    status=$?
    read -ra after < /proc/1/stat
    printf "%s %s %s\n" "$status" "$((after[13]+after[14]-before[13]-before[14]))" "$ticks"
done
"""


def emit(**data):
    print(json.dumps(data, separators=(",", ":")), flush=True)


def docker(*args, data=None):
    result = subprocess.run([*DOCKER, *args], input=data, capture_output=True, timeout=240)
    if result.returncode:
        raise RuntimeError(f"Local Docker {args[0]} failed ({result.returncode})")
    return result.stdout


@contextlib.contextmanager
def offline():
    # Jellyfin checks for 2 GiB free before starting. The sparse tmpfs mounts share one cgroup cap.
    mounts = ["/config:rw,nosuid,nodev,size=3072m", "/cache:rw,nosuid,nodev,size=3072m",
              "/tmp:rw,exec,nosuid,nodev,size=3072m", "/synthetic:rw,nosuid,nodev,size=192m"]
    cid = docker("create", "--rm", "--pull=never", "--network=none", "--user", "1000:1000",
                 "--cap-drop=ALL", "--security-opt", "no-new-privileges", "--read-only",
                 "--no-healthcheck", "--log-driver=none", "--cpus=1", "--memory=1280m",
                 "--env", "DOTNET_PROCESSOR_COUNT=1", "--env", "HOME=/config",
                 *(arg for mount in mounts for arg in ("--tmpfs", mount)),
                 "--entrypoint", "/bin/sh", IMAGE, "-ec", BOOT).decode().strip()
    client = None
    try:
        docker("start", cid)
        docker("exec", cid, "sh", "-ec", READY)
        client = subprocess.Popen([*DOCKER, "exec", "-i", cid, "bash", "-c", CLIENT],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        yield Lab(cid, client)
    finally:
        docker("rm", "-f", cid)
        if client is not None:
            client.stdin.close()
            client.wait(timeout=10)


class Lab:
    def __init__(self, cid, client):
        self.cid = cid
        self.client = client
        self.auth = {}
        self.users = {}

    def call(self, method, path, params=None, body=None, user="admin"):
        url = "http://127.0.0.1:8096" + path
        if params:
            url += "?" + urlencode(params)
        header = f'Authorization: MediaBrowser Client="Lab", Device="Lab", DeviceId="Lab-{user}", Version="1"'
        if user in self.auth:
            header += f', Token="{self.auth[user]}"'
        lines = [("url", url), ("request", method), ("header", header)]
        if body is not None:
            lines.extend([("header", "Content-Type: application/json"), ("data", json.dumps(body))])
        config = "".join(f"{key} = {json.dumps(value)}\n" for key, value in lines)
        self.client.stdin.write(base64.b64encode(config.encode()) + b"\n")
        self.client.stdin.flush()
        buf = bytearray()
        while True:
            line = self.client.stdout.readline()
            if not line:
                raise RuntimeError("Local client disconnected")
            buf.extend(line)
            if b"\x1e" in line:
                break
        raw, timing, status = buf.rsplit(b"\x1e", 2)
        result, ticks, hz = map(int, status.split())
        code, first, total, etag = timing.split(b" ", 3)
        if result or int(code) not in (200, 204):
            raise RuntimeError(f"{method} {path.split('/')[1]} failed with curl {result}, HTTP {int(code)}")
        return (json.loads(raw) if raw else None), dict(
            ms=round(float(total) * 1000, 3), ttfb=round(float(first) * 1000, 3),
            cpu=1000 * ticks / hz, bytes=len(raw), httpETag=bool(etag),
        )

    def get(self, path, params=None):
        return self.call("GET", path, params)[0]

    def post(self, path, body=None, params=None):
        return self.call("POST", path, params, body)[0]

    def configure(self):
        version = self.get("/System/Info/Public")["Version"]
        if version != "10.11.5":
            raise RuntimeError("Unexpected Jellyfin version")
        self.post("/Startup/Configuration", dict(UICulture="en-US", MetadataCountryCode="US",
                                                 PreferredMetadataLanguage="en"))
        self.get("/Startup/User")
        for role in ("admin", "viewer", "limited"):
            password = secrets.token_hex(16)
            if role == "admin":
                self.post("/Startup/User", dict(Name=role, Password=password))
                self.post("/Startup/RemoteAccess", dict(EnableRemoteAccess=False, EnableAutomaticPortMapping=False))
                self.post("/Startup/Complete")
            else:
                self.post("/Users/New", dict(Name=role, Password=password))
            login, _ = self.call("POST", "/Users/AuthenticateByName",
                                 body=dict(Username=role, Pw=password), user=role)
            self.auth[role] = login["AccessToken"]
            self.users[role] = login["User"]["Id"]
        self.restrict("limited")

    def restrict(self, user, tags=()):
        path = "/Users/" + self.users[user]
        policy = self.get(path)["Policy"]
        policy.update(MaxParentalRating=5, BlockedTags=list(tags))
        self.post(path + "/Policy", policy)

    def scan(self):
        config = self.get("/System/Configuration")
        config.update(PluginRepositories=[], EnableAutomaticPortMapping=False, EnableRemoteAccess=False,
                      EnableChapterImageExtraction=False, LibraryScanFanoutConcurrency=1,
                      LibraryMetadataRefreshConcurrency=1)
        self.post("/System/Configuration", config)
        for folder, kind in (("films", "movies"), ("shows", "tvshows")):
            options = dict(Enabled=True, EnableInternetProviders=False, EnableRealtimeMonitor=False,
                           EnableChapterImageExtraction=False, EnableTrickplayImageExtraction=False,
                           EnableLUFSScan=False, AutomaticallyAddToCollection=False,
                           AutomaticRefreshIntervalDays=0, SubtitleDownloadLanguages=[],
                           PathInfos=[{"Path": "/synthetic/" + folder}],
                           TypeOptions=[dict(Type=k, MetadataFetchers=[], ImageFetchers=[],
                                             MetadataFetcherOrder=[], ImageFetcherOrder=[])
                                        for k in ("Movie", "Series", "Season", "Episode", "BoxSet")])
            self.post("/Library/VirtualFolders", {"LibraryOptions": options},
                      params=dict(name=folder, collectionType=kind, refreshLibrary="false"))
        self.post("/Library/Refresh")
        for _ in range(600):
            time.sleep(3)
            task = next(t for t in self.get("/ScheduledTasks") if t["Key"] == "RefreshLibrary")
            if task["State"] == "Idle" and task.get("LastExecutionResult", {}).get("Status") == "Completed":
                return
        raise RuntimeError("Library scan did not finish")


def seed(s, movies, series):
    """All .strm stubs share a one-second local clip. NFO files provide deterministic sort ties."""
    docker("exec", s.cid, "/usr/lib/jellyfin-ffmpeg/ffmpeg", "-hide_banner", "-loglevel", "error",
           "-f", "lavfi", "-i", "color=c=black:s=64x64:r=1:d=1", "-c:v", "mpeg4", "-threads", "1",
           "/synthetic/seed.mp4")
    stream = io.BytesIO()
    with tarfile.open(fileobj=stream, mode="w", format=tarfile.USTAR_FORMAT) as archive:
        def save(filename, text):
            info = tarfile.TarInfo(filename)
            info.size = len(text)
            info.mtime = int(time.time())
            archive.addfile(info, io.BytesIO(text.encode("ascii")))

        for movie, count in [(True, movies + 2), (False, series)]:
            for i in range(count):
                name = ("Film" if movie else "Show") + f"{i:04d}"
                base = f"films/{name}/{name}" if movie else f"shows/{name}/Season 01/{name} S01E01"
                save(base + ".strm", "/synthetic/seed.mp4\n")
                if not movie and i == 0:
                    save(base[:-2] + "02.strm", "/synthetic/seed.mp4\n")
                nfo = base + ".nfo" if movie else f"shows/{name}/tvshow.nfo"
                tag = "movie" if movie else "tvshow"
                blocked = f"<tag>filter{i:04d}</tag>" if movie and i in (10, 11) else ""
                rating = "R" if movie and i % 4 == 1 else "G"
                date = datetime.date(2024, 1, 1) - datetime.timedelta(days=i // 2)
                save(nfo, f"<{tag}><title>{name}</title><sorttitle>{name}</sorttitle>"
                          f"<premiered>{date}</premiered><mpaa>{rating}</mpaa>{blocked}</{tag}>")
    docker("exec", "-i", s.cid, "tar", "-x", "-C", "/synthetic", "-f", "-", data=stream.getvalue())
    s.scan()


def create(s, movies, series):
    rows = s.get("/Items", dict(includeItemTypes="Movie,Series", recursive="true", enableImages="false",
                                enableUserData="false", fields="SortName"))["Items"]
    ids = {i["Name"]: i["Id"] for i in rows}
    if (len(ids) != movies + series + 2 or
            sum(x["Type"] == "Series" for x in rows) != series or
            not all(x.get("PremiereDate") and x.get("OfficialRating") for x in rows)):
        raise RuntimeError("Incomplete fixture")
    initial = ([ids[f"Film{i:04d}"] for i in range(movies)] +
               [ids[f"Show{i:04d}"] for i in range(series)])
    # Bound the length of the API's query string.
    for offset in range(0, len(initial), 150):
        params = {"ids": ",".join(initial[offset:offset + 150])}
        if offset == 0:
            cid = s.post("/Collections", params=dict(**params, name="Service"))["Id"]
        else:
            s.post("/Collections/" + cid + "/Items", params=params)
    return ids, cid, initial


def shapes(uid, cid):
    base = dict(userId=uid, parentId=cid, includeItemTypes="Movie,Series", recursive="false")
    order = dict(sortBy="PremiereDate,SortName", sortOrder="Descending,Ascending")
    slim = dict(enableImages="false", enableUserData="false")
    count = dict(**base, enableTotalRecordCount="true", **slim)
    full = dict(**base, **order, enableTotalRecordCount="false")
    parent = dict(userId=uid, ids=cid, enableTotalRecordCount="false", **slim)
    return {
        "current": ("/Items", dict(**count, limit=0)),
        "first": ("/Items", dict(**count, limit=1, **order)),
        "metadata": ("/Items/" + cid, dict(userId=uid)),
        "child": ("/Items", dict(**parent, fields="ChildCount")),
        "etag": ("/Items", dict(**parent, fields="Etag,DateLastSaved,DateLastRefreshed,DateLastMediaAdded")),
        "lean": ("/Items", dict(**full, **slim)),
        "bulk": ("/Items", dict(**full, fields="Overview,SortName,MediaSourceCount,CanDelete,ProviderIds")),
    }


def signature(uid, cid, ids):
    # Correctness oracle only. Building this digest takes a complete, ordered, permission-filtered read.
    payload = [uid, cid, "Movie,Series", "PremiereDate desc,SortName asc", ids]
    return hashlib.sha256(json.dumps(payload, separators=(",", ":")).encode()).hexdigest()


def report(state, query, expected, signals, timings):
    warm, *rows = timings
    ms = [r["ms"] for r in rows]
    emit(state=state, query=query, expected=expected, signals=signals, warmup=warm, n=len(rows),
         failures=0, samples=rows, median=statistics.median(ms), low=min(ms), high=max(ms))


def measure(s, cid, user, state, expected, samples):
    """Compare all results to the expected order. One warmup per method, then alternating rounds."""
    routes = shapes(s.users[user], cid)
    names = list(routes)
    times = {key: [] for key in names}
    signals = {key: [] for key in names}
    for run in range(samples + 1):
        shift = (run // 2) % len(names)
        order = names[shift:] + names[:shift]
        for key in reversed(order) if run % 2 else order:
            path, params = routes[key]
            data, metric = s.call("GET", path, params, user=user)
            if key in ("metadata", "child", "etag"):
                item = data if key == "metadata" else data["Items"][0]
                if item["Id"] != cid:
                    raise RuntimeError("Unexpected parent")
                signal = {k: item.get(k) for k in ("ChildCount", "RecursiveItemCount", "Etag", "DateLastSaved",
                                                   "DateLastRefreshed", "DateLastMediaAdded") if k in item}
            else:
                ids = [i["Id"] for i in data["Items"]]
                limit = {"current": 0, "first": 1}.get(key)
                want = expected[:limit]
                if ids != want or (key in ("current", "first") and data["TotalRecordCount"] != len(expected)):
                    raise RuntimeError(f"{key} returned different membership, order or count in {state}")
                signal = {"count": len(expected), "rows": len(ids)}
                if ids:
                    signal["signature"] = signature(s.users[user], cid, ids)
            times[key].append(metric)
            if signal not in signals[key]:
                signals[key].append(signal)
        print(f"{state} {run}/{samples}", file=sys.stderr, flush=True)
    for key in names:
        report(state, key, len(expected), signals[key], times[key])


def header_probe(s, cid, samples):
    """Can a small parent projection confirm the streaming tag? It cannot validate the saved list."""
    tag = "WeaselPlex Streaming"
    path = "/Items/" + cid
    item = s.get(path)
    item.update(Tags=[tag], Overview="Synthetic service")
    s.post(path, item)
    for user in ("viewer", "limited"):
        uid = s.users[user]
        reference, _ = s.call("GET", path, {"userId": uid}, user=user)
        params = dict(userId=uid, ids=cid, fields="Tags,Overview,SortName,Etag,ProviderIds",
                      enableUserData="false", enableTotalRecordCount="false")
        timings = []
        for _ in range(samples + 1):
            response, metrics = s.call("GET", "/Items", params, user=user)
            parent, = response["Items"]
            keys = ("Id", "Name", "Type", "Tags", "Overview", "ImageTags", "BackdropImageTags")
            if tag not in parent.get("Tags", []) or any(parent.get(k) != reference.get(k) for k in keys):
                raise RuntimeError("Projected metadata did not identify the same service")
            timings.append(metrics)
        state = "large" if user == "viewer" else "large-limited"
        report(state, "projection", reference["ChildCount"], [{"matched": True}], timings)


def exercise(s, ids, samples):
    """A 32-member set makes it practical to repeat every mutation with both counts and full reads."""
    names = {i: name for name, i in ids.items()}
    members = [ids[f"Film{i:04d}"] for i in range(24)] + [ids[f"Show{i:04d}"] for i in range(8)]
    cid = s.post("/Collections", params=dict(name="Changes", ids=",".join(members)))["Id"]
    path = f"/Collections/{cid}/Items"
    days = {i: int(name[-4:]) // 2 for i, name in names.items()}

    def check(state, user="viewer", limited=False, blocked=None):
        def visible(i):
            name = names[i]
            return name != blocked and not (limited and name.startswith("Film") and int(name[-4:]) % 4 == 1)

        expected = sorted(filter(visible, members), key=lambda i: (days[i], names[i]))
        measure(s, cid, user, state, expected, samples)

    def edit(name, remove=False):
        mid = ids[name]
        s.call("DELETE" if remove else "POST", path, {"ids": mid})
        if remove:
            members.remove(mid)
        else:
            members.append(mid)

    check("original")
    check("second-profile", user="limited", limited=True)
    edit("Film0024")
    check("added")
    edit("Film0024", remove=True)
    check("removed")
    edit("Film0023", remove=True)
    edit("Film0026")
    check("swapped")

    # Reorder in the middle without touching collection membership or the first result.
    mid = ids["Film0026"]
    item = s.get("/Items/" + mid)
    item.update(PremiereDate="2023-12-30T00:00:00.0000000Z", ProductionYear=2023)
    s.post("/Items/" + mid, item)
    days[mid] = 2
    check("reordered")

    episode = s.get("/Items", dict(parentId=ids["Show0000"], includeItemTypes="Episode",
                                   recursive="true", limit=1))["Items"][0]
    s.call("POST", path, {"ids": episode["Id"]})
    check("extra-episode")
    s.call("DELETE", path, {"ids": episode["Id"]})
    check("restored")
    s.restrict("viewer", ["filter0010"])
    check("restricted", limited=True, blocked="Film0010")
    s.restrict("viewer", ["filter0011"])
    check("permission-swap", limited=True, blocked="Film0011")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--small", action="store_true", help="Run only the 32-member mutation matrix")
    parser.add_argument("--samples", type=int, default=10, help="Measured rounds after each warmup")
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("Expected at least one measured round")
    with offline() as s:
        s.configure()
        movies, series = (25, 8) if args.small else (1737, 559)
        seed(s, movies, series)
        if args.small:
            rows = s.get("/Items", dict(includeItemTypes="Movie,Series", recursive="true"))["Items"]
            ids = {i["Name"]: i["Id"] for i in rows}
        else:
            ids, cid, initial = create(s, movies, series)
            names = {i: name for name, i in ids.items()}
            expected = sorted(initial, key=lambda i: (int(names[i][-4:]) // 2, names[i]))
            measure(s, cid, "viewer", "large", expected, args.samples)
            permitted = [i for i in expected if not (names[i].startswith("Film") and int(names[i][-4:]) % 4 == 1)]
            measure(s, cid, "limited", "large-limited", permitted, args.samples)
            header_probe(s, cid, args.samples)
        exercise(s, ids, args.samples)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        main()
    except (RuntimeError, OSError, subprocess.SubprocessError, KeyboardInterrupt) as exc:
        emit(failures=1, stopped=str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)
        sys.exit(1)
