#!/usr/bin/env python3
"""Offline service-header fidelity and local query checks for Jellyfin 10.11.5."""
import base64
import json
from pathlib import Path
import runpy
import signal
import statistics
import sys

# Reuse only this repository's pinned, no-network container and generated library.
lab = runpy.run_path(str(Path(__file__).with_name("bench-jellyfin-collections.py")))
docker = lab["docker"]
emit = lab["emit"]
TAG = "WeaselPlex Streaming"
FIELDS = "Tags,Overview,SortName,Etag,ProviderIds,Genres,Taglines"
COMPARE = ("Id", "Type", "Name", *FIELDS.split(","), "ImageTags", "BackdropImageTags",
           "ImageBlurHashes", "PrimaryImageAspectRatio")


def artwork(s, cid, kind, size, color):
    """Generate actual PNG pixels in memory. Upload through curl configuration on stdin."""
    image = docker("exec", s.cid, "/usr/lib/jellyfin-ffmpeg/ffmpeg", "-v", "error", "-f", "lavfi",
                   "-i", f"color=c={color}:s={size}:r=1:d=1", "-frames:v", "1", "-threads", "1",
                   "-c:v", "png", "-f", "image2pipe", "pipe:1")
    if not image.startswith(b"\x89PNG"):
        raise RuntimeError("Missing PNG")
    config = [
        ("url", f"http://127.0.0.1:8096/Items/{cid}/Images/{kind}"),
        ("header", "Content-Type: image/png"),
        ("header", f'Authorization: MediaBrowser Client="Lab", Device="Lab", DeviceId="Lab-admin", '
                   f'Version="1", Token="{s.auth["admin"]}"'),
        ("data", base64.b64encode(image).decode("ascii")),
    ]
    payload = "".join(f"{key} = {json.dumps(value)}\n" for key, value in config).encode()
    status = docker("exec", "-i", s.cid, "curl", "-q", "--noproxy", "*", "-s", "--max-time", "20",
                    "--config", "-", "-o", "/dev/null", "-w", "%{http_code}", data=payload)
    if status not in (b"200", b"204"):
        raise RuntimeError(f"Artwork upload HTTP {int(status)}")


def listing(s, role, kind):
    data, _ = s.call("GET", "/Items", dict(userId=s.users[role], recursive="true",
                      includeItemTypes=kind, enableUserData="false", enableTotalRecordCount="false"),
                     user=role)
    return data["Items"]


def home_row(s, role):
    return s.call("GET", "/Items", dict(userId=s.users[role], includeItemTypes="BoxSet",
                  recursive="true", tags=TAG, fields=FIELDS, enableUserData="false",
                  enableTotalRecordCount="false"), user=role)


