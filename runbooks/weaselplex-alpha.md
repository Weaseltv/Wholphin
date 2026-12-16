# WeaselPlex Alpha development

Make a change, build and install Alpha, then let the owner verify and request the
next tweak. Customers receive an update only when the owner
asks to publish a stable release. An Alpha build never creates a GitHub release or
tag and never changes Latest or the Downloader link.

## Combined Alpha source

Use `origin/alpha/weaselplex-tv` as the accepted Alpha baseline. It combines the
request/status/notification work through `9b4b0cff` with the episode-number-range
work in `ca008156`. The November 2 episode-range Alpha was built from the older
default branch and replaced the Shield's request-capable Alpha; neither source
changeset was lost. New work must retain both feature sets.

After fetching, merge the combined branch into a fresh task branch before building
if the shared default branch does not already contain it. The build helper checks
both accepted ancestors without requiring a clean tree or a commit for each tweak.
The APK build record includes the source branch and commit.

This combined Alpha uses versionCode 2. Legacy isolated branches produce code 1,
so Android rejects them as downgrades. Resolve that error by merging the combined
baseline and rebuilding, never by forcing a downgrade or deleting Alpha data.
Build on the thread's original machine and install on the Shield via the ThinkCentre.
This Alpha-only version change does not affect customer release numbering.

## Fast change → build → install → owner verification

Routine Alpha iterations skip optional tests, lint, formatting/pre-commit suites,
extra reviews, APK inspections/checksums and visual/device checks unless the owner
explicitly requests them. Compilation and the helper's existing Alpha-package and
native-dependency safeguards remain. Do not gate an Alpha install on a clean tree,
commit, PR, merge or CI result. Track finalized changes afterward.

Build on the machine the thread was opened on, from the branch containing
the change. Skip this step if the intended Alpha APK is already built.

```bash
./scripts/build-alpha.sh
```

The helper builds only arm64-v8a, skips release code/resource shrinking, and keeps
Gradle's incremental outputs across tasks for subsequent builds. The first build on a fresh
worktree is slower. It prints the path to `WeaselPlex-alpha-arm64-v8a.apk` and a
build record with the commit, build time and any uncommitted changes.

For another device architecture, use `--abi armeabi-v7a` or `--abi x86_64`.

Android Studio can also build the `weaselfinAlpha` variant. The equivalent direct
Gradle command is:

```bash
./gradlew :app:assembleWeaselfinAlpha -PWeaselPlexTargetAbi=arm64-v8a
```

## Shield install

Use ADB on the ThinkCentre (`justin-ThinkCentre-M73`) over the home network.
Keep network debugging enabled on the Shield. The owner approves ADB
authorization if prompted. Do not connect to the Shield over Tailscale.

Run from the worktree containing the finished APK. The remote branch of this
command transfers only the APK and removes the temporary copy on exit.

```bash
apk=app/build/outputs/apk/weaselfin/alpha/WeaselPlex-alpha-arm64-v8a.apk
if [ "$(hostname)" = justin-ThinkCentre-M73 ]; then
    export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
    adb connect 192.168.0.24:5555 &&
        adb -s 192.168.0.24:5555 install -r "$apk"
else
    ssh thinkcentre '
        set -eu
        test "$(hostname)" = justin-ThinkCentre-M73
        export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
        transfer=$(mktemp -d "$HOME/work/weaselplex-alpha.XXXXXXXX")
        apk="$transfer/WeaselPlex-alpha-arm64-v8a.apk"
        cleanup_alpha_transfer() {
            rm -f -- "$apk"
            rmdir -- "$transfer"
        }
        trap cleanup_alpha_transfer EXIT
        cat > "$apk"
        adb connect 192.168.0.24:5555
        adb -s 192.168.0.24:5555 install -r "$apk"
    ' < "$apk"
fi
```

When ADB returns **Success**, report the change and installation and hand the
iteration back to the owner. Do not open the app, send remote input, inspect the
launcher, take screenshots, query installed package metadata or test playback/
D-pad behavior. Device diagnostics are only for actual connection/install errors.
If the connection fails, stop and report it. The owner resumes paused installs.

## Optimized performance trials

For requested performance measurements, `./scripts/build-alpha.sh --optimized`
builds an arm64 Alpha using R8 optimization with Android debugging disabled.
This takes longer than the default Alpha build. It retains the Alpha package,
version code, debug signing key and preference namespace. It leaves class names
intact for diagnostics and keeps resource shrinking off. Select the distinct
`WeaselPlex-alpha-optimized-arm64-v8a.apk` explicitly. Keep the adjacent
`.mapping.txt` and `.build.txt` locally. Transfer just the APK for installation.
Guide capture uses the ordinary Alpha configuration.

Use the normal in-place ThinkCentre install process. Compare the same compilation
mode for before-and-after feature measurements. To diagnose a requested run,
the Alpha accepts the Boolean launch extra `weaselplex.measure`. It enables
anonymous stage and network timing until the activity stops. A new intent in an
existing activity starts an `activity_return` trace. A created activity starts
`activity_create`, even when a worker or an earlier activity kept the process alive.
The `launch` entry reports compilation mode and process start on the same elapsed
clock as the events. Use `t_ms - process_start_ms` for a process-to-focus interval
only on a confirmed Android `COLD` start. Keep warm and hot launches separate.
The first pre-draw, chosen screen and focused Home card or profile control have
separate `alpha_` markers.

## Paced Shield cold starts

