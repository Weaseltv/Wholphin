#!/usr/bin/env python3
"""Check tighter variants of the authenticated service listing. Never contacts an existing server."""
from pathlib import Path
import runpy
import signal
import statistics

fixture = runpy.run_path(str(Path(__file__).with_name("bench-jellyfin-header.py")))
lab = fixture["lab"]
emit = lab["emit"]
TAG = fixture["TAG"]
FIELDS = fixture["FIELDS"]


def check(s, viewer, cid, state, expect, samples=1):
    query = dict(userId=s.users[viewer], includeItemTypes="BoxSet", recursive="true",
                 tags=TAG, fields=FIELDS, enableUserData="false", enableTotalRecordCount="false")
    variants = {
        "row": {},
        "key": {"nameStartsWith": "service a"},
        "with_id": {"ids": cid},
        "key_only": {"nameStartsWith": "service a", "tags": ""},
    }
    times = {k: [] for k in variants}
    for turn in range(samples):
        values = {}
        for name, args in variants.items():
            data, stats = s.call("GET", "/Items", {**query, **args}, user=viewer)
            matches = [item for item in data["Items"] if item["Id"] == cid and TAG in item.get("Tags", [])]
            times[name].append(stats["ms"])
            values[name] = matches
        if len(values["row"]) != int(expect):
            raise RuntimeError("Unexpected reference visibility " + state)
        if values["row"] != values["key"] or values["row"] != values["with_id"]:
            raise RuntimeError("Targeted visibility or field mismatch " + state)
        if turn == samples - 1:
            emit(state=state, visible={k: len(v) for k, v in values.items()},
                 medians={k: statistics.median(t[1:] if len(t) > 1 else t) for k, t in times.items()})


def main():
    with lab["offline"]() as s:
        s.configure()
        lab["seed"](s, 4, 2)
        ids, cid, _ = lab["create"](s, 4, 2)
        path = "/Items/" + cid
        item = s.get(path)
        item.update(Tags=[TAG, "Section"], Overview="Fixture", Genres=["Adventure"],
                    Taglines=["Fixture"], ProviderIds={"Lab": "service"}, ForcedSortName="Service A")
        s.post(path, item)
        fixture["artwork"](s, cid, "Primary", "48x72", "blue")
        fixture["artwork"](s, cid, "Backdrop", "128x72", "orange")
        check(s, "viewer", cid, "service", True, 11)
        item = s.get(path)
        item["Tags"] = ["Section"]
        s.post(path, item)
        check(s, "viewer", cid, "tag_removed", False)
        item = s.get(path)
        item["Tags"] = [TAG, "Section"]
        s.post(path, item)
        policy = "/Users/" + s.users["limited"]
        original = s.get(policy)["Policy"]
        for case, changes, allowed in [
            ("restricted", {}, True),
            ("no_libraries", dict(EnableAllFolders=False, EnabledFolders=[]), False),
            ("blocked_tag", dict(BlockedTags=["Section"]), False),
            ("block_unrated", dict(BlockUnratedItems=["Movie", "Series", "Other"]), True),
        ]:
            s.post(policy + "/Policy", {**original, **changes})
            check(s, "limited", cid, case, allowed)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    main()
