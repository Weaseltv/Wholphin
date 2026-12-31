# Agent standing rules (Wholphin / WeaselPlex Android TV)

- This is the WeaselTV fork of Wholphin (WeaselPlex Android TV). Keep customer-facing naming WeaselPlex.
- Update WeaselTV Command Center / Products in Notion as part of finishing work.
- Notion MCP: Claude is Connected on T3 workers. Codex needs a one-time `codex mcp login notion` on that machine (OAuth is machine-local).
- Do not invent new Products from chat folders. Link work to existing Products rows.
- No production secrets in the repo.
- Live TV and Music were deleted from this app on 2026-11-12 (v1.2.48): the owner will never use them. Leave them out of audits, plans and reviews, and if an upstream merge brings their code back, remove it again. Theme songs, music videos and playlists are kept.

## Machines: use every free worker, never queue (owner, 2026-12-30)

The owner pays for several workers to speed work up and never have queuing. Any thread may use any
of them for any part of its job, without asking. This replaces the 2026-10-12 rule that kept a
thread's work on the machine it was opened on. If an old branch, plan, runbook, Notion page or
thread still says that, this section wins.

| Worker (`hostname`) | SSH alias | Size | Use it for |
|---|---|---|---|
| `dell-laptop` (`100.117.114.40`) | `dell-laptop` | 12 CPUs, 12 GB | builds, tests, emulators |
| `justin-ThinkCentre-M73` (`100.87.100.109`) | `thinkcentre` | 8 CPUs, 15 GB | builds, tests, emulators |
| `t3-ovh` (`100.115.38.48`) | `t3-ovh` | 6 CPUs, 11 GB, small disk | builds, tests, emulators |
| `srv1160496`, the T3 VPS (`100.72.23.45`) | `srv1160496` | 4 CPUs, 15 GB, no KVM | builds and tests, no emulators |

- Before a heavy job (a full build, a test suite, an emulator), look at all four and start it on a
  free one. Never wait for a busy machine's build lock while another suitable worker is free:

```bash
check='echo "$(hostname): load $(cut -d" " -f1 /proc/loadavg) of $(nproc) CPUs, $(free -g | awk "/^Mem/{print \$7}") GB memory free, $(df -h / | awk "END{print \$4}") disk free, build lock $(flock -n /tmp/thinkcentre-build.lock true && echo free || echo busy)"'
bash -c "$check"
for h in dell-laptop thinkcentre t3-ovh srv1160496; do
  ssh -n -o BatchMode=yes -o ConnectTimeout=8 "$h" "$check" 2>/dev/null || echo "$h: no answer (normal for the machine you are on)" &
done; wait
```

- Split work that doesn't depend on each other: one branch's checks per worker, modules of a long
  test run over two workers, or a separate thread or subagent on each worker.
- Run one heavy job at a time per worker, under that worker's lock
  (`flock /tmp/thinkcentre-build.lock`). Only when every suitable worker is busy may a job wait.
  Run the check above again right before you wait, and every five minutes while you wait: on
  2026-12-31 a release build sat in a queue while the ThinkCentre was idle.
- Move code through GitHub only: push the branch, then make a new worktree on the other worker.
  Never change one branch on two machines at once, and never copy credentials between machines.
- Remove what you made on the other worker when you are done, and say in your report which worker
  ran what.
- Rules that send a kind of job to a specific machine still apply: Shield installs go through the
  ThinkCentre as described below, and release signing happens only where the key already is.
- Never build or test on production (NC1).
- Identify a machine by hostname, never by matching an IP address to
  documentation: addresses get reused. 135.148.43.25 was the old production
  server until 2026-10-27 and is now t3-ovh.
- Follow these rules even when Notion is unavailable or has not been read.

### Keep all four machines' code current

All four machines keep a main checkout at `~/work/weaselfin/Wholphin`, and T3
worktrees branch from it. That copy must never be more than a day behind GitHub.
On 2026-10-12 the ThinkCentre's copy was four weeks old.
On the laptop, T3 worktrees branch from `~/Wholphin`; the script updates that copy too.

- Start every task from fresh code: `git fetch --all --prune`, then branch from
  `origin/weaselfin`, not a local `weaselfin` that may be stale. If the main
  checkout is more than a day behind, run `./scripts/sync-machines.sh` first.
- Finishing a task that pushed or merged code includes refreshing all four
  machines: push your branch first (GitHub is the only transfer; never copy code
  between machines), then run `./scripts/sync-machines.sh`. It updates this
  machine and the other three (of VPS, ThinkCentre, t3-ovh and laptop). If one
  can't be reached, it says so and still updates the others.