For owner-requested performance tests on the household Shield, use ADB through the
ThinkCentre as described under [Shield install](#shield-install). Keep the same
installed Alpha, profile, saved Home and app data throughout. Leave routine installs
unopened. If another app is in use, leave it alone.

1. Verify that automatic restoration works, the first Home refresh has completed
   and no setup or update prompt is pending. Record the build and planned sample count.
2. Stop only `tv.theweasel.weaselplex.alpha`, confirm its process exited and launch
   its normal main activity with `am start -W` and `--ez weaselplex.measure true`.
   Record the launch time immediately before the command on the Shield.
3. Count a saved Home cold start only if Android reports `COLD`, the profile passes
   live verification, the snapshot is used and a real Home title receives focus.
   Record Android's first frame, time to title focus from launch and from process
   start, and the time to the first poster. Keep other launch states separate.
4. Space launch commands **at least two minutes apart**. Wait for Home to refresh
   and for a configured Requests session to finish syncing. Respect any longer
   retry delay. Monitor for errors throughout the interval.
5. Stop on the first HTTP 429, authentication failure, connection error or lost
   monitoring. Keep failed samples out of comparisons. Never switch builds or clear
   data to retry. Report the interruption and wait for the owner before resuming.

The spacing is a testing precaution. It does not guarantee a service will accept
a request. A rapid benchmark in December 2026 triggered sign-in throttling and
temporarily interrupted access for the entire household. Both the server's handling
of throttling and the app's retry behavior have since changed.

## Isolated cold-start benchmarks

Use this procedure only for explicitly requested performance testing. Repeated stops and
starts against live services used to sign the TV into Requests on each launch. On December
13 those attempts triggered a temporary household-wide HTTPS block.

Run on a dedicated **local Android TV emulator** with synthetic data. Keep the emulator
isolated from production. Use its serial and matching ABI below. The benchmark build has
its own package, disabled backups and updates, and fixed loopback media and Requests URLs.
The Alpha installer never selects it. No household account or real credentials are needed.

```bash
python3 scripts/benchmark-startup.py --self-check
serial=emulator-5554
abi=x86_64
./gradlew :app:assembleWeaselfinBenchmark -PWeaselPlexLocalBenchmark=true -PWeaselPlexTargetAbi="$abi"
apk=(app/build/outputs/apk/weaselfin/benchmark/Wholphin-weaselfin-benchmark-*-"$abi".apk)
test "${#apk[@]}" -eq 1 && test -f "${apk[0]}" &&
    adb -s "$serial" install -r "${apk[0]}" &&
    python3 scripts/benchmark-startup.py --emulator "$serial" --runs 5
```

The default route measures Android's first frame and confirms the signed-out fixture tile
is visible. For signed-in Home, navigation, saved and changed lists, profile switches,
slow responses and alternating comparisons, follow the [navigation benchmark guide](weaselplex-benchmark.md).
The runner clears only the isolated benchmark package on the dedicated emulator before each
trial. It stops the batch on the first error. Never substitute a household Shield, an
Alpha, a customer build or a live server.

## Approved Home layout defaults

The owner-approved settings were read from Alpha on 2026-10-07. The sanitized
snapshot of all eight rows is `runbooks/home-layout-defaults-2026-10-07.json`;
no user IDs, library IDs, queries or login data are included.

| Setting | Approved default |
| --- | --- |
| Card height / between cards | 172 dp / 14 dp |
| Start / end padding | 4 dp / 16 dp |
| Base / extra vertical padding | 4 dp / 12 dp |
| Divider-to-padding / after-row gap | 12 dp / 8 dp |
| Title-to-divider gap | 3 dp |
| Row title size / letter spacing | 30 sp / 1.8 sp (0.06 em) |
| Row count size / opacity / right padding | 14 sp / 100% / 15 dp |
| Divider thickness / glow spread / strength | 5 dp / 10 dp / 70% |
| Card shape / captions | Portrait 2:3 / off |
| Image fit | Streaming: Fit; other rows: Fill |

Streaming's saved episode shape remains 16:9; other episode shapes are 2:3.
Image-source selections remain separate from layout defaults.

New WeaselPlex installs and newly created rows use these defaults. Existing local
or imported layouts receive the approved layout once. Revision 2 changes only
between-card spacing to 16 dp for rows already on revision 1, preserving all other
layout and card appearance tuning. The original capture above records the prior
20 dp spacing. Row names, queries, order and image-source options are preserved.
The 16 dp spacing is also saved once to each signed-in member's Alpha and customer
server-backed Home preferences on their next load; failed writes retry later.
Other display preferences are retained. Later user changes are saved with
the current revision and remain overrides;
the approved values are never reapplied at every startup. This code will reach
customer installs when the owner explicitly publishes a stable release.

## Streaming Services provider focus colors

Streaming Services focus borders/glow use the owner's provider palette, keeping
the existing border thickness, glow tuning and row divider color. Revision 3
sets only this row's focus border opacity to 100% once for existing settings;
new Streaming rows use the same default. Other rows are unchanged and later
explicit user adjustments remain overrides:


| Provider | Hex |
| --- | --- |
| Netflix | #E50914 |
| Disney+ | #113CCF |
| Hulu | #1CE783 |
| Max (HBO) | #002BE7 |
| Prime Video | #00A8E1 |
| Paramount+ | #0064FF |
| Peacock | #FDB927 |
| Apple TV | #A2AAAD |
| AMC+ | #00EEE6 |
| MGM+ | #EFBE73 |
| STARZ | #F5E000 |
| BritBox | #66D3EB |
| Crunchyroll | #FF5E00 |
| Hallmark+ | #613790 |
| Angel | #E8B923 |

Border-only contrast overrides use Apple TV's #A2AAAD for Paramount+ and
Hallmark, and #000000 for BritBox and Crunchyroll. Their glow retains the provider
color listed above; other provider borders and glow remain matched.

## The Weasel’s Picks focus colors

Picks Home posters use their theme color for both focused border and glow,
retaining saved border opacity/thickness and glow spread/strength. Unknown card
names retain the row accent.

| Pick | Hex |
| --- | --- |
| Blockbuster Friday | #2567F6 |
| Clear Your Evening | #FFA91E |
| Cozy Season | #40C7FF |
| Critics Circle | #F4AA3D |
| Crowd Pleasers | #FF1438 |
| Date Night | #FF40A2 |
| Hot Right Now | #FE3B04 |
| Just Dropped | #FFDF0F |
| Lights Off | #FC1132 |
| Originals Only | #F6C93E |
| Passport Night | #0CD8CA |
| Quick Fix | #35FCAD |
| Ripped From The Headlines | #FF080B |
| Spin The Wheel | #AA32FF |
| Spooky Season | #FF6F00 |
| The Big Score | #40D4FF |
| VHS Vault | #FF0AD5 |
| Y2K Rewind | #406AFF |

## Home descriptions and Settings styling

Home descriptions use 92% of the available header width instead of the previous
400 dp cap. Their existing height and line limits remain. Row titles align
with the first poster's normal left edge using the row's start padding,
independently of focus enlargement or border width. Title position stays
stable while navigating; full-width dividers and right-side counts stay in place.
Settings uses a 5 dp horizontal divider with the Home rule's 10 dp / 70% glow,
and a 5 dp vertical edge without glow. Section titles are 22 sp bold with extra
space before controls. Controls have 32 dp panel edge padding. Preference sliders
keep white text on a black background when focused, with a white outlined track,
white fill and black unfilled section. Toggle colors follow the section accent
(Ice White in Settings). The Customize home page, Customize Navigation Drawer
Items and More user profile settings entries omit their explanatory subtitles.

## Live layout and card appearance tuner (Alpha only)

Open **Settings → Customize home page → Live layout tuner (Alpha)**. Layout
controls are restored alongside the card appearance controls.
Select a Home row and choose whether edits apply to that row or all rows.
Up/down selects a control; left/right adjusts the displayed value live.

Layout controls include card height and spacing, vertical padding, row side/end
padding, row and divider gaps, title text size and letter spacing (0.1 sp steps),
row-count text size/opacity/right padding, and divider thickness/glow. Edits can
apply to the selected Home row or all Home rows; these do not replace packaged
app-wide defaults or change Library grids.

Focus controls include border thickness (0–8 dp), border opacity, glow spread
(0–48 dp), glow strength, focus scale (100–120%), card corner radius (0–32 dp),
and border/glow color (row accent, Volt, Orange, White, Cyan or Pink).

Poster season/episode/collection-count badge controls include text size (8–40 sp),
text and background opacity, horizontal/vertical inset (0–64 dp), horizontal/vertical
inner padding (0–32 dp) and corner rounding (0–50%). Opacity uses 0–100%.
Unset badge values use the approved defaults: 11 sp text, 8 dp edge insets
and 4 dp inner padding. Badge controls apply to all Home rows and supply the
app-wide poster-overlay appearance through the normal saved Home settings.
These controls change presentation, not the count or episode label itself.

Use **Hide controls / inspect Home** to focus cards and see their border/glow;
**Back** brings the overlay back. **Save & close** (or Back from the controls)
saves normal local per-user Home settings. **Discard this tuning session**
restores values from when the tool opened. The tuner entry is hidden from
customer builds. Normal Home row customization remains available.

## Neon palette v4 and sidebar order

Owner palette and order, 2026-10-07:

| Sidebar item | Color | Hex |
| --- | --- | --- |
| User | Volt | #C6FF00 |
| Search | Electric Blue | #0088FF |
| Home | Neon Green | #3DFF6E |
| Watchlist | Cyan | #00E5FF |
| Requests | Teal | #00C2A0 |
| Collections | Bright Yellow | #FFE600 |
| Movies | Amber | #FFB000 |
| TV Shows | Crimson | #FF2A3D |
| Sports | Fuchsia | #FF1A8C |
| Stand Up Comedy | Violet | #7B4DFF |
| Settings | Ice White | #E8F4FF |

Sidebar items use this order rather than server library order. Existing users'
order is restored once, retaining pinned/hidden choices; later manual ordering
is preserved. Additional libraries remain accessible after the named sections.
On the next signed-in load, a separate one-time migration also saves Collections,
Movies, TV Shows, Sports and Stand Up Comedy in that order to the member's
Jellyfin `OrderedViews`. It fetches fresh configuration, preserves unrelated
preferences and remaining view IDs, and retries failed writes on a later load.

Poster watch-progress lines keep their existing 3 dp thickness and use the same
renderer as the Home divider. The Home divider's 10 dp / 70% gradient includes
its 5 dp solid line, leaving a visible 5 dp fade peaking at 35% alpha. Progress
uses an 8 dp / 56% gradient including its 3 dp line to match that visible fade. Their color follows the
media type (Amber for movies, Crimson for episodes), independently of the current
section. The curated Home row is now named **The Weasel’s Picks**. HBO Max
uses the normal focus border without a permanent unfocused outline. Continue
Watching keeps its Neon Green divider while focused posters use the item’s library
accent: Amber for Movies, Crimson for TV Shows, Fuchsia for Sports and Violet
for Stand Up Comedy. Resolve actual library ancestry for resumed items, caching
it by user and parent/series; use media-type colors if lookup fails. Other rows retain their row
accent for focus borders and glow.

Section accents follow the navigation stack into details, grids, dialogs,
settings and playback, including full-screen destinations. Home rows use their
source library's mapped color. Explicit poster border color overrides still work.
Both TV and Material theme accents inherit the current section.

## Sidebar focus border

Sidebar buttons match the owner's poster border tuning captured on 2026-10-07:
2 dp border at 80% opacity, 15 dp glow spread at 70% strength, square corners,
and each button's section accent. Rail glow room includes half the border width
so all four edges fit. This applies to profile, built-in and library buttons.
Poster focus enlargement and poster badge settings remain Home-card controls.

## Alpha installation and build host

- Launcher name: **WeaselPlex Alpha**.
- Launcher icon and TV banner include an **ALPHA** badge so the two installed
  apps are easy to distinguish. These resources are scoped to the Alpha build.
- Package: `tv.theweasel.weaselplex.alpha`, alongside customer
  `tv.theweasel.weaselplex`.
- Same WeaselPlex branding, server defaults, Seerr features and native playback
  libraries as the customer flavor. Alpha requires ffmpeg, AV1 and MPV libraries;
  a stub-only test build is refused.
- Customer update prompts and update installation controls are disabled in Alpha.
  Install subsequent Alpha APKs manually or with ADB.
- Alpha has its own local login/settings. Sign in once. Reinstalling Alpha keeps
  those settings; server-side watch history still belongs to your account.
- Version names end in `-alpha`. The combined Alpha uses versionCode 2. Both
  ordinary and optimized test builds preserve this identity. Use the APK and
  its build record to identify the installed candidate.
- All three workers use the same non-production debug key. For a signature
  mismatch, stop and report the error. Keep the app and its data in place.
  For a downgrade error, include the combined Alpha baseline and rebuild.
- Configure the Android SDK and the usual JDK/Gradle dependencies on the host.
  Native extensions come from the existing host-only
  `WholphinExtensionsUsername` / `WholphinExtensionsPassword` settings in
  `~/.gradle/gradle.properties`, or all three local AARs in `app/libs`.
  Keep keys and credentials out of the repo.

## Projectivy launcher artwork (owner reference)

An installed APK's icon/banner and Projectivy's displayed tile can differ. On the
owner's Shield, installing the badged Alpha APK and restarting Projectivy still
left an unbadged Alpha tile. Assigning the Alpha banner directly fixed it:

1. Long-press **WeaselPlex Alpha** and confirm that exact name in the menu.
2. Choose **Change icon** → **From picture** and select the Alpha master from
   `art/alpha-launcher/tv-banner.png`, copied to the Shield. The current copy is
   `/sdcard/Pictures/WeaselPlexAlpha/WeaselPlex-Alpha-banner.png`.
3. Return to the launcher and verify the visible **ALPHA** badge beside the
   customer app. Keep that picture on the Shield for the launcher to use.

Preserve the owner's launcher layout and other tiles. Do not clear launcher data
to refresh an icon. These steps are for the owner; agents only troubleshoot the
launcher when explicitly asked. Successful installation does not establish what
Projectivy displays; leave that verification to the owner.

## Accumulate changes, then ship once

1. Start development from `weaselfin`. Use a feature branch for one change, or a
   shared `weaselfin-alpha` branch for a batch of changes. Merge completed feature
   branches into that batch branch so every Alpha build contains the whole batch.
2. Make fixes, build Alpha and install directly on the Shield. The owner tests and
   requests further tweaks; repeat for as many days as useful. Commit finalized
   work and track release notes without delaying the owner's installed build.
3. Before shipping, commit the finalized changes. If the owner requests another
   Alpha verification build, install it for the owner to test. If the batch includes
   unfinished work, finish or revert it first; promotion includes everything merged.
4. When the owner explicitly asks to ship, merge the finalized batch into
   **`weaselfin`**, tag that merge commit `vX.Y.Z`, then build the signed
   `assembleWeaselfinRelease` APK from the tag on the established signing host.
   This rebuild uses the same finalized source with the customer package,
   production key, tag-derived versionCode and release optimization. Do not
   upload or rename the Alpha APK as a customer release.
5. Follow every release check in `AGENTS.md`: versionCode above current Latest,
   signing certificate starting `132905a2`, ffmpeg bundled, exact `WeaselFin`
   asset names, plain `vX.Y.Z` title, useful release notes for the whole batch,
   Latest marked correctly, Downloader redirect and in-app updater verified.
   Release optimization differs from Alpha; playback/performance bugs may need a
   final signed-build check before publishing. No pre-merge device check is required.
6. Bring the development branch up to date with `weaselfin` for the next batch,
   update the existing WeaselPlex Product in Notion, and clean release/abandoned
   outputs while retaining the active Alpha worktree's incremental state.

Keep the active Alpha worktree's `app/build`, root `build`,
`wholphin-mpv-stub/build`, `.gradle` and `.kotlin` across tasks. Do not run `clean`
or delete caches after each install. Overwrite the current APK instead of archiving
every iteration. Remove throwaway APK copies and abandoned worktrees when the
batch ends, the owner requests cleanup or disk pressure requires it. Preserve the
host debug key and shared Gradle dependency cache. Check `df -h ~` after builds
and report less than 30 GB free. This is the Alpha exception to generic disk
cleanup in `AGENTS.md`; stable release cleanup/checks retain their requirements.

### Streaming provider Home headers

Streaming Services cards show “Streaming on [provider] right now.” rather than the server collection overview. Each provider has a bundled transparent wordmark on the right of the Home header, while the title and item count remain on the left. Home clears collection photo backdrops for these cards. Artwork sources are recorded in `provider-wordmark-sources.md`.

### Collections page styling and ordering

The Collections library header aligns its title and LIBRARY eyebrow with the first poster. It adds 27dp top padding, a 20dp divider-to-toolbar gap, and another 16dp below the toolbar before the grid's existing padding. The title rule reads the Picks Home divider thickness/glow values, in Collections yellow.

Collection grid cards share the current user's Picks Home focus/count settings. Picks and the 29 additional collections use their supplied palettes; Streaming Services use the same provider styles and contrasting border overrides as Home. Every Collections focus border is fully opaque. Sports collection borders and glows use Boxing #F29E19, UFC Fight Night #3B8BF2, UFC on ABC #1FF2D4, UFC on ESPN #F22519 and UFC PPV #FECD30. Titles beneath all Collections grid posters are hidden; other library poster titles retain their existing settings. Layout defaults revision 4 updates existing Picks Home border opacity to 100%, preserving other settings and later user tuning.

The COLLECTION type label is removed from the Collections grid; title counts remain. The Alpha tuner retains focus-border and count controls and removes the obsolete COLLECTION label controls.

Name ordering loads the complete member-scoped collection list and follows the explicit owner-supplied sequence in `CollectionDisplayOrder`: all 47 named themed collections (including The Big Score under T), then Boxing/UFC A–Z, then the 15 providers in Home order. Matching ignores punctuation/case and recognizes provider naming aliases. A one-time per-user library migration selects Name ascending for existing saved sorts. Collections queries retain BOX_SET when the UI type filter is unset; otherwise filter application clears the type and bypasses the ordered-list loader. Unrecognized collections follow those groups. Alphabet jumps use the displayed list rather than server SortName counts. Explicit alternative sorts and filters remain available.

BritBox's provider SVG uses an expanded, normalized view box so the i dot and letter bottoms are fully included.

### Media-card parity (2026-10-07)

- Watchlist resolves actual library membership for per-item Movie, TV Show, Sports and Stand Up Comedy focus colors. Library pages share their saved Recently Added Home row focus treatment.
- Numeric poster badges use the saved Home count appearance app-wide; poster badge controls update all rows.
- Pure Movies/TV Shows library grids hide type badges; mixed-media grids retain them. The filter toolbar has the same 16 dp lower inset as Collections.
- Home layout revision 5 updates saved local and server-default row spacing to 14 dp; WeaselPlex poster grids also use 14 dp.

- Poster captions share a 14 sp title with up to two lines and ellipsis; short titles use one line without reserving an empty second line. Subtitles also ellipsize, and missing subtitles do not reserve a blank line. Series year labels use the production year, falling back to the premiere-date year when available; when both are missing, no year is invented. The text stays bounded instead of using a marquee. MOVIE/SHOW badge font size and padding follow global poster-count appearance.

- Sidebar palette order revision 5 places Stand Up Comedy before Sports for new installs and migrates existing local pins/server library order once. Recommended rows inherit the live library Home card appearance instead of overriding it with default row options.

- Home layout revision 6 packages the approved focus/count appearance for all WeaselPlex rows: 2 dp border, 80% opacity (100% for providers/Picks), 15 dp glow at 70%, 109% focused scale, and 11 sp counts with 75% backgrounds, 5 dp insets, 2 dp inner padding and 20% corners. Existing untouched legacy appearance fields migrate once locally and in server display preferences; non-default user tuning and later overrides are retained. This batch remains Alpha until the owner explicitly requests stable publication.

### Next Alpha batch after v1.2.27 (2026-10-08)

Poster focus border opacity is now 100% app-wide. Approved Home layout revision 7 applies this once to every existing local/server Home row and packages it for new installs. This is the new default for existing and new users when the next stable release is published from Alpha; later personal adjustments remain overrides. Border thickness, glow strength/colors and count appearance remain unchanged.

Library tabs now use outlined buttons with the normal section focus styling. Watchlist type buttons and library filter toolbars align with poster cards; toolbar buttons use the same 16 dp spacing as the type buttons. Episode poster counter badges use compact season/episode labels such as S1E4, with episode-only fallback when season metadata is absent. Series/season title counts remain counts.

Search displays Movies, TV Shows, Episodes and People switches horizontally below the search bar. Their defaults are enabled; Collections and Requests remain under View options → Include types and default to disabled. Explicit saved search choices remain overrides. The Include types dialog has a larger heading, the standard section divider thickness/glow and internal clearance around focused rows.

The prior grid-glow fix reserves 32 dp internal top padding. This batch is Alpha only until the owner explicitly requests another stable release.

### Alpha background-color crash fix (2026-10-08)

Owner-requested direct Shield ADB diagnostics captured a main-thread crash at 00:37:52 while entering TV Shows Recommended: `IllegalArgumentException: Invalid ID, must be in the range [0..16)`, through Android `ColorSpace.get` / `Paint.setColor` and Compose `BackgroundNode.drawRect`. Background states in focusable loading/empty rows passed `Color.Unspecified`, whose packed color-space ID is 16, to the drawable background and color animation. Replace that sentinel with explicit `Color.Transparent`. Apply the same correction to overview/value text, metadata rows, rating backgrounds and the non-neon slider background, while retaining unspecified text/icon tint semantics. No settings migration or visual styling changes are required.

Build and install the arm64 Alpha in place; the owner checks the navigation that previously crashed. Do not submit the crash report or navigate the Shield remotely.

### Movies dual-color palette (2026-10-08)

Movies now use Molten `#FF5200` for borders, icons, labels, controls and solid section/progress lines, with Safety Orange `#FF7900` for glow. Shared Neon glow helpers resolve the glow color separately from the solid accent, covering card focus, outline/primary buttons, list/sidebar focus, sidebar tally and icon halos, section rules, badges and playback seek/progress glow. Existing thickness, opacity, spread and focus scale remain.

The palette follows Movies library chrome, Recommended/Library/Collections/Genres/Studios, Home movie rows and mixed-row movie cards, Watchlist posters and Movies filters, Search and Discover movie posters, movie details and inherited dialogs/playback. Mixed pages resolve movie cards/details to Movies rather than inheriting utility-page colors. Stand Up Comedy/Sports library identities and provider/curated collection palettes retain their own colors. These shared code defaults apply to existing and new users without a settings migration; customer publication remains a separate explicit release request.

### Section border/glow palettes (2026-10-08)

The following owner-approved pairs supersede the prior section accent colors throughout WeaselPlex. Borders, section accents, solid rules, labels/icons and control fills use the border color; focus glow, title-rule glow, sidebar halos/tallies and playback progress glow use the separate glow color. Shared helpers retain existing geometry, opacity, strength and scale.

| Section | Border / solid accent | Glow |
| --- | --- | --- |
| Search | Midnight Volt `#0A2CFF` | Glacier Glow `#00A3FF` |
| Watchlist | Deep Cyan `#00B8D9` | Electric Cyan `#00E1FF` |
| Requests | True Teal `#009A93` | Neon Teal `#00F2D6` |
| Home | Forest Neon `#0B8A42` | Matrix Green `#00E04B` |
| Collections | Taxi Neon `#FFD300` | Lemon Glow `#FFFF33` |
| Movies | Molten `#FF5200` | Safety Orange `#FF7900` |
| TV Shows | Laser Crimson `#E8112D` | Electric Red `#FF1A1A` |
| Stand Up Comedy | Royal Neon `#5A00FF` | Grape Glow `#9B30FF` |
| Sports | Electric Rose `#FF0099` | Blush Volt `#FF85D0` |

`NeonSectionPalette` is the single shared mapping for those section pairs. Navigation and library/type resolution apply it across Home, Watchlist, Search/Discover, library tabs, nested details and controls. Movie and show cards in mixed pages use their media palettes; known Stand Up Comedy and Sports libraries keep their own identities. Provider, curated and sports-collection poster palettes retain their earlier exact values. Generic Live TV/status/error tokens stay separate from the section palette. These packaged values apply to existing and new users on the next owner-authorized stable release; this build remains Alpha.

Requests now uses True Teal `#009A93` for its sidebar and page accents, with Neon Teal `#00F2D6` for shared focus, halo and divider glows. Nested Requests controls inherit this pair; movie/show posters retain their media-type palettes. Existing appearance settings remain in place.

### Sidebar active labels and content padding (2026-10-08)

Remove the selected-page stripe from the sidebar. When focus moves to another menu item, the active page's label keeps its section border color without text glow. Its selected icon glow remains. Expanded sidebar icons, labels and supporting text gain 8 dp left inset within the existing focus border; border geometry and collapsed icon alignment stay fixed. Applies to all sidebar entries, including the profile button's shared padding.

### Search filter alignment (2026-10-08)

The inline Movies, TV Shows, Episodes and People row balances the page's unequal rail/right gutters with an extra 16 dp on the right, giving equal 40 dp clearance from the collapsed sidebar and right screen edge. Each label/switch pair is centered within its equal-width button. Top row padding drops from 20 dp to 4 dp, reducing the search-bar-to-filter gap from 32 dp to 16 dp; lower focus-glow clearance and 16 dp between buttons remain.

### TV Shows tab alignment and Recommended row clearance (2026-10-08)

TV Shows tab buttons start at 8 dp, aligned with the sidebar mascot, instead of 36 dp. Remove the 16 dp outer top inset and reduce the tab row's internal top inset from 20 dp to 8 dp, retaining the lower focus-glow room. TV Recommended header top padding drops from 27 dp to 4 dp because the tabs already supply the screen-top clearance. Together these reclaim 51 dp for the first poster row and its focused border/glow; the header's 172 dp content height, card dimensions and appearance tuning remain.

The same 8 dp tab-button top alignment now applies to Movies, Stand Up Comedy and Sports through their shared movie-library page. These buttons move up 28 dp, with lower tab glow padding retained.

Movies, Stand Up Comedy and Sports also use the compact Recommended header, via the shared `HeaderUtils.recommendedModifier()`. Its 4 dp top inset reclaims another 23 dp beneath the tabs so the first row's posters and focus effects have the same room as TV Shows. TV Shows uses the same helper to keep these four pages in parity. Home retains its original header spacing; card size and appearance settings remain.

### Global row-title alignment (2026-10-08)

Row headings align with the first un-enlarged card edge throughout WeaselPlex. Shared ItemRow resolves title start padding from its actual card content padding, covering Home, Recommended, details and Search rows. Remove Home's focus-scale/border offset calculation. Standalone Discover and chapter rows use their card gutters; Search grid headings use the grid's zero horizontal inset. People rows already share the same 8 dp heading/card inset. Title position does not move when focus changes; card positions, full-width dividers and row counts remain.

### Media-library button-row spacing (2026-10-08)

Movies, TV Shows, Stand Up Comedy and Sports retain the 8 dp tab-button top alignment with the sidebar mascot. Reduce the tab-to-toolbar gap from 36 dp to 16 dp, matching Watchlist's type-button-to-toolbar spacing. Keep the shared 48 dp toolbar-to-first-card clearance (16 dp toolbar bottom padding plus 32 dp inside the grid), matching Watchlist and retaining room for enlarged poster borders and glow. Tab focus glow uses the remaining 16 dp internal lower inset; other tabbed pages retain their prior spacing.


### Watchlist heading and global badge alignment (2026-10-08)

Watchlist uses the Collections page-title component above its type buttons and toolbar, with a WATCHLIST title and full-width section-colored divider. Counts and MOVIE/SHOW labels share a vertically centered overlay row, including when a favorite heart is present. Both sides use the global count edge inset, and version-count badges also follow count appearance. Approved Home layout revision 8 sets 8 dp top/side insets and 4 dp inner padding on all four sides for existing local/server rows and new users once; later user adjustments remain available. Episode/series counts and media-type badge sizing use the same global appearance throughout the app. This change remains Alpha until a stable release is explicitly authorized.

### Watchlist hearts at bottom right (2026-10-08)

Favorite/watchlist hearts sit at the bottom right of shared poster and banner cards throughout the app. Right and bottom clearance use the same global badge horizontal/vertical insets as MOVIE/SHOW overlays (8 dp by default), keeping each card path's existing heart size and color. Media-type and count badges stay in their aligned top row. This shared placement is standard for existing and new users when the next stable release is promoted from Alpha; no settings migration is needed for placement.


### Orbitron / Exo 2 typography and bold-line sidebar icons (2026-10-08)

Replace Barlow with bundled official Google Fonts static Orbitron ExtraBold 800 for display/page/section headers, with approximately 0.08 em tracking, and Exo 2 400/500/600/700 for all other app text. Both TV Material and standard Material typography use these families throughout WeaselPlex, including other color themes, cards, forms, dialogs, settings and playback UI. Sidebar labels use Medium 500; profile name uses Semibold 600 and its subtitle Regular 400. Compact clocks/numerals use Exo 2. Layout revision 9 updates existing local/server Home heading tracking once at each saved heading size and supplies 2.4 sp tracking for new 30 sp headings. Header line height accommodates Orbitron rather than the old condensed metrics. Preserve font resource-shrinker keep rules for release builds and bundle each family's OFL attribution in About libraries; retire Barlow assets.

Create a coordinated 24 dp rounded bold-outline vector set for Search, Home, Watchlist, Requests, Collections, Movies, TV Shows, Stand Up Comedy (microphone), Sports (trophy), and Settings. Collections/movie/TV library fallbacks also resolve the new vectors. Sidebar icon ink uses each section's supplied glow color even when inactive; selected icon halos retain existing glow behavior. Settings uses Frost White #EAF2FF. Keep existing section border/glow palettes and sidebar order. This is Alpha only; existing and new users receive the packaged fonts/icons with the next owner-authorized stable release. Owner performs visual verification.

## Audiowide display headings and split Home rows (2026-10-09)

Audiowide Regular 400 replaces Orbitron for shared display typography throughout
WeaselPlex. Display tracking is 0.06 em; existing heading sizes stay the same.
Exo 2 remains the body/sidebar font. Both fonts ship offline with OFL attribution.
Approved layout revision 10 changes saved Home title tracking to 0.06 em once;
subsequent live tuning remains available in Alpha.

Home (including its Settings and tuner previews) splits semantic row headings:
combined playback uses NEXT UP & above CONTINUE WATCHING, Streaming Services and
The Weasel’s Picks use COLLECTIONS, and Recently Added/Released rows show that
label above the source library name. Custom/unresolved rows retain their title.
Recommended and collection-detail rows keep their existing heading structure.
Kickers use Exo 2 SemiBold 600 at half the title size, all caps, 0.18 em tracking,
and the row glow color. Main titles are white Audiowide; row counts are Exo 2
SemiBold in #787E8C. Divider thickness/glow and card layout values are preserved.
The existing measured title-height scroll clearance includes the kicker.

Sidebar labels stay Exo 2 Medium 500 at normal tracking with #E1E4EC inactive
text; the active-page section color and focused appearance remain. Profile name
uses #F0F2F8 and the server subtitle #828A9B. Sidebar icons remain unchanged.

Recently Added Home rows use **NEW IN** directly, including Movies, TV Shows,
Stand Up Comedy and Sports, without depending on their palette classification.
Recently Released kickers remain unchanged.

Green section-title rules use Home’s Matrix Green #00E04B, matching the green
kicker text. The shared section-rule helper retains configured thickness, glow
and opacity and leaves the other section palettes unchanged.

## Watchlist / Movies palette swap (2026-10-09)

Watchlist now uses Molten #FF5200 borders/solid accents and Safety Orange #FF7900
glow. Movies now uses Deep Cyan #00B8D9 borders/solid accents and Electric Cyan
#00E1FF glow. This supersedes their earlier palette assignments above.
Shared rail, page, library/type, media card, button, badge, divider and playback
helpers consume the swapped section palettes. Direct movie references to the
literal Orange token now resolve Movies instead; the theme's movie tertiary and
preview follow Movies too. Watchlist movie cards and its Movies filter follow
Movies cyan, while native Watchlist chrome is orange. Other media/provider/pick
palettes and configured appearance dimensions remain. These packaged colors
apply to existing/new users without a preference reset; routine delivery is Alpha.

## Locked global presentation and Picks Home order (2026-10-09)

Owner accepted the latest live tuning from all eight Alpha Home rows. Sanitized
full capture: `runbooks/home-layout-defaults-2026-10-09.json`. Revision 11 applies
the approved presentation once to existing local/imported/server Home settings;
new rows and shared renderers use the same compiled defaults. Publication to
customer builds still requires an explicit stable release request.

| Setting | New approved global default |
| --- | --- |
| Portrait card height / between cards | 170 dp / 10 dp |
| Base / extra vertical padding | 4 dp / 4 dp |
| Start / end padding | 4 dp / 16 dp |
| Divider-to-card / after-row gap | 12 dp / 8 dp |
| Title size / tracking / divider gap | 35 sp / 1.8 sp / 1 dp |
| Row count size / opacity / right padding | 14 sp / 100% / 15 dp |
| Divider thickness / glow / strength | 3 dp / 10 dp / 80% |
| Poster focus border / opacity | 1 dp / 100% (revision 12) |
| Focus glow / strength / scale | 10 dp / 85% / 108% |
| Badge text / background / inset / inner padding | 11 sp / 75% / 8 dp / 4 dp |

Shared section/title/rule, poster/collection/badge defaults, responsive grid gaps,
Recommended rows, detail/Search/cast/chapter rows, and button/list/sidebar focus
recipes consume these values beyond Home. Responsive grids and specialist card
aspect ratios remain responsive; semantic image/fit/title settings are preserved
by the saved-settings migration. Alpha's tuner remains available for later local
experiments; revision 11 is applied once rather than every startup.

The Weasel’s Picks is now the last Home row, beneath Sports in the current layout.
The Home resolver relocates the existing row without duplicating it or replacing
its settings. Streaming stays near Continue Watching. Sidebar ordering is untouched.

## Home next-row heading clearance (2026-10-09)

Home now caps its detail-header space using the available viewport height, the
measured focused row and the next nonempty row's complete heading (kicker, title
and rule), with additional bottom clearance. This fixes partially cut-off next
headings after the approved title/card sizing changes across Continue Watching,
Streaming Services, Movies, TV Shows, Stand Up Comedy and Sports. The same layout
calculation is used in the Home previews. It preserves saved tuning and ordering;
Recommended pages retain their own header layout. Delivery is arm64 Alpha via
direct VPS ADB; visual verification belongs to the owner.

