#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

mode=full
options=(--build-cache --console=plain)
for arg in "$@"; do
    case "$arg" in
        --offline) options+=(--offline) ;;
        --host-only) mode=host ;;
        *) echo "Usage: $0 [--offline] [--host-only]" >&2; exit 2 ;;
    esac
done

# Invalidate only generated XML. Gradle can restore matching outputs from the build cache.
mkdir -p build/verification
touch build/verification/start
rm -f app/build/test-results/test{Fdroid,Github}DebugUnitTest/TEST-*.xml \
    native-audio/build/test-results/testDebugUnitTest/TEST-*.xml \
    app/build/reports/lint-results-{fdroid,github}Debug.xml native-audio/build/reports/lint-results-debug.xml

scripts/with-test-signing.sh --max-workers=4 :app:validateSigningFdroidRelease :app:validateSigningGithubRelease "${options[@]}"

./gradlew --max-workers=4 lint :app:test :native-audio:test \
    :app:assembleFdroidDebug :app:assembleGithubDebug \
    :app:assembleFdroidDebugAndroidTest :app:assembleGithubDebugAndroidTest \
    :macrobenchmark:compileFdroidBenchmarkKotlin :macrobenchmark:compileGithubBenchmarkKotlin \
    :app:lintGithubDebug "${options[@]}"

exec python3 scripts/verify_rhythm.py "$mode"
