#!/usr/bin/env bash
set -euo pipefail

if [[ -f .gitmodules ]]; then
    git submodule update --init --depth 1 -- micronaut-core
fi

# Java CI runs this hook before checking the main build.
./gradlew :buildSrc:test --no-daemon
