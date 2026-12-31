#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: scripts/build-alpha.sh [--abi ABI] [--install ADB_SERIAL] [--guide-capture | --optimized]

Build WeaselPlex Alpha for your Shield without tagging or publishing a release.
Defaults to arm64-v8a. Supported ABIs: arm64-v8a, armeabi-v7a, x86_64.
--install connects to a network ADB target and replaces the Alpha app.
The household Shield uses the ThinkCentre and retries once after 10 seconds if authorization is pending.
No tests, lint, device launch or visual checks are run.
--optimized enables R8 and disables Android debugging for performance tests.
The Alpha identity, signing key and settings stay the same.
--guide-capture builds the user-guide capture build: an Alpha that never blocks
screen capture (no FLAG_SECURE on PIN profiles). It is only for the guide capture
Shield (192.168.0.24:5555, over ADB from the ThinkCentre) and refuses a Tailscale address.
EOF
}

alpha_abi=arm64-v8a
alpha_device=
guide_capture=false
optimized=false
while (($#)); do
    case "$1" in
        --abi|--install)
            if (($# < 2)) || [[ -z "$2" || "$2" == --* ]]; then
                echo "Missing value for $1" >&2
                exit 2
            fi
            if [[ "$1" == --abi ]]; then alpha_abi=$2; else alpha_device=$2; fi
            shift 2
            ;;
        --guide-capture) guide_capture=true; shift ;;
        --optimized) optimized=true; shift ;;
        --help|-h) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done
if [[ "$guide_capture" == true && "$optimized" == true ]]; then
    echo "Choose either --guide-capture or --optimized." >&2
    exit 2
fi
case "$alpha_abi" in
    arm64-v8a|armeabi-v7a|x86_64) ;;
    *) echo "Unsupported ABI: $alpha_abi" >&2; exit 2 ;;
esac

alpha_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd -- "$alpha_root"
# Every new Alpha must retain the two accepted feature sets. Uncommitted tweaks
# on top are allowed; this does not require a clean tree or a new commit.
for alpha_baseline in 9b4b0cff2b7eeca90ea26e1bba2f6ccb16d4fe54 ca0081567be47207696f1e5eb9ec3ea14dbd3c3f; do
    if ! git merge-base --is-ancestor "$alpha_baseline" HEAD 2>/dev/null; then
        echo "This branch is missing the accepted combined Alpha baseline." >&2
        echo "Fetch origin and merge origin/alpha/weaselplex-tv before building." >&2
        exit 1
    fi
done
if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" && -d "$HOME/Android/Sdk" ]]; then
    export ANDROID_HOME="$HOME/Android/Sdk"
fi
command -v python3 >/dev/null || { echo "python3 is required to read APK metadata" >&2; exit 1; }
shield_serial=192.168.0.24:5555
if [[ -n "$alpha_device" && "$alpha_device" != "$shield_serial" ]]; then
    command -v adb >/dev/null || { echo "adb must be on PATH for --install" >&2; exit 1; }
fi
if [[ "$guide_capture" == true ]]; then
    case "$alpha_device" in
        100.105.135.30*|shield.taildbfaa7.ts.net*)
            echo "Install the guide capture build over ADB from the ThinkCentre (192.168.0.24:5555), not over Tailscale." >&2
            exit 2
            ;;
    esac
fi

# Keep Gradle's incremental outputs between iterations; don't run clean here.
./gradlew :app:assembleWeaselfinAlpha "-PWeaselPlexTargetAbi=$alpha_abi" \
    "-PWeaselPlexGuideCapture=$guide_capture" "-PWeaselPlexOptimizeTrial=$optimized"
alpha_dir="$alpha_root/app/build/outputs/apk/weaselfin/alpha"
alpha_source=$(python3 - "$alpha_dir/output-metadata.json" "$alpha_abi" <<'PY'
import json
import sys
from pathlib import Path

metadata_path = Path(sys.argv[1])
metadata = json.loads(metadata_path.read_text())
if metadata['applicationId'] != 'tv.theweasel.weaselplex.alpha':
    raise SystemExit('Refusing to install an APK outside the Alpha package')
matches = [item for item in metadata['elements'] if any(
    entry['filterType'] == 'ABI' and entry['value'] == sys.argv[2]
    for entry in item['filters']
)]
if len(matches) != 1:
    raise SystemExit('Expected exactly one Alpha APK for the requested ABI')
if matches[0]['versionCode'] < 2:
    raise SystemExit('Refusing an Alpha older than the accepted combined baseline')
print(metadata_path.parent / matches[0]['outputFile'])
PY
)
if [[ "$guide_capture" == true ]]; then
    alpha_apk="$alpha_dir/WeaselPlex-alpha-guide-capture-$alpha_abi.apk"
elif [[ "$optimized" == true ]]; then
    alpha_apk="$alpha_dir/WeaselPlex-alpha-optimized-$alpha_abi.apk"
    cp -- "$alpha_root/app/build/outputs/mapping/weaselfinAlpha/mapping.txt" "$alpha_apk.mapping.txt"
else
    alpha_apk="$alpha_dir/WeaselPlex-alpha-$alpha_abi.apk"
fi
cp -- "$alpha_source" "$alpha_apk"
{
    printf 'commit=%s\n' "$(git rev-parse HEAD)"
    printf 'branch=%s\n' "$(git branch --show-current)"
    printf 'built_at=%s\n' "$(date -u +%FT%TZ)"
    printf 'abi=%s\n' "$alpha_abi"
    printf 'guide_capture=%s\n' "$guide_capture"
    printf 'optimized=%s\n' "$optimized"
    printf 'working_tree_status:\n'
    git status --short
} > "$alpha_apk.build.txt"
printf '\nAlpha APK: %s\nBuild record: %s.build.txt\n' "$alpha_apk" "$alpha_apk"
if [[ "$alpha_device" == "$shield_serial" ]]; then
    ./scripts/install-shield-alpha.sh "$alpha_apk"
elif [[ -n "$alpha_device" ]]; then
    if [[ "$alpha_device" == *:* ]]; then
        adb connect "$alpha_device"
    fi
    adb -s "$alpha_device" install -r "$alpha_apk"
fi
