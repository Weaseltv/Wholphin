#!/usr/bin/env bash
# Deterministic pre-release verification gate for WeaselPlex Android TV.
# Runs offline JVM/Robolectric smoke & unit tests (no TV device or media server needed)
# to catch regressions in untouched screens (Settings, layouts, routing, update flow, etc.)
# before tagging or publishing a stable release.
#
# Usage:
#   ./scripts/pre-release-check.sh                      # Full unit + screen-smoke suite
#   ./scripts/pre-release-check.sh --version 1.2.61     # Full suite + check WhatsNewNotes entry
#   ./scripts/pre-release-check.sh --smoke-only         # Fast targeted screen-smoke & update suite
set -euo pipefail

project=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd -- "$project"

SMOKE_ONLY=0
TARGET_VERSION=""
EXTRA_ARGS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke-only)
      SMOKE_ONLY=1
      shift
      ;;
    --version)
      TARGET_VERSION="${2:?--version requires X.Y.Z}"
      TARGET_VERSION="${TARGET_VERSION#v}"
      shift 2
      ;;
    *)
      EXTRA_ARGS+=("$1")
      shift
      ;;
  esac
done

if [[ -n "$TARGET_VERSION" ]]; then
  echo "==> Checking WhatsNewNotes entry for $TARGET_VERSION"
  if ! grep -q "\"$TARGET_VERSION\"" app/src/main/java/com/github/damontecres/wholphin/services/WhatsNewService.kt; then
    echo "ERROR: Missing What's New entry for \"$TARGET_VERSION\" in WhatsNewService.kt" >&2
    exit 1
  fi
fi

if [[ "$SMOKE_ONLY" -eq 1 ]]; then
  echo "==> Running deterministic screen-smoke & update flow tests"
  ./gradlew :app:testWeaselfinDebugUnitTest --rerun \
    -PWeaselPlexTargetAbi=arm64-v8a \
    --tests "com.github.damontecres.wholphin.leanback.settings.SettingsAllScreensSmokeTest" \
    --tests "com.github.damontecres.wholphin.smoke.LayoutAndDestinationSmokeTest" \
    --tests "com.github.damontecres.wholphin.services.UpdateFlowTest" \
    --tests "com.github.damontecres.wholphin.test.TestUpdateChecker" \
    --tests "com.github.damontecres.wholphin.test.TestUpdatePrompt" \
    --tests "com.github.damontecres.wholphin.leanback.shell.NavHostLibraryTest" \
    --tests "com.github.damontecres.wholphin.leanback.home.HomeOpeningTest" \
    --tests "com.github.damontecres.wholphin.leanback.home.HomeInteractionTest" \
    --tests "com.github.damontecres.wholphin.leanback.search.SearchInteractionTest" \
    --tests "com.github.damontecres.wholphin.leanback.library.CollectionFolderInteractionTest" \
    --tests "com.github.damontecres.wholphin.leanback.library.RecommendedInteractionTest" \
    --tests "com.github.damontecres.wholphin.services.WhatsNewServiceTest" \
    "${EXTRA_ARGS[@]}"
else
  echo "==> Running full deterministic unit + screen-smoke test suite"
  ./gradlew :app:testWeaselfinDebugUnitTest --rerun \
    -PWeaselPlexTargetAbi=arm64-v8a \
    "${EXTRA_ARGS[@]}"
fi

echo "==> Pre-release deterministic check PASSED"