## Sharp streaming-provider posters (2026-10-09)

Recognized provider collection cards use the shared native
`StreamingProviderPoster` renderer on Home, Collections and other card surfaces.
It replaces server posters with centered bundled logos over brand-color gradient
backgrounds drawn at the current card resolution. SVG logos decode at twice the
displayed size to retain detail during focus scaling; AMC+ retains its high
resolution transparent logo source. All 15 current providers are covered,
including existing naming aliases. Focus borders/glow and saved presentation
settings are untouched. Source/attribution notes remain in
`runbooks/provider-wordmark-sources.md`. Routine delivery remains Alpha.

## Search outlines, tighter page spacing and rounded genres (2026-10-09)

Shared search fields have a 1 dp neutral outline at rest and a 2 dp section-color
outline on focus, including Requests search. Watchlist's title-rule-to-type-row
gap is 12 dp, matching Collections' rule-to-toolbar gap; Watchlist's second
toolbar moves up with the type row. Collection/library toolbars now have 8 dp
bottom clearance and their poster grids 24 dp top clearance (32 dp combined,
previously 48 dp), retaining room for poster focus scaling and glow. This covers
Watchlist, Collections and the Movies, TV Shows, Stand Up Comedy and Sports
library grids; other generic grids retain their existing top clearance.