def compare(s, expected_tags, state):
    # Only compare an ordinary viewer's visible, listed service. No targeted queries in the policy cases.
    tiles = listing(s, "viewer", "BoxSet")
    if len(tiles) != 1 or tiles[0]["Name"] != "Service":
        raise RuntimeError("Expected one visible service")
    cid = tiles[0]["Id"]
    uid = s.users["viewer"]
    routes = {
        "direct": lambda: s.call("GET", "/Items/" + cid, dict(userId=uid), user="viewer"),
        "projection": lambda: s.call("GET", "/Items", dict(ids=cid, userId=uid, fields=FIELDS,
                                     enableUserData="false", enableTotalRecordCount="false"), user="viewer"),
        "home_row": lambda: home_row(s, "viewer"),
    }
    samples = {name: [] for name in routes}
    names = list(routes)
    expected = TAG in expected_tags
    for turn in range(11 if state == "service" else 1):
        offset = turn % len(names)
        order = names[offset:] + names[:offset]
        results = {}
        for key in reversed(order) if turn % 2 else order:
            response, metric = routes[key]()
            samples[key].append(metric)
            if key == "direct":
                results[key] = response
                continue
            matches = [item for item in response["Items"] if item["Id"] == cid]
            if len(matches) != int(expected or key == "projection"):
                raise RuntimeError("Unexpected catalogue membership for " + key + " in " + state)
            results[key] = matches[0] if matches else None
        direct, projected, tile = (results[k] for k in names)
        if turn and any(
            results[k].get(field) != direct.get(field)
            for k in names for field in COMPARE if field != "PrimaryImageAspectRatio"
        ):
            raise RuntimeError("Header mismatch in timed round")
    if state == "service":
        for key, (warmup, *rounds) in samples.items():
            times = [r["ms"] for r in rounds]
            emit(query=key, warmup=warmup["ms"], samples=times, median=statistics.median(times),
                 bytes=statistics.median(r["bytes"] for r in rounds))
    typed, _ = s.call("GET", *lab["shapes"](uid, cid)["current"], user="viewer")
    differences = [key for key in COMPARE if direct.get(key) != projected.get(key)]
    emit(state=state, different=differences, direct_ratio=direct.get("PrimaryImageAspectRatio"), home_present=tile is not None,
         home_different=[k for k in COMPARE if tile.get(k) != direct.get(k)] if tile else None, missing_direct=[k for k in COMPARE if k not in direct],
         missing_projection=[k for k in COMPARE if k not in projected],
         service_direct=TAG in direct.get("Tags", []), service_projection=TAG in projected.get("Tags", []),
         direct_child=direct.get("ChildCount"), projected_child=projected.get("ChildCount"),
         typed_count=typed["TotalRecordCount"], user_data="UserData" in projected)
    if (set(direct.get("Tags", [])) != set(expected_tags) or not direct.get("ImageTags", {}).get("Primary")
            or not direct.get("BackdropImageTags") or not direct.get("Genres") or not direct.get("Taglines")
            or not direct.get("Overview") or not direct.get("ProviderIds")):
        raise RuntimeError("Incomplete reference metadata")


def catalogue(s):
    # Parent controls are a separate listing-only fixture. No item IDs are supplied or reused here.
    path = "/Users/" + s.users["limited"]
    original = s.get(path)["Policy"]
    for name, changes in [
        ("rating_ceiling", {}),
        ("no_libraries", dict(EnableAllFolders=False, EnabledFolders=[])),
        ("blocked_collection_tag", dict(BlockedTags=["Section"])),
        ("block_unrated", dict(BlockUnratedItems=["Movie", "Series", "Other"])),
    ]:
        s.post(path + "/Policy", {**original, **changes})
        emit(state=name, service_tiles=len(home_row(s, "limited")[0]["Items"]),
             listed_tiles=len(listing(s, "limited", "BoxSet")),
             listed_titles=len(listing(s, "limited", "Movie,Series")))


def main():
    with lab["offline"]() as s:
        s.configure()
        lab["seed"](s, 4, 2)
        ids, cid, _ = lab["create"](s, 4, 2)
        path = "/Items/" + cid
        item = s.get(path)
        item.update(Tags=[TAG, "Section"], Overview="Local synthetic service", Genres=["Adventure"],
                    Taglines=["Made for this fixture"], ProviderIds={"Lab": "service"}, ForcedSortName="Service A")
        s.post(path, item)
        artwork(s, cid, "Primary", "48x72", "blue")
        artwork(s, cid, "Backdrop", "128x72", "orange")
        compare(s, [TAG, "Section"], "service")
        episode = s.get("/Items", dict(parentId=ids["Show0000"], includeItemTypes="Episode",
                                      recursive="true", limit=1))["Items"][0]
        s.post("/Collections/" + cid + "/Items", params={"ids": episode["Id"]})
        compare(s, [TAG, "Section"], "linked_episode")
        for state, tags in [("changed_tag", ["Section", "Nonstreaming"]), ("removed_tag", ["Section"])]:
            item = s.get(path)
            item["Tags"] = tags
            s.post(path, item)
            compare(s, tags, state)
        item = s.get(path)
        item["Tags"] = [TAG, "Section"]
        s.post(path, item)
        catalogue(s)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        main()
    except (Exception, KeyboardInterrupt) as exc:
        emit(failures=1, stopped=str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)
        sys.exit(1)
