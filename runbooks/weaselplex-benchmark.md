# WeaselPlex navigation benchmark

Use only for requested performance tests on a dedicated local Android TV emulator. The
runner clears `tv.theweasel.weaselplex.benchmark` before **each** trial. Keep the emulator
isolated from production, use US English, and leave it awake and unlocked. Select
D-pad mode on its launcher before starting a batch. A touch-mode emulator may focus
the strip instead of a card. The runner refuses that state. Never send keys to help
a focus check after launch. Do not sign in with a household account. This runner is
emulator-only. For requested measurements on the household Shield, use the separate
[paced Alpha procedure](weaselplex-alpha.md#paced-shield-cold-starts).

## Prepare a matched pair

Run `./scripts/test-navigation.sh` on the build worker for WeaselPlex navigation tests
and the offline benchmark harness checks. The [collection revision prototype](weaselplex-collection-revision.md)
has its own standalone command. The [December 15 results](weaselplex-navigation-results-2026-12-15.md)
and [December 16 follow-up](weaselplex-shield-followup-2026-12-16.md) document earlier timing experiments.

Use the [benchmark build procedure](weaselplex-alpha.md#isolated-cold-start-benchmarks).
Run `python3 -B scripts/benchmark-startup.py --self-check` first. These offline tests start
local HTTP fixtures and use mocks for ADB. They need Python 3.10+ and its standard library.

Use the same `weaselfinBenchmark` Gradle variant, source checkout, benchmark driver,
fixture version, timing instrumentation, debug signing, ABI and emulator configuration
for both APKs. Keep the baseline and candidate APKs separately
under your own working directory for the test. Pass the extra Gradle argument
`-PWeaselPlexPerfDisabled=home,streaming,collections,group,search,navigation,cards` for the combined
control or disable just the change under evaluation. Omit this property for the candidate.
The `group` switch isolates the smaller, member-scoped first Collections request.
Disabling `collections` also disables that request. Use a fresh visit to measure it.
The `cards` switch controls deferred creation of poster badges, the progress bar
and the image fallback. The `streaming` switch also controls deferred movie and
series metadata on other screens. The empty Requests fixture has no title cards.
Treat combined results as the effect of the group of changes.
An opt-out comparison measures the guarded code paths. For a historical baseline record
the exact source revision and any local patch, including the Requests cooldown change.
Record the emulator image, ABI, acceleration, CPU, memory, resolution and network settings
beside the results. Keep software emulation separate from hardware-accelerated trials and
Shield observations.

The default build permits debugging. To compare the same routes with R8 enabled
and Android debugging disabled, pass `-PWeaselPlexOptimizeTrial=true` to **both**
benchmark builds. Keep compilation mode fixed when testing navigation features.
Use the ordinary package and signing rules for the isolated benchmark. The
separate `--optimized` Alpha option is for a requested on-device check. It
cannot be used as a fixture client.

Install each benchmark APK on the same local emulator before its batch. The runner checks
the selected emulator serial, QEMU property, hardware and package before clearing data.
Each process gets a separate pair of ephemeral servers on 127.0.0.1 through ADB reverse
with `--no-rebind`. The runner stops the package and removes only its own mappings. A
setup connection closed by the deliberate stop cannot affect the next process. The app has
fixed loopback URLs, disabled backups and updates. The fixtures have no upstream, auth
input, custom address or arbitrary response file. The benchmark-only driver waits for
a rendered profile tile and uses the chooser's Quick Connect flow. Priming and restore
go through the app's own session checks, storage and caches.

## Run one scenario

The following Bash example assumes the intended benchmark APK is installed. The
runner checks the installed base APK's SHA-256 before the batch and after each trial.
The driver reports its version code, compilation mode and disabled feature names.
Benchmarks built before the mode was logged used debug compilation. `--variant baseline`
requires at least one disabled feature. `--variant candidate` requires none. The label
cannot enable or disable code. Keep each APK unchanged across all its batches, including
the compiler's build timestamp. The runner also records each installed package's
reported Android Runtime compilation state and rejects changes during a batch.
Keep it identical across the two arms. When using ahead-of-time compilation on a
disposable emulator, use the same command after each install, for example
`adb -s emulator-5554 shell cmd package compile -f -m speed tv.theweasel.weaselplex.benchmark`.
Record that choice alongside the results. The instrumentation for checking or
emptying the cache runs between stopped fixture processes inside the isolated
benchmark package. It works with debugging disabled and accepts only the named
fixture caches or the empty-cache action.

```bash
set -e
serial=emulator-5554
python3 -B scripts/benchmark-startup.py --emulator "$serial" \
  --variant baseline --route home --state disk --runs 2 > home-disk-baseline-01.jsonl
```

Alternate short baseline and candidate batches, swapping only the APK between batches.
For screening collect at least ten successful samples per route, state, profile, delay and
build. Keep individual JSONL files. A single run is a smoke check. Use `--timeout 180`
to allow more time for slow emulators to show a verified result. Stop on the first failed
sample, including HTTP 429, authentication errors and connection failures. Investigate
separately before starting a new batch. The runner never retries an invalid sample.

For a functional route check only, `--verify-route emulator-5554 --route home --state disk --timeout 600`
performs one setup and restore using the same cache, endpoint and fixture checks as a trial.
It emits a diagnostic without times. No diagnostic is eligible for the comparison pool.

On a software emulator Android can time out before application startup. If logs show
an OS launch timeout before any HTTP calls, a separate `--verify-home emulator-5554
--timeout 240` diagnostic can check the synthetic chooser, one sign-in and a focused
adult Home card. It clears the dedicated benchmark package once. It emits no timing
sample, and `--summarize` rejects its output. Keep the failed launch in the report.
Do not run this diagnostic after authentication, rate-limit or connection failures.

| Option | Scenario |
| --- | --- |
| `--route chooser` | Default. Cold signed-out first frame, followed by a visible synthetic chooser tile. |
| `--route home` | Active profile and policy must match. A real, enabled fixture title must hold focus. |
| `--profile restricted` | Home with a parental ceiling and a separate catalogue. Requests sign-in fails the trial. |
| `--profile switched` | Disk Home only. Prime the restricted and adult accounts with Quick Connect, then restart. Time the saved junior tile click through verified Home focus. Any new sign-in during that launch fails the trial. |
| `--route streaming` | Open Netflix using the same Home row item the tile supplies, verify the first published list in order and require the correct selectable title on screen. |
| `--route filters` | Exercise Movies, Shows and All through the visible buttons. Check types, counts (1,737, 559, 2,296), visible title and focus. |
| `--route collections` | Time focus on Spotlight 100. Check the full list and final count before leaving. |
| `--route movies`, `shows`, `details` | Check the correct library title type or the focused Play button. Playback never starts. |
| `--route drawer_movies`, `drawer_shows` | Focus and click the actual side-menu row. A warm trial opens the target, switches to the other library, then times the return through automatic focus on a matching card. |
| `--route drawer_collections` | Click Collections in the side menu. A warm trial first opens Collections and returns to Home. |
| `--route search`, `empty` | Set the real search edit field and wait for a verified result card or the empty message. |
| `--route requests` | Wait for connected Requests, canonical refresh and the visible empty queue. |
| `--slow-ms 400` | Add 400 ms to each Requests response and to media profile, preference, list, detail, library and resume reads. Use identical delays across a pair. |

The delay leaves image requests, public server information and the media sign-in
flow alone. It models waiting for responses. It cannot reproduce TLS, server CPU
or device scheduling. A batch with a nonzero delay requires the
`media_reads_and_requests` fixture model. Earlier versions only delayed the
unscoped items endpoint and Requests.

For streaming disk trials, choose `--membership same` (default), `added`, `removed`,
`swapped` or `restricted`. The added case also accepts `--changed`. The swap replaces the
first title without changing the total. The probe returns the new title, so the client
must discard its saved list even though the count still matches. A count-only client
fails this check. A swap elsewhere in the list can still escape this one-title probe.
The restricted case removes the
first title from the server's visible list, excludes it from lookups and refuses a direct
detail fetch. It models a server-side visibility change on the current adult account.
It does not change the Android parental policy.

The streaming, filters and drawer routes disable Home's delayed background prefetch of
service lists in both benchmark arms. This keeps cache preparation independent of
how long the emulator takes to reach the service or draw multiple libraries.
The direct-entry library routes and the Alpha keep normal prefetch behavior.
The fixture supplies a saved Popular ranking for
Netflix, which keeps any request for rankings inside the emulator test.

The runner checks the following membership request counts. A first uncached open
must make one bulk query and no count query. A saved
unchanged list must make one count query and no bulk query. Changed lists must make
one count and one bulk query. Warm measurements cover the first open and the revisit
in the same process, so together they must make one bulk and one count query. A
prefetch that changes those conditions invalidates the timing. The driver captures
the first published NEW list before UI collection and checks every ordered ID.
The real grid still has to show the expected title.

The driver checks that the drawer click precedes focus in the new library.
For streaming, the grid waits for a selectable first card whose bound title matches
the new list. It measures the first nontransparent frame with positive alpha
all the way to the window. The entrance animation can still be running. During a filter change it
also requires the expected list size, so a movie left on screen from All
cannot finish the Movies trial. When the service publishes a new list, the first
publication must precede the visible title.

A verified list can answer a type change locally. Each filter trial must include a
fresh grid bind followed by a selectable title at pre-draw, in the Movies, Shows,
All sequence on the final visit. The first action saves the initial verification
in `verified_open` for offline checks. Its times and requests are excluded from
the button results. Older filter batches without this evidence cannot be pooled.
The controlled service cases suppress background preparation on Home, including a
focused tile's disk read. A `streaming_tile_joined` marker invalidates the sample.

On a warm library visit, `page` records whether the app kept the actual screen
(`retained`) or created a new screen (`rebuilt`). The runner rejects pooling those
paths within one group. Collections, Movies and TV Shows require a newly focused
card for that visit even when the page was kept. A valid adult Home target can be
a regular title or the first real streaming service tile. Restricted Home requires
a card from the restricted fixture.

Both Collections routes check the first 40 IDs when a partial group is in focus.
Before returning to Home or finishing a trial, the driver verifies all 81 IDs in
order, the visible 1 / 81 count and continued focus on Spotlight 100. The timed
endpoint stays at first card focus. `complete_ms` includes the later check.
`opening` records whether the driver saw a partial group or the complete list
when focus arrived. Pool each path separately.

The driver invokes the shell's navigation API, filter click handlers and edit field.
These measure app-side actions. Remote key transport, manual PIN entry and typing speed
are outside this benchmark. Fixtures use synthetic titles and a small deterministic PNG.
Actual server query costs require a separately controlled representative Jellyfin test
instance. Delays here cannot establish a server speedup.

- **Empty** (`--state empty`) signs in once for setup, stops the process and removes the
  benchmark cache directory. Credentials and settings remain available for normal
  restoration. The chooser instead starts with a fresh install.
- **Disk** (`--state disk`, default for signed-in routes) primes Home and the requested
  route, then stops the process and starts again. The runner requires a saved snapshot for
  Home and streaming scenarios, a saved title index for the Search scenarios and the
  saved-render marker for adult Home. Disk state
  describes the process restart. In-memory-only caches, including grouped Collections,
  will be cold.
- **Warm** (`--state warm`) signs in, primes the route and revisits it without restarting.
  Home uses the shell's reload action. The saved-profile switch requires disk mode.
  Setup launch time is excluded from the warm summary.

## Read results

Each file contains one batch header, each accepted sample, any failure and a summary.
Pool matching files separately per build. The summary rejects duplicate sample tokens,
missing trials, inconsistent summaries, different APK hashes, feature flags or scenarios. The following commands combine five two-run batches per build.

```bash
python3 -B scripts/benchmark-startup.py --summarize home-disk-baseline-*.jsonl
python3 -B scripts/benchmark-startup.py --compare home-disk-baseline-*.jsonl home-disk-candidate-*.jsonl
python3 -B scripts/benchmark-startup.py --summarize home-disk-candidate-*.jsonl
```

Compare the action's median, min, max, n and failure count. The nearest-rank p95 appears
only at 50 or more successes. Each sample retains the action's event timeline, request
count, response body bytes, cancellations, frame stalls and sampled peak Java heap.
Both commands report these counters under `endpoint_work` at the exact action marker
used for latency. Each counter has its own minimum, median, maximum and sample count.
The `frames` counter gives the number of valid FrameMetrics callbacks received by
that point. A zero or missing count leaves stalls unmeasured. Delivery is asynchronous,
so the totals can miss the last draw or include a callback from a preceding action.
Counts include concurrent calls started during the action. The fixture counters
cover the longer launch window, including the driver's later checks. Android's
`first_frame_ms` comes from `am start -W`. Cold Home measures from Android's process
start clock on API 24+, with `app_create` recorded separately. On older images the clock
starts in Application.onCreate. Keep Android launch time separate from app events.

The `endpoint` field identifies the application marker used for latency. Home and
libraries use real card focus, details uses Play focus, streaming and filters use the
selectable grid's draw marker, and search uses the verified match or completed empty
result. Requests records entry and also requires a completed refresh before acceptance.
For details, `verified_play_focus` is the later of Play focus and the confirmed
movie render. A remembered header can give the viewer focus before that point.
The comparison labels each arm as `remembered` or `fresh`. Search records whether
the app reported waiting for the index during the edit. A missing wait marker
does not establish when the index first became ready. The summary keeps these
paths separate within each arm.

The comparison includes the disabled flags relevant to the route. Requests has
no directly gated feature, so a Requests pair is a control for run-to-run noise.
Other comparisons need at least one flag affecting the route. Several routes
can also share background work or card binding changes. A combined comparison
cannot identify the contribution of each individual change.

The driver's independent visible-state checks, `sample_ready`, `filter_ready` and the
one-second observation window for posters and failures are excluded from latency.
One PID-filtered logcat stream supplies the trace. No remote input or periodic ADB
polling is needed during the timed action.

The pooled report gives first milestone offsets and matching start-to-ready spans.
Identify the slowest completed span, then inspect its overlap with the other work in
individual traces. Never sum concurrent stages or infer a bottleneck from a missing
marker. Report failures and missing milestones alongside timings. Keep sign-in cooldown
and retry simulations separate from timing batches.