The shared genre renderer uses the same 8 dp rounded shape for the card surface,
image clip and focused border, across every library. Poster-card shape, theme
colors and focus strengths are unchanged. Build/install remains arm64 Alpha on
the assigned VPS with direct Shield ADB, and owner visual verification follows.

## Global 1 dp focus borders (2026-10-09)

Focus outlines now use 1 dp across shared poster/genre/person cards, buttons,
primary actions, list items and the sidebar. Search outlines and focused text
field indicators use 1 dp too. Revision 12 changes only saved Home card border
widths once, preserving all other tuning, and the compiled defaults cover new
users and layouts. This supersedes the 2 dp focus width in the original approved
JSON capture and the preceding search-outline note. Colors, full border opacity,
rounded genre shapes and glow settings remain as approved. Public rollout occurs
with the next explicitly authorized stable release; routine delivery is Alpha.

## Split Recommended headings for all four media libraries (2026-10-09)

Movies, TV Shows, Stand Up Comedy and Sports Recommended rows now use the same
Exo 2 kicker / white Audiowide main-title renderer as Home. Kickers retain each
library's glow color. Heading pairs are NEXT UP & / CONTINUE WATCHING, JUST /
RELEASED, JUST / ADDED, TOP RATED / UNWATCHED and YOUR / SUGGESTIONS. TV's separate
Next Up row also uses NEXT UP & / CONTINUE WATCHING, matching Home and Movies;
its query and row membership stay separate.

