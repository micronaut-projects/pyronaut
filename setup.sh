#!/usr/bin/env bash
set -euo pipefail

# Java CI runs this hook before checking the main build.
./gradlew :buildSrc:test --no-daemon
