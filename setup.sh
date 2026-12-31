#!/usr/bin/env bash
set -euo pipefail

# Java CI and the vulnerability audit run this hook before the build: the build compiles the Micronaut core snapshot
# from the micronaut-core submodule.
if [[ -f .gitmodules ]]; then
    git submodule update --init --depth 1 -- micronaut-core
fi