Heading selection uses resource IDs rather than matching translated strings.
The shared measured viewport/row/next-heading clearance now applies to these
Recommended pages too, including Home's focused-title scroll clearance. Their
detail-header logos are capped at 40 dp to leave room for episode metadata under
the taller row headings. Home and other page heading styles remain as configured.
Delivery remains arm64 Alpha; owner performs visual verification.

## Owner-supplied 32 loading illustrations (2026-10-09)

**Historical entry.** The December 2026 navigation work removes the rotating loading
illustrations from the TV app, including the children's set. New builds reserve
space for posters and can use blurred previews from the titles while images arrive.
Only real cards or controls may receive user input. See the
[navigation targets](weaselplex-navigation-performance.md).

Replace the previous 12 loading assets with all 32 original WebPs supplied in
`weaselplex-loading-mascot-v6.zip`. The assets are bundled offline without
resizing or recompression. The same persisted rotation advances once per loading
appearance and now cycles through all 32 scenes.

The shared loading illustration uses 100% of its available layout area instead
of 70%, preserving proportions with `ContentScale.Fit` and no cropping. This
changes artwork sizing, not opacity. The source manifest and local preview match
the new collection and sizing. Arm64 Alpha built successfully and installed in
place on Shield directly from the assigned VPS; owner visual verification follows.

