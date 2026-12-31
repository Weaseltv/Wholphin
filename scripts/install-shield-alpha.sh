#!/usr/bin/env bash
set -euo pipefail

apk=${1:?Usage: scripts/install-shield-alpha.sh ALPHA_APK}

# Run on the ThinkCentre so the same APK is available throughout authorization.
install_shield_alpha() {
    local serial=192.168.0.24:5555 attempt output status
    export PATH="$HOME/Android/Sdk/platform-tools:$PATH"
    for attempt in 1 2; do
        if output=$(adb connect "$serial" 2>&1 && adb -s "$serial" install -r "$1" 2>&1); then
            printf '%s\n' "$output"
            return 0
        else
            status=$?
        fi
        printf '%s\n' "$output" >&2
        case "$attempt:$output" in
            1:*unauthorized*|1:*"failed to authenticate"*|1:*"still authorizing"*)
                echo "Waiting 10 seconds for Shield debugging approval before retrying." >&2
                sleep 10
                ;;
            *) return "$status" ;;
        esac
    done
}

if [[ "$(hostname)" == justin-ThinkCentre-M73 ]]; then
    install_shield_alpha "$apk"
else
    ssh thinkcentre "$(declare -f install_shield_alpha)"'
        set -eu
        test "$(hostname)" = justin-ThinkCentre-M73
        transfer=$(mktemp -d "$HOME/work/weaselplex-alpha.XXXXXXXX")
        apk="$transfer/WeaselPlex-alpha-arm64-v8a.apk"
        cleanup_alpha_transfer() {
            rm -f -- "$apk"
            rmdir -- "$transfer"
        }
        trap cleanup_alpha_transfer EXIT
        cat > "$apk"
        install_shield_alpha "$apk"
    ' < "$apk"
fi