- The script never discards changes or touches other threads' worktrees. Report
  anything it couldn't update, and say in your report if a machine
  could not be reached.
- All four machines sign Alpha builds with the same non-production debug key
  (`~/.android/debug.keystore`, mode 0600; synced 2026-10-12, copied to t3-ovh
  2026-10-31 with the owner's approval), so an Alpha from any of them installs
  over the others'. Never commit it. The release key is separate: see
  "Stable releases" for where it is and how it may be used.

### Sending files to the owner's Windows PC: Taildrop

The owner's Windows PC is `desktop-gualr4f` (`100.72.194.48`) on the same
Tailscale network. It has no SSH, so never try `ssh`/`scp`, and never send files
as T3 thread attachments instead. When the owner asks for files on their PC
(for example "save to `C:\Users\justi\Desktop\...`"), send them with Taildrop
from any worker:

```bash
tailscale file cp <file> [<file> ...] desktop-gualr4f:
```

Taildrop delivers to the PC's Downloads folder; agents cannot choose the
Windows folder. Say so in the report and give the target folder the owner asked
for. Taildrop files *from* the PC arrive with `tailscale file get <dir>`.

## Android ship workflow

### Shared Alpha baseline (owner recovery, 2026-11-03)

- The current combined Alpha branch is `alpha/weaselplex-tv`. It includes accepted
  request status/notifications (`9b4b0cff`) and episode-number ranges (`ca008156`).
  `weaselfin` contains it since v1.2.44 (2026-11-03), so fresh task branches from
  `origin/weaselfin` already have it. Merge `origin/alpha/weaselplex-tv` before
  building an Alpha only if it has commits `weaselfin` lacks
  (`git log origin/weaselfin..origin/alpha/weaselplex-tv`). Never install an
  isolated feature branch that predates this baseline.
- Alpha versionCode 2 rejects older versionCode-1 Alphas that omitted these
  features. For `INSTALL_FAILED_VERSION_DOWNGRADE`, merge the combined baseline
  and rebuild. Do not bypass it with `adb install -d`, uninstalling or clearing data.
  Routine uncommitted tweaks on top of the combined baseline remain supported.

### Alpha testing and release cadence

- Follow this workflow even when Notion is unavailable or has not been read.
  These instructions and `runbooks/weaselplex-alpha.md` are kept in the repo.
- Routine fixes/changes default to **Alpha testing**, not a customer release.
  Build with `./scripts/build-alpha.sh` (arm64-v8a for the Shield), or
  `assembleWeaselfinAlpha`. See `runbooks/weaselplex-alpha.md`.
- Alpha installs as **WeaselPlex Alpha** (`tv.theweasel.weaselplex.alpha`),
  preserves its own settings across Alpha installs, and has customer updating
  disabled. Do not publish Alpha APKs under the stable release asset names.
- Accumulate finalized changes on a development/batch branch. Only publish a
  stable customer release when the owner explicitly asks to ship/publish it;
  asking for an APK to test does not authorize a customer release.
- Asking to merge a PR does not authorize a customer release either. Merge the
  code without creating a release tag or publishing APKs unless separately asked.

### User-guide capture Shield (owner, 2026-11-12, 2026-11-20 and 2026-11-25)

- Since 2026-11-25 the WeaselPlex user guide (`Weaseltv/weaseltv-guides`) is captured on the
  household Shield at `192.168.0.24:5555` on the home network. The spare Shield
  (`192.168.0.113`) is no longer used.
- For the guide, agents may use this Shield however the work needs. They may sign out or remove
  any profile, including the owner's, clear WeaselPlex app data, and install any build: the stable
  release, Alphas and the guide capture build. They may also sign in the demo accounts (Alex,
  Sam with a PIN, kid profiles), reboot, drive the app and capture. They don't need to restore it
  afterwards (owner, 2026-11-25).
- The no-launch/no-input/no-screen-capture rules under "Fast Alpha iteration" below are about the
  owner's own Alpha verification. They don't apply to guide work on this Shield.
- Reach it only over ADB from the ThinkCentre (`ssh thinkcentre`, then
  `adb -s 192.168.0.24:5555`), not over Tailscale. Build on any free worker and copy the APK
  to the ThinkCentre under `~/work/`.
- The guide capture build (`scripts/build-alpha.sh --guide-capture`, which never sets
  `FLAG_SECURE`) is never published and never built as a release (Gradle refuses).
- Leave the Shield's other apps (Projectivy, Tailscale, WeaselTV) alone; they aren't part of the
  guide.

### Fast Alpha iteration (owner policy, 2026-10-07)

- Optimize routine Alpha tweaks for turnaround: make the change, build only the
  arm64 Alpha APK, install it via the ThinkCentre, and hand it back to the owner.
  Build completion and `adb install -r` returning `Success` finish the iteration.
- Skip optional checks unless the owner explicitly requests them: writing or
  running tests, lint, formatting/pre-commit suites, extra reviews, APK signature/
  checksum/native-library inspections, screenshots and visual checks. Keep the
  build helper's existing Alpha-package/native-dependency safeguards.
- The owner performs Alpha verification. Do not launch/navigate the app, send
  remote input, inspect the launcher, capture screens, query installed package
  metadata or run playback/D-pad/device tests before or after installation.
  Use device diagnostics only to resolve an actual connection/install failure.
- Do not require a clean tree, commit, PR, merge or CI result before delivering
  an Alpha tweak. The helper records the source and uncommitted changes. Track
  finalized changes afterward without delaying the owner's installed build.
- Keep the active Alpha worktree's build outputs and Gradle/Kotlin caches across
  tasks. Do not run `clean` or delete incremental state after each install.
  The Alpha cache exception below overrides the generic cleanup requirement.
- Report briefly: what changed and whether the Alpha build/install succeeded.
  Leave visual verification to the owner; do not claim it was performed.

### Repeated startup benchmarks (owner, 2026-12-16)

- For requested Shield performance tests, use the [paced Alpha procedure](runbooks/weaselplex-alpha.md#paced-shield-cold-starts).
  Keep the installed Alpha, profile and saved data in place. Space cold starts at
  least two minutes apart and wait for Home and Requests to finish refreshing
  before another start. This exception does not change routine Alpha installs.
- Use the [isolated emulator and local fixtures](runbooks/weaselplex-alpha.md#isolated-cold-start-benchmarks)
  for rapid repeats, synthetic profiles, cache resets or simulated failures.
- Stop a run on the first HTTP 429, authentication failure or connection error.
  Keep failed samples out of timing comparisons. Do not switch builds or clear app
  data to try again against the same services.

### Shield installs via the ThinkCentre (owner, 2026-12-31)

- Before installing from an existing thread, fetch and read the **Shield install**
  section of `git show origin/weaselfin:runbooks/weaselplex-alpha.md`. Use it
  over older worktree instructions, thread context and historical delivery notes.
- Use the ThinkCentre (`justin-ThinkCentre-M73`) for all household Shield installs,
  including routine Alpha updates. Use the home network at `192.168.0.24:5555`.
  Do not use the Shield's Tailscale address.
- Build on any free worker with `./scripts/build-alpha.sh` or reuse the
  intended arm64 Alpha APK if already built. From another worker, copy only
  that APK under `~/work/` on `thinkcentre` and run the install there through SSH.
  On the ThinkCentre itself, use the original APK. See the
  [Alpha runbook](runbooks/weaselplex-alpha.md#shield-install) for commands.
- Run `./scripts/install-shield-alpha.sh "$apk"` from the worker with the finished APK.
- If ADB reports that authorization is pending or the Shield is unauthorized,
  **wait 10 seconds and retry automatically once** with the same APK. Give the
  owner time to accept the prompt before pausing or asking them to resume.
  This applies even when following older instructions without the retry.
- Retain the shared Alpha debug signing key and install in place to preserve
  login and settings. Never uninstall or clear data to work around a signing
  mismatch. The owner approves ADB authorization if prompted.
- Remove the temporary transfer copy after installation. Leave the original
  build in the worktree. For Alpha verification, stop at `Success` and leave
  the app unopened for the owner.
- If the retry fails or a different connection error occurs, stop and report the problem. A paused install
  stays paused until the owner resumes it.

### Fast releases: never repeat a check on the same code (added 2026-12-31)

The owner needs a fix released the same day. Tests that already passed on identical code add
waiting, not safety.

- **Same code, same result.** Compare trees, not commits:
  `git rev-parse <tested commit>^{tree} <release commit>^{tree}`. When both lines match, use the
  earlier result and name it in your report. Run a check again only when the code, the tools or
  the check itself changed, or when the earlier run failed or is incomplete.
- **The pre-release check may run before the merge**, on the PR head. It counts for the merge commit when
  the trees match. Its test files may be split over two workers when every file has a result.
- **Do independent work at the same time**, on different workers: the signed build, the notes,
  emulator checks, the guide.
- **Report the time.** Every release report says how long it took from the owner's request to live, the
  slowest step with its minutes, and how long it waited for a machine or another agent. If a
  step repeated something or waited needlessly, fix the script or this file in the same task.

### Stable releases

Official publish = deterministic pre-release check -> merge to `weaselfin` -> tag that merge commit -> signed APK from the tag. No pre-merge device check required.

- **Pre-release deterministic test gate (owner, 2026-12-18):** Before tagging or publishing any stable release, run `./scripts/pre-release-check.sh --version X.Y.Z` (runs the full offline JVM/Robolectric unit + screen-smoke suite covering every Settings screen, XML layout, destination route, update flow, Home, Library, Search, Requests, and Kids, and checks the `WhatsNewNotes` entry). Do not tag or publish if it fails; skip only if the owner explicitly instructs to bypass tests for an emergency hotfix. This gate applies to stable releases only and does not slow down **Fast Alpha iteration**.

Ship branch is **`weaselfin`** (not upstream `main`). All WeaselPlex release tags (`v1.1.x`, etc.) are on `weaselfin`. Do not publish from `main` unless the owner explicitly changes that policy.

Release signing: release builds need the WeaselFin signing keystore (same key as prior installs). Unsigned APKs will not upgrade over existing installs.

- The release key is on all three machines: the VPS, the ThinkCentre and t3-ovh. The t3-ovh copy was made on 2026-11-12 at the owner's request, from the VPS. So a release is built and signed on the thread's own machine, like everything else.
- On each machine: `~/keystores/weaselfin-release.jks` (directory 0700, file 0600). Its signing settings are in the gitignored `local.properties` (0600) of the main checkout `~/work/weaselfin/Wholphin`, and their `weaselfin.storeFile` points to that `.jks`. t3-ovh also keeps an identical copy as `~/keystores/weaselfin-release.properties`; the VPS and the ThinkCentre have no such file (checked 2026-11-24).
- To build in any other checkout or worktree, copy the main checkout's `local.properties` in (mode 0600) and delete the copy when the build is done.
- Never print, log or commit the key, the settings file or their values. To inspect the settings, show names only. The file has Windows line endings, which Gradle reads correctly; do not rewrite it. A shell check of the key path must strip the `\r` first (`tr -d '\r'`).
- Do not copy the key to any other machine, or anywhere else on these three, unless the owner asks.

versionCode: the `weaselfin` flavor takes it from the release tag (`v1.2.6` -> `10206`), so tag first, then build from the tag. `assembleWeaselfinRelease` refuses to run if the code is not above 74, the last release numbered by tag count. Android refuses an update whose versionCode is lower than the installed one ("App not installed"); v1.2.5 first shipped that way on 2026-10-01.

Before uploading, check the new APKs against the current Latest release, and stop if any check fails:

```bash
BT=~/Android/Sdk/build-tools/36.0.0
gh release download --repo Weaseltv/Wholphin -p WeaselFin-release-arm64-v8a.apk -D /tmp/latest-tv   # current Latest
$BT/aapt2 dump badging /tmp/latest-tv/WeaselFin-release-arm64-v8a.apk | grep -o "versionCode='[0-9]*'"
$BT/aapt2 dump badging <new>.apk | grep -o "versionCode='[0-9]*'"   # must be higher than Latest's
$BT/apksigner verify --print-certs <new>.apk | grep SHA-256          # must start 132905a2
unzip -l <new-arm64-v8a>.apk | grep libffmpegJNI.so                  # native playback extensions
```

Guide: in `weaseltv-guides` (`~/work/weaseltv/weaseltv-guides`), run `tools/release.py <previous tag> <new tag>` and open the guide PR it prepares; text updates land in the same release cycle.


## Distribution (WeaselPlex Android TV)

- **In-app updates:** GitHub Releases on `Weaseltv/Wholphin` (not `theweasel.tv` direct-distribution).
- **New installs (Downloader `9216225`):** `aftv.news/9216225` → `https://theweasel.tv/fin` → GitHub `.../releases/latest/download/WeaselFin-release.apk`.
  There is **no separate VPS APK copy** to refresh. Publishing the GitHub release (correct asset names + mark as Latest) updates both in-app updates and new Downloader installs.
- After tagging on `weaselfin`: upload signed assets named exactly `WeaselFin-release.apk` / `WeaselFin-release-arm64-v8a.apk` (and other ABI splits if built). Release **title/name** must be exactly `vX.Y.Z` (no `— WeaselPlex` suffix) or the in-app updater reports no update available.
- **Release notes are required.** The release body is what users read in the app: on the update page and beside "Install update" in Settings. Write it for them: a one-sentence summary, then one bullet per change, the way v1.2.5–v1.2.7 do. Never publish a release with an empty or placeholder body.
- **What's New pop-up (since 2026-11-03).** After an update, the app shows the installed version's bullets once over Home. They are bundled in the app, in `WhatsNewNotes` in `services/WhatsNewService.kt`. Before tagging `vX.Y.Z`, add its entry: 3 to 5 short, plain-language bullets rewritten from that release's notes, in US English. A version without an entry shows no pop-up. Alpha builds show the entry for their base version, so an Alpha built since v1.2.44 shows the v1.2.44 bullets.
- Ship is not done until all of these are true:
  1. GitHub release `vX.Y.Z` exists with those asset names and is the repo **Latest** release.
  2. `curl -sI https://theweasel.tv/fin` redirects to that release's `WeaselFin-release.apk` (via `.../releases/latest/download/...`).
  3. In-app updater can see `vX.Y.Z` (plain title).
- Do not use the removed GitHub Actions Create release workflow; build and sign on a free worker that has the key (VPS, ThinkCentre or t3-ovh, each with the release key and the WholphinExtensions / ffmpeg packages wired).
- Do not tell the owner a "VPS website APK still needs refreshing" after a correct Latest GitHub publish — `/fin` already tracks Latest.

## Close builds when you finish: memory (owner, 2026-10-22)

The owner uses the ThinkCentre (15 GB RAM) while agents build on it. A finished build's idle Gradle and Kotlin daemons
kept about 6 GB for hours, and leftover `/tmp` files kept another 3 GB, starving the owner's other work. Follow these
rules on both machines, even between Alpha iterations:

- **When your build or test run finishes, close it.** Stop the daemons it left:
  `./gradlew --stop` and `pkill -u "$USER" -f KotlinCompileDaemon`. First check that no other agent is mid-build
  (`pgrep -af GradleWorkerMain`, or a Gradle `java` process using CPU in `top`), because `./gradlew --stop` also kills
  another agent's running build. If one is running, leave the daemons; the idle timeout below closes them.
- **Leave nothing running** when you report back: no Gradle daemons, emulators, dev servers, `adb logcat`, watchers or
  background shells you started.
- **`/tmp` is RAM on the ThinkCentre** (tmpfs). Put large scratch files (APK copies, bundles, test output, unpacked
  archives) under `~/work/` instead, and delete your own `/tmp` files before you finish.
- **Machine settings** in `~/.gradle/gradle.properties` (never commit that file; it holds a credential):
  `org.gradle.daemon.idletimeout=600000` (an idle Gradle daemon exits after 10 minutes instead of 3 hours) and
  `kotlin.compiler.execution.strategy=in-process` (no separate Kotlin daemon). Add them if missing.
- The Alpha exception below keeps build *files* on disk for incremental builds. It never covers running processes.

## VPS and ThinkCentre disk hygiene (added 2026-10-03)

Release and test builds leave gigabytes behind (`app/build`, Gradle outputs; 1–2 GB per TV build, about 6 GB per phone release). On 2026-10-03 the T3 VPS was down to 40 GB free from old release folders. Apply the Alpha exception first; otherwise, before you finish any task that built on either host, delete what you built:

- **Active Alpha iteration exception (2026-10-07):** retain `app/build`, root
  `build`, `wholphin-mpv-stub/build`, `.gradle` and `.kotlin` in the active Alpha
  worktree across task boundaries for incremental builds. Overwrite the current
  Alpha APK instead of keeping an archive per tweak. Remove throwaway copies and
  abandoned Alpha worktrees when the batch ends, the owner requests cleanup or
  disk pressure requires it. Never delete the host debug key or shared Gradle
  dependency cache. Check `df -h ~` after builds; report less than 30 GB free.

- **Release build folders, once the GitHub release is published and verified:** remove the worktree you built from (e.g. `git -C ~/work/weaselfin/Wholphin worktree remove --force <path>`, or delete `~/work/weaselfin/releases/tv-vX.Y.Z`). The tag keeps the source and the GitHub release keeps the APKs.
- **Everything else you built:** test builds, throwaway clones in `/tmp`, emulator test APKs. Also stop your build
  daemons (see "Close builds when you finish" above).
- Then run `df -h ~`, and say in your report if less than 30 GB is free.