## First Recommended row detail fitting (2026-10-09)

The first nonempty Recommended row across Movies, TV Shows, Stand Up Comedy
and Sports uses a compact detail header while library tabs occupy the viewport.
Its logo/title and episode name share one line, with metadata below. Description
text receives the remaining height and ellipsizes on complete lines, up to two,
instead of using a fixed-height box that can cut through text. The measured
next-heading clearance and all later row headers retain their existing layout.
Routine delivery remains arm64 Alpha installed directly from VPS to Shield;
owner performs visual verification.

## Streaming row Collections palette and white descriptions (2026-10-09)

Home's COLLECTIONS / STREAMING SERVICES heading uses the Collections palette:
Lemon Glow #FFFF33 kicker and Taxi Neon #FFD300 horizontal rule, matching the
Collections page. The provider detail header's COLLECTION label uses Lemon Glow
instead of inheriting Home green. Provider-specific logo colors and poster focus
recipes retain their identities. Continue Watching and other Home row colors
keep their existing palettes.

Shared Home/Recommended detail descriptions, including the compact first-row
header and streaming-provider descriptions, now render white #FFFFFF for
readability over backdrops. Description fitting and ellipsis retain their
existing behavior. Routine delivery remains arm64 Alpha; owner verifies visuals.

## Stable promotion and tuner retirement (2026-10-09)

