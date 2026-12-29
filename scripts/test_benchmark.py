"""Offline regression tests for scripts/benchmark-startup.py. Never opens ADB."""
import contextlib
import http.client
import importlib.util
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from types import SimpleNamespace
from unittest import mock
from uuid import UUID

from benchmark_fixture import Fixture, MEDIA, REQUESTS, delayed_response, serve, uid

spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("benchmark-startup.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class Fixtures(unittest.TestCase):
    def test_first_collection_group_preserves_folder_order(self):
        all_sets = self.fixture.items({"parentid": uid(10)}, False)
        subset = self.fixture.items({"parentid": uid(10), "tags": "WeaselPlex Group: New & Trending"}, False)
        self.assertEqual(all_sets[:40], subset)
        self.assertGreater(len(all_sets), len(subset))

    def setUp(self):
        self.fixture = Fixture()
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.ports = {}

    def call(self, service, path, post=None, headers=None, expected=200):
        if service not in self.ports:
            self.ports[service] = self.stack.enter_context(serve(self.fixture, service))
        with contextlib.closing(http.client.HTTPConnection("127.0.0.1", self.ports[service], timeout=3)) as client:
            client.request("GET" if post is None else "POST", path,
                           None if post is None else json.dumps(post), headers or {})
            response = client.getresponse()
            payload = response.read()
            self.assertEqual(response.status, expected)
            return payload if response.getheader("Content-Type") == "image/png" else json.loads(payload)

    def login(self):
        code = self.call(MEDIA, "/QuickConnect/Initiate", {})
        result = self.call(MEDIA, "/Users/AuthenticateWithQuickConnect", {"Secret": code["Secret"]})
        headers = {"Authorization": 'MediaBrowser Token="' + result["AccessToken"] + '"'}
        self.assertEqual(result["User"], self.call(MEDIA, "/Users/Me", headers=headers))
        return headers

    def test_saved_ranking_keeps_streaming_prefetch_inside_the_fixture(self):
        headers = self.login()
        prefs = self.call(MEDIA, "/DisplayPreferences/justwatch-streaming", headers=headers)
        ids = prefs["CustomPrefs"]["service_popular_nfx"].replace("-", "").split(",")
        self.assertEqual(ids, [uid(i) for i in range(1001, 1021)])
        other = self.call(MEDIA, "/DisplayPreferences/another", headers=headers)
        self.assertNotIn("service_popular_nfx", other["CustomPrefs"])

    def test_restore_membership_and_artwork(self):
        self.assertTrue(self.call(MEDIA, "/System/Info/Public")["StartupWizardCompleted"])
        self.assertEqual(len(self.call(MEDIA, "/Users/Public")), 2)
        headers = self.login()
        path = "/Items?ParentId=" + uid(20)
        original = self.call(MEDIA, path, headers=headers)
        self.assertEqual(original["TotalRecordCount"], 2296)
        for kind, expected in (("Movie", 1737), ("Series", 559)):
            self.assertEqual(sum(item["Type"] == kind for item in original["Items"]), expected)
        self.fixture.membership = "added"
        changed = self.call(MEDIA, path + "&Limit=0", headers=headers)
        self.assertEqual(changed, {"Items": [], "StartIndex": 0, "TotalRecordCount": 2297})
        self.assertEqual(self.call(MEDIA, path + "&Limit=1", headers=headers)["Items"][0]["Id"], uid(3296))
        self.assertEqual(self.call(MEDIA, "/Items?SearchTerm=MissingTitle", headers=headers)["Items"], [])
        self.assertTrue(self.call(MEDIA, "/Items/" + uid(1000) + "/Images/Primary").startswith(b"\x89PNG"))

    def test_changed_lists(self):
        headers = self.login()
        path = "/Items?ParentId=" + uid(20) + "&Limit=1"
        for membership, count, first in (("swapped", 2296, 3296), ("removed", 2295, 1001), ("restricted", 2295, 1001)):
            self.fixture.membership = membership
            data = self.call(MEDIA, path, headers=headers)
            self.assertEqual(data["TotalRecordCount"], count)
            self.assertEqual(data["Items"][0]["Id"], uid(first))
        self.assertFalse(self.call(MEDIA, "/Items?Ids=" + uid(1000), headers=headers)["Items"])

    def test_switch(self):
        self.fixture.profile = "switched"
        kid = self.login()
        adult = self.login()
        self.assertNotEqual(adult, kid)
        self.assertEqual(self.call(MEDIA, "/Users/Me", headers=kid)["Policy"]["MaxParentalRating"], 7)
        for entry in self.call(MEDIA, "/Items", headers=kid)["Items"]:
            self.assertTrue(entry["Name"].startswith("Junior "))
        self.assertFalse(self.call(MEDIA, "/Items?Ids=" + uid(1000), headers=kid)["Items"])

    def test_requests(self):
        headers = self.login()
        root = "/api/v1/auth/jellyfin/quickconnect/"
        result = self.call(REQUESTS, root + "initiate", {})
        self.assertTrue(self.call(MEDIA, "/QuickConnect/Authorize?Code=" + result["code"], {}, headers))
        self.call(REQUESTS, root + "authenticate", {"secret": result["secret"]})
        session = {"Cookie": "connect.sid=fixture"}
        self.assertEqual(self.call(REQUESTS, "/api/v1/auth/me", headers=session)["id"], 2)
        self.assertEqual(self.call(REQUESTS, "/api/v1/request", headers=session)["results"], [])
        self.fixture.check()

    def test_abort(self):
        self.call(REQUESTS, "/api/v1/auth/jellyfin/quickconnect/authenticate", {}, expected=401)
        self.call(MEDIA, "/Users/Public", expected=429)
        with self.assertRaisesRegex(RuntimeError, "401"):
            self.fixture.check()
        adb = mock.Mock()
        with self.assertRaises(RuntimeError):
            runner.launch(adb, self.fixture, "home", "restore", "adult", 1)
        adb.assert_not_called()

    def test_no_proxy(self):
        self.call(MEDIA, "https://example.invalid/Users/Public", expected=400)
        with self.assertRaises(RuntimeError):
            self.fixture.check()

    def test_sdk_resume_endpoint_respects_the_active_fixture_profile(self):
        for profile, prefix in (("adult", "Orbit"), ("restricted", "Junior")):
            self.fixture.profile = profile
            answer = self.call(MEDIA, "/UserItems/Resume?limit=2", headers=self.login())
            self.assertEqual(len(answer["Items"]), 2)
            self.assertTrue(all(entry["Name"].startswith(prefix) and
                                entry["UserData"]["PlaybackPositionTicks"] > 0 for entry in answer["Items"]))
            self.fixture.check()

    def test_drawer_configuration_is_profile_scoped_and_distinct_from_verification(self):
        for profile, number in (("adult", 1), ("restricted", 2)):
            self.fixture.profile = profile
            headers = self.login()
            verified = self.fixture.snapshot()["verified"]
            for value in (uid(number), str(UUID(uid(number)))):
                response = self.call(MEDIA, "/Users/" + value, headers=headers)
                self.assertEqual(response["Id"], uid(number))
                self.assertEqual(self.fixture.snapshot()["verified"], verified)
        self.call(MEDIA, "/Users/" + str(UUID(uid(1))), headers=headers, expected=404)
        with self.assertRaisesRegex(RuntimeError, "HTTP 404"):
            self.fixture.check()

    def test_no_unknown_route(self):
        self.call(MEDIA, "/unmapped", headers=self.login(), expected=404)
        with self.assertRaises(RuntimeError):
            self.fixture.check()


class Harness(unittest.TestCase):
    def test_media_latency_includes_profile_items_and_scoped_paths_but_not_images(self):
        for path in ("/users/me", "/users/" + uid(1), "/userviews", "/items", "/items/latest",
                     "/useritems/resume", "/items/" + uid(1000), "/users/" + uid(1) + "/items"):
            self.assertTrue(delayed_response(MEDIA, "GET", path), path)
        for path in ("/system/info/public", "/users/public", "/items/" + uid(1000) + "/images/primary", "/socket"):
            self.assertFalse(delayed_response(MEDIA, "GET", path), path)
        self.assertTrue(delayed_response(REQUESTS, "GET", "/api/v1/request"))
        self.assertFalse(delayed_response(MEDIA, "POST", "/sessions/logout"))

    def test_cache_checker_uses_actual_class_in_manifest_and_runner(self):
        # A relative instrumentation name resolves against applicationId, not the source namespace.
        manifest = Path(__file__).resolve().parents[1] / "app/src/benchmark/AndroidManifest.xml"
        element = ET.parse(manifest).find("instrumentation")
        android = "{http://schemas.android.com/apk/res/android}"
        self.assertEqual(element.get(android + "targetPackage"), "${applicationId}")
        name = element.get(android + "name")
        self.assertEqual(name, "com.github.damontecres.wholphin.BenchmarkCache")
        adb = mock.Mock(return_value="INSTRUMENTATION_RESULT: benchmark_cache=ready\nINSTRUMENTATION_CODE: -1")
        runner.prepare_cache(adb, "saved-home")
        self.assertIn(runner.PACKAGE + "/" + name, adb.call_args_list[0].args)

    def test_android_timeout_never_becomes_a_sample(self):
        adb = mock.Mock(return_value="Status: timeout\nWaitTime: 10000")
        fixture = Fixture()
        with self.assertRaisesRegex(RuntimeError, "fresh activity"):
            runner.launch(adb, fixture, "home", "signin", "adult", 8)
        self.assertEqual(adb.call_count, 1)
        # A failed trial cannot be pooled even if the untimed check sees the real card later.
        diagnostic = {"kind": "diagnostic", "home_verified": True}
        with self.assertRaises(ValueError):
            runner.validate_batch([diagnostic], set())

    def test_untimed_home_requires_exactly_one_signin_and_a_focused_card(self):
        def simulated(adb, fixture, route, mode, profile, timeout, *, verify_only):
            self.assertTrue(verify_only)
            self.assertEqual((route, mode, profile), ("home", "signin", "adult"))
            fixture.count("signins", signins)
            return None, [{"event": event}], {"version_code": 2, "disabled": "none"}, "local"

        with mock.patch.object(runner, "routed", return_value=contextlib.nullcontext()), \
                mock.patch.object(runner, "emit") as emit, mock.patch.object(runner, "launch", simulated):
            adb = mock.Mock(return_value="Success")
            options = SimpleNamespace(timeout=1, variant="candidate")
            for signins, event in ((0, "home_card_focused"), (2, "home_card_focused"), (1, "app_create")):
                with self.assertRaises(RuntimeError):
                    runner.verify_home(adb, options)
            emit.assert_not_called()
            signins, event = 1, "home_card_focused"
            runner.verify_home(adb, options)
            emit.assert_called_once_with(kind="diagnostic", home_verified=True, build={"version_code": 2, "disabled": "none"})

    def test_gates(self):
        with mock.patch.object(runner.subprocess, "run") as run:
            for serial in ("", "192.0.2.1:5555", "emulator-5554:5555", "device"):
                with self.assertRaises(ValueError):
                    runner.target(serial)
            run.assert_not_called()
            run.return_value.stdout = "0"
            with self.assertRaises(RuntimeError):
                runner.target("emulator-5554")
            self.assertEqual(run.call_count, 2)
            checks = ("", "1", "ranchu", "package:/data/app/fixture/base.apk")
            run.side_effect = [mock.Mock(stdout=value) for value in checks + ("mInTouchMode=false",)]
            runner.target("emulator-5554")
            self.assertEqual(run.call_args_list[-4].args[0][-1], "ro.boot.qemu")
            for state in ("mInTouchMode=true", "", "mInTouchMode=false\nmInTouchMode=true"):
                run.side_effect = [mock.Mock(stdout=value) for value in checks + (state,)]
                with self.assertRaisesRegex(RuntimeError, "touch mode"):
                    runner.target("emulator-5554")

    def test_route_diagnostic_cannot_publish_timing_samples(self):
        options = SimpleNamespace(route="home", state="disk", profile="adult", variant="candidate", membership="same")
        result = dict(build=dict(version_code=2, disabled="none"), fixture=dict(verified=1),
                      actions=[dict(endpoint="home_card_focused", ms=123)], first_frame_ms=None)
        with mock.patch.object(runner, "emit") as emit, mock.patch.object(runner, "trial", return_value=result) as trial, \
                mock.patch.object(runner, "fingerprint", return_value="a"*64):
            runner.verify_route(None, options)
            trial.assert_called_once_with(None, options, verify_only=True)
            self.assertEqual(emit.call_args.kwargs["kind"], "diagnostic")
            self.assertEqual(emit.call_args.kwargs["verified"], ["home_card_focused"])
            self.assertNotIn("123", json.dumps(emit.call_args.kwargs))
            result["first_frame_ms"] = 1
            with self.assertRaises(RuntimeError):
                runner.verify_route(None, options)
            emit.assert_called_once()

    def test_art_state_excludes_other_package_details(self):
        adb = mock.Mock(return_value="  path: hidden\n    x86_64: [status=run-from-apk] [reason=unknown]")
        self.assertEqual("x86_64/run-from-apk", runner.art_state(adb))
        self.assertEqual("unreported", runner.art_state(mock.Mock(return_value="")))

    def test_timeline_and_abort_markers(self):
        line = "run=1 event={} t_ms=100 dt_ms={} requests=1 bytes=20 cancelled=0 stalls=0 heap_kb=2"
        events = runner.trace("\n".join((line.format("process_launch", 0), line.format("saved_home_ready", 40),
                                         line.format("home_card_focused", 52), line.format("sample_ready", 70), "not an event")))
        self.assertEqual(runner.metrics(events, "home", "disk", "adult")[0]["ms"], 52)
        with self.assertRaises(RuntimeError):
            runner.metrics(events, "home", "empty", "adult")
        with self.assertRaises(RuntimeError):
            runner.metrics(events[:-1], "home", "disk", "adult")
        for error in ("connection_error", "auth_error", "rate_limited"):
            with self.assertRaises(RuntimeError):
                runner.trace(error)

    def test_statistics(self):
        self.assertNotIn("p95_ms", runner.summary(list(range(49))))
        self.assertEqual(runner.summary(list(range(1, 51))), dict(n=50, median_ms=25.5, min_ms=1, max_ms=50, p95_ms=48))

    def test_frame_callbacks_distinguish_zero_stalls_from_no_frame_data(self):
        trace = "run=1 event=home_card_focused t_ms=100 dt_ms=50 requests=1 bytes=20 cancelled=0 stalls=0 heap_kb=2"
        def read(line):
            return runner.endpoint_work(dict(endpoint="home_card_focused", ms=50, timeline=runner.trace(line)))
        self.assertNotIn("frames", read(trace))
        self.assertEqual(read(trace + " frames=0")["frames"], 0)
        self.assertEqual(read(trace + " frames=8")["frames"], 8)
        with self.assertRaisesRegex(ValueError, "frame counter"):
            read(trace.replace("stalls=0", "stalls=9") + " frames=8")

    def test_offline_pooling(self):
        config = dict(kind="batch", route="home", state="disk", profile="adult", membership="same",
                      slow_ms=0, device="emulator", variant="candidate", requested=1, apk_sha256="a" * 64)
        events = [dict(run=1, event=name, t_ms=100+ms, dt_ms=ms, requests=1, bytes=8,
                       cancelled=0, stalls=0, heap_kb=2) for name, ms in (
            ("process_launch", 0), ("app_create", 9), ("cache_start", 12), ("cache_ready", 23),
            ("saved_home_ready", 26), ("home_card_focused", 35), ("sample_ready", 40))]
        # Work after the first usable card must stay out of the measured action.
        events[-1].update(requests=20, bytes=300, stalls=4, heap_kb=111)
        build = dict(version_code=1, disabled="none")
        sample = dict(kind="sample", sample=1, first_frame_ms=7, build=build, token="a" * 16,
                      actions=runner.metrics(events, "home", "disk", "adult"))
        end = dict(kind="summary", failures=0, build=build,
                   results=dict(first_frame=runner.summary([7]), process_launch=runner.summary([35])))
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(runner, "emit") as emit:
            paths = [Path(directory, name) for name in ("a", "b")]
            for path in paths:
                sample = dict(sample, token=path.name * 16)
                path.write_text("\n".join(map(json.dumps, [config, sample, end])))
            runner.summarize_files(paths)
            self.assertEqual(emit.call_args.kwargs["spans"]["process_launch/cache"]["median_ms"], 11)
            counters = emit.call_args.kwargs["endpoint_work"]["process_launch"]
            self.assertEqual(counters["requests"], dict(n=2, min=1, median=1, max=1))
            self.assertEqual(counters["bytes"]["median"], 8)
            self.assertEqual(counters["heap_kb"]["median"], 2)
            self.assertEqual(counters["stalls"]["max"], 0)
            self.assertEqual(emit.call_args.kwargs["results"]["first_frame"]["n"], 2)
            with self.assertRaises(ValueError):
                runner.summarize_files([paths[0], paths[0]])
            for header in (dict(config, requested=2), dict(config, apk_sha256="b"*64),
                           dict(config, variant="baseline"), dict(config, state="warm")):
                paths[1].write_text("\n".join(map(json.dumps, [header, sample, end])))
                with self.assertRaises((ValueError, RuntimeError)):
                    runner.summarize_files(paths)
            for incomplete in ([config, sample], [config, end], [config, sample, dict(end, failures=1)]):
                paths[1].write_text("\n".join(map(json.dumps, incomplete)))
                with self.assertRaises(ValueError):
                    runner.summarize_files(paths)
            def write_pair(mode="debug", art="x86_64/speed", digest="b", state="disk", flags="home"):
                before = dict(build, disabled=flags, compilation=mode)
                left = dict(config, variant="baseline", art=art, state=state, apk_sha256=digest*64)
                paths[0].write_text("\n".join(map(json.dumps, [left, dict(sample, token="c"*16, build=before),
                                                               dict(end, build=before)])))
                paths[1].write_text("\n".join(map(json.dumps, [dict(config, art="x86_64/speed"), sample, end])))
            write_pair()
            runner.compare_files(paths[::-1])
            for variant in ("baseline", "candidate"):
                entry = emit.call_args.kwargs["endpoint_work"][variant]["process_launch"]
                self.assertEqual(entry["requests"]["median"], 1)
            self.assertEqual(emit.call_args.kwargs["results"]["process_launch"]["median_delta_ms"], 0)
            self.assertEqual(emit.call_args.kwargs["relevant_flags"], ["home"])
            self.assertEqual(emit.call_args.kwargs["purpose"], "feature")
            self.assertEqual(set(runner.ROUTE_FLAGS), set(runner.ROUTES))
            write_pair(flags="cards")
            runner.compare_files(paths)
            self.assertEqual(emit.call_args.kwargs["relevant_flags"], ["cards"])
            self.assertIn("cards", runner.ROUTE_FLAGS["drawer_collections"])
            self.assertIn("group", runner.ROUTE_FLAGS["drawer_collections"])
            self.assertNotIn("cards", runner.ROUTE_FLAGS["requests"])
            write_pair(flags="collections")
            with self.assertRaisesRegex(ValueError, "do not exercise"):
                runner.compare_files(paths)
            for bad in (dict(mode="optimized"), dict(art="x86_64/run-from-apk"),
                        dict(art="unreported"), dict(digest="a"), dict(state="empty")):
                write_pair(**bad)
                with self.assertRaises((ValueError, RuntimeError)):
                    runner.compare_files(paths)

    def test_cache_check_runs_only_between_fixture_processes(self):
        adb = mock.Mock(return_value="INSTRUMENTATION_RESULT: benchmark_cache=ready\nINSTRUMENTATION_CODE: -1")
        for mode in ("saved-home", "kid-home", "streaming-collections", "search-index", "empty"):
            runner.prepare_cache(adb, mode)
            self.assertEqual(adb.call_args_list[-2].args, (
                "shell", "am", "instrument", "-w", "-r", "-e", "cache", mode,
                runner.PACKAGE + "/com.github.damontecres.wholphin.BenchmarkCache"))
            self.assertEqual(adb.call_args.args, ("shell", "am", "force-stop", runner.PACKAGE))
        for result in ("", "INSTRUMENTATION_CODE: -1",
                       "INSTRUMENTATION_RESULT: benchmark_cache=ready\nINSTRUMENTATION_CODE: 0"):
            adb.return_value = result
            with self.assertRaises(RuntimeError):
                runner.prepare_cache(adb, "empty")
            self.assertEqual(adb.call_args.args, ("shell", "am", "force-stop", runner.PACKAGE))
        adb.reset_mock()
        with self.assertRaises(ValueError):
            runner.prepare_cache(adb, "files")
        adb.assert_not_called()

    def test_apk(self):
        path = "/data/app/~~Ab_2==/tv.theweasel.weaselplex.benchmark-123==/base.apk"
        adb = mock.Mock(side_effect=["package:" + path, "f"*64 + "  " + path])
        self.assertEqual(runner.fingerprint(adb), "f"*64)
        with self.assertRaises(ValueError):
            runner.validate_build(dict(version_code=1, disabled="search"), "candidate")
        with self.assertRaises(ValueError):
            runner.validate_build(dict(version_code=1, disabled="none"), "baseline")
        runner.validate_build(dict(version_code=1, disabled="none", compilation="optimized"), "candidate")
        with self.assertRaises(ValueError):
            runner.validate_build(dict(version_code=1, disabled="none", compilation="unknown"), "candidate")

    def test_request_budget(self):
        runner.check_membership({"validation": 1}, "disk", "same")
        runner.check_membership({"validation": 1, "members": 1}, "disk", "removed")
        runner.check_membership({"members": 1}, "empty", "same")
        with self.assertRaises(RuntimeError):
            runner.check_membership({"members": 1, "validation": 1}, "disk", "same")
        with self.assertRaises(RuntimeError):
            runner.check_membership({"validation": 1}, "disk", "swapped")

    def test_endpoint_precedes_independent_confirmation(self):
        events = [dict(run=1, event=event, dt_ms=i * 10) for i, event in enumerate((
            "benchmark_streaming", "streaming_disk_hit", "streaming_publish", "streaming_title",
            "first_membership_verified", "sample_ready"))]
        result = runner.metrics(events, "streaming", "disk", "adult")
        self.assertEqual(result[0]["ms"], 30)
        with self.assertRaisesRegex(RuntimeError, "prepared streaming tile"):
            runner.metrics(events + [dict(event="streaming_tile_joined", run=1)], "streaming", "disk", "adult")
        for missing in ("streaming_title", "first_membership_verified", "sample_ready"):
            with self.assertRaises(RuntimeError):
                runner.metrics([e for e in events if e["event"] != missing], "streaming", "disk", "adult")
        with self.assertRaises(RuntimeError):
            runner.metrics([dict(run=1, event="benchmark_edit"), dict(run=1, event="sample_ready")],
                           "empty", "disk", "adult")

    def test_play_verification_and_search_index_wait_stay_separate(self):
        def measured(route, *events):
            start = "benchmark_details" if route == "details" else "benchmark_edit"
            data = [dict(run=1, event=e, dt_ms=i * 10) for i, e in enumerate((start,) + events + ("sample_ready",))]
            return runner.metrics(data, route, "warm", "adult")[0]

        instant = measured("details", "movie_remembered", "play_focused", "details_verified")
        self.assertEqual((instant["ms"], instant["verified_ms"], instant["details"]), (20, 30, "remembered"))
        loads = {}
        runner.record(loads, "warm", dict(actions=[instant]))
        self.assertEqual(loads, {"benchmark_details": [20], "verified_play_focus": [30]})
        fresh = measured("details", "details_verified", "play_focused")
        self.assertEqual((fresh["ms"], fresh["verified_ms"], fresh["details"]), (20, 20, "fresh"))
        with self.assertRaisesRegex(RuntimeError, "not verified"):
            measured("details", "play_focused")
        self.assertEqual(measured("empty", "search_index_wait", "search_empty")["index_wait"], "observed")
        self.assertEqual(measured("search", "search_result")["index_wait"], "none_recorded")

    def test_filters_require_a_fresh_grid_draw_for_each_button_without_a_second_publication(self):
        def trace(events, run):
            return [dict(run=run, event=event, dt_ms=i * 10) for i, event in enumerate(events)]

        opening = trace(("benchmark_filters", "streaming_publish", "first_membership_verified"), 1)
        buttons = [event for run, label in enumerate("120", 2)
                   for event in trace(("benchmark_filter_" + label, "streaming_grid_bound", "streaming_title",
                                       "filter_ready"), run)]

        def check(events):
            return runner.metrics(events, "filters", "warm", "adult")

        steps = check(opening + buttons)
        self.assertEqual([step["ms"] for step in steps], [20, 20, 20])
        self.assertEqual(steps[0]["verified_open"], opening)
        self.assertEqual([e for step in steps for e in step["timeline"]], buttons)
        # Verify that an exported batch can actually be re-read and pooled.
        events = [dict(dict.fromkeys(runner.FIELDS, 0), **event) for event in opening + buttons]
        build = dict(version_code=2, disabled="none", compilation="optimized")
        batch = dict(kind="batch", requested=1, route="filters", state="warm", profile="adult", membership="same",
                     variant="candidate", slow_ms=0, device="emulator", apk_sha256="b" * 64)
        row = dict(kind="sample", sample=1, token="a" * 16, actions=check(events), build=build,
                   fixture=dict(validation=1, members=1))
        footer = dict(kind="summary", build=build, failures=0,
                      results={step["action"]: runner.summary([step["ms"]]) for step in steps})
        runner.validate_batch([batch, row, footer], set())
        del row["actions"][0]["verified_open"]
        with self.assertRaises(RuntimeError):
            runner.validate_batch([batch, row, footer], set())
        # The older path publishes a list from the service before the same grid bind.
        legacy = buttons[:1] + trace(("streaming_publish",), 2) + buttons[1:]
        self.assertEqual(len(check(opening + legacy)), 3)
        with self.assertRaisesRegex(RuntimeError, "before the selected list"):
            check(opening + buttons[:3] + trace(("streaming_publish",), 2) + buttons[3:])
        for missing in ("streaming_publish", "first_membership_verified", "streaming_grid_bound",
                        "streaming_title", "filter_ready"):
            with self.assertRaises(RuntimeError):
                check([e for e in opening + buttons if e["event"] != missing])
        late_draw = buttons.copy()
        late_draw[2], late_draw[3] = late_draw[3], late_draw[2]
        with self.assertRaises(RuntimeError):
            check(opening + late_draw)
        with self.assertRaises(RuntimeError):
            # A missing press on the measured visit must never inherit a primer's result.
            check(opening + buttons + trace(("benchmark_filters", "streaming_publish", "first_membership_verified"), 5))

    def test_drawer_requires_a_menu_click_and_card_focus_on_the_current_trip(self):
        for route in ("drawer_movies", "drawer_shows", "drawer_collections"):
            def action(*events):
                proof = ("collections_verified",) if route == "drawer_collections" else ()
                names = ("benchmark_" + route, *events, *proof, "sample_ready")
                rows = [dict(dict.fromkeys(runner.FIELDS, 0), run=3, event=name, dt_ms=10 * i)
                        for i, name in enumerate(names)]
                return runner.metrics(rows, route, "warm", "adult")[0]
            visit = action("drawer_clicked", "library_reused", "first_focused_card")
            self.assertEqual((visit["page"], visit["ms"]), ("retained", 30))
            with self.assertRaises(RuntimeError):
                action("library_reused", "first_focused_card")
            with self.assertRaises(RuntimeError):
                action("drawer_clicked", "library_reused")
            with self.assertRaisesRegex(RuntimeError, "before side-menu selection"):
                action("library_reused", "first_focused_card", "drawer_clicked")
            if route == "drawer_collections":
                with self.assertRaisesRegex(RuntimeError, "Collections cache"):
                    action("drawer_clicked", "collections_cold", "first_focused_card")

    def test_partial_collections_time_first_focus_and_require_a_verified_complete_grid(self):
        def read(*stages):
            names = ("benchmark_collections", "collections_cold", *stages)
            events = [dict(dict.fromkeys(runner.FIELDS, 0), run=7, event=name, dt_ms=10 * i)
                      for i, name in enumerate(names)]
            return runner.metrics(events, "collections", "disk", "adult")[0]

        prefix = ("collections_group_shown", "first_focused_card", "collections_prefix_verified")
        result = read(*prefix, "collections_verified", "sample_ready")
        self.assertEqual((result["opening"], result["ms"], result["complete_ms"]), ("group", 30, 50))
        result = read("first_focused_card", "collections_verified", "sample_ready")
        self.assertEqual((result["opening"], result["ms"], result["complete_ms"]), ("complete", 20, 30))
        with self.assertRaisesRegex(RuntimeError, "Complete Collections"):
            read(*prefix, "sample_ready")
        with self.assertRaisesRegex(RuntimeError, "Complete Collections"):
            read(*prefix, "sample_ready", "collections_verified")
        with self.assertRaisesRegex(RuntimeError, "Unexpected partial"):
            read("first_focused_card", "collections_prefix_verified", "collections_verified", "sample_ready")

    def test_retained_library_needs_new_focus_and_cannot_be_pooled_with_a_rebuild(self):
        def events(route, path, end="first_focused_card"):
            proof = ("collections_verified",) if route == "collections" else ()
            names = ("benchmark_" + route, path, end, *proof, "sample_ready")
            return [dict(dict.fromkeys(runner.FIELDS, 0), run=1, event=event, dt_ms=10 * i)
                    for i, event in enumerate(names)]

        for route in ("collections", "movies", "shows"):
            held = events(route, "library_reused")
            result = runner.metrics(held, route, "warm", "adult")[0]
            self.assertEqual((result["page"], result["ms"]), ("retained", 20))
            with self.assertRaises(RuntimeError):
                runner.metrics(held, route, "disk", "adult")
            with self.assertRaises(RuntimeError):
                runner.metrics(events(route, "library_reused", "library_card_focused"), route, "warm", "adult")
        with self.assertRaises(RuntimeError):
            runner.metrics(events("collections", "collections_cold"), "collections", "warm", "adult")
        build = dict(version_code=2, disabled="none", compilation="optimized")
        batch = dict(kind="batch", requested=1, route="collections", state="warm", profile="adult", membership="same",
                     variant="candidate", slow_ms=0, device="emulator", apk_sha256="b" * 64)
        footer = dict(kind="summary", build=build, failures=0,
                      results={"benchmark_collections": runner.summary([20])})
        with tempfile.TemporaryDirectory() as directory:
            paths = []
            for i, path in enumerate(("library_reused", "collections_memory")):
                actions = runner.metrics(events("collections", path), "collections", "warm", "adult")
                row = dict(kind="sample", sample=1, token=str(i) * 16, actions=actions, build=build)
                file = Path(directory) / (path + ".jsonl")
                file.write_text("\n".join(map(json.dumps, [batch, row, footer])))
                paths.append(file)
                self.assertEqual(runner.summarize_files([file], report=False)["page"], "retained" if not i else "rebuilt")
            with self.assertRaisesRegex(ValueError, "retained and rebuilt"):
                runner.summarize_files(paths, report=False)

    def test_switch_has_no_measured_login(self):
        args = SimpleNamespace(route="home", state="disk", profile="switched", membership="same",
                               slow_ms=0, timeout=10)
        adb = mock.Mock(return_value="Success")
        phases = []

        def fake_launch(adb, fixture, route, mode, profile, timeout):
            phases.append(mode)
            if mode == "prime":
                fixture.count("signins", 2)
            else:
                fixture.count("verified")
            events = [dict(event=name, run=1, dt_ms=i) for i, name in enumerate(
                ("benchmark_switch", "profile_picked", "home_card_focused", "sample_ready"))]
            return 100, events, dict(version_code=1, disabled="none"), "a"*16

        with mock.patch.object(runner, "launch", side_effect=fake_launch):
            row = runner.trial(adb, args)
        self.assertEqual(phases, ["prime", "restore"])
        self.assertNotIn("signins", row["fixture"])
        self.assertEqual(row["actions"][0]["ms"], 2)

    def test_stop_first_failure(self):
        args = SimpleNamespace(emulator="emulator-5554", route="home", state="disk", profile="adult",
                               membership="same", slow_ms=0, runs=10, variant="baseline")
        with mock.patch.object(runner, "target"), mock.patch.object(runner, "fingerprint"), \
                mock.patch.object(runner, "art_state", return_value="x86_64/speed"), mock.patch.object(runner, "emit") as emit, \
                mock.patch.object(runner, "trial", side_effect=RuntimeError("connection failed")) as trial:
            with self.assertRaises(RuntimeError):
                runner.measure(args)
            trial.assert_called_once()
            self.assertEqual(emit.call_args.kwargs, dict(kind="summary", failures=1, build=None, results={}))


def self_check():
    suite = unittest.defaultTestLoader.loadTestsFromModule(__import__(__name__))
    if not unittest.TextTestRunner().run(suite).wasSuccessful():
        raise SystemExit(1)


if __name__ == "__main__":
    unittest.main()
