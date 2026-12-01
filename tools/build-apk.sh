#!/usr/bin/env bash
# Builds and unit-tests the Android logger inside Docker; nothing is installed on the host.
# Output: android/app/build/outputs/apk/debug/app-debug.apk
set -euo pipefail
cd "$(dirname "$0")/.."
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/zoe-logger-gradle"
mkdir -p "$CACHE"
docker run --rm --user "$(id -u):$(id -g)" -e HOME=/cache -e GRADLE_USER_HOME=/cache/gradle \
  -v "$PWD/android":/work -v "$CACHE":/cache -w /work ghcr.io/cirruslabs/android-sdk:34 bash -ec '
    if [ ! -x gradlew ]; then
      [ -d /cache/gradle-8.7 ] || (cd /cache && curl -sSLo g.zip https://services.gradle.org/distributions/gradle-8.7-bin.zip && unzip -q g.zip && rm g.zip)
      /cache/gradle-8.7/bin/gradle wrapper --gradle-version 8.7 -q
    fi
    ./gradlew --no-daemon -q testDebugUnitTest assembleDebug "$@"
  ' _ "$@"
ls -l android/app/build/outputs/apk/debug/app-debug.apk