The owner authorized promotion of the approved Alpha source to stable v1.2.28.
The live layout/overlay tuner, its Settings entry and mutation callback are
removed from all build variants. Normal Home row/content customization remains.
Layout revision 13 reapplies the final approved presentation once to every older
saved local/imported/server layout, including revision 12 experiments. New
users/rows use the same compiled defaults. This retains row identity, queries,
content/image choices and collection badge selection; normal subsequent saved
choices are not reset at every startup. Shared presentation, typography, palette,
loading artwork and overlays apply across the app.

Release policy: merge PR #51 to weaselfin, tag that merge commit v1.2.28, build
the signed stable package from the tag on this VPS and publish the universal
plus three ABI APKs as Latest with user-facing release notes. Alpha and stable
remain distinct packages; an Alpha APK is never renamed into a stable release.

## Alphabet navigator text focus (2026-10-09, post-v1.2.28 Alpha)

The shared right-side alphabet navigator on grids and list views now uses text
color and a text shadow for selection, D-pad focus and pointer hover. Its accent
comes from the current page, so Watchlist uses orange independently of a mixed
row's movie/TV card colors. Unselected/unfocused/unhovered letters stay opaque
white. The WeaselPlex letter control has no circle, button fill, border, ripple
or focus scale; centered letter cells retain existing size, ordering, scrolling
and jump behavior. This new change is delivered for Alpha testing only.
