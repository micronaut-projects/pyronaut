#!/usr/bin/env bash
set -euo pipefail

mode=${1:?usage: bash ci/test-native-wheel.sh <native|crema> [cpython]}
python=$(command -v "${2:-python3}")
case "$mode" in
  native) build_flag=--native ;;
  crema) build_flag=--native-base ;;
  *) echo "Unknown wheel mode: $mode" >&2; exit 2 ;;
esac
test "$(uname -sm)" = "Linux x86_64"
"$python" -c 'import sys; assert sys.implementation.name == "cpython", sys.version'

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
work=$(mktemp -d)
echo "Wheel test workspace: $work"
export PYRONAUT_HOME="$work/pyronaut-home"
mkdir -p "$PYRONAUT_HOME"

tasks=(:micronaut-pyronaut:buildSdkWheel)
base_url=
if [[ $mode == crema ]]; then
  tasks+=(:micronaut-pyronaut-run-python:nativeBundle)
  # Bare --native-base must use the bundle built from this checkout.
  base_url=$root
fi
maven_local=false
if grep -q '^pyronaut.micronaut.core.version=.*-SNAPSHOT$' gradle.properties; then
  # A core snapshot built from a core checkout is not the one Central publishes: publish it to
  # Maven local, where the tools and the application resolve it.
  tasks+=(:micronaut-pyronaut:prepareSdkMavenLocalEnvironment)
  maven_local=true
fi
"$python" - "$base_url" "$maven_local" > "$PYRONAUT_HOME/settings.toml" <<'PY'
import json
import sys

base_url, maven_local = sys.argv[1], sys.argv[2] == 'true'
if base_url:
    print('[native-images]')
    print('base-url = ' + json.dumps(base_url, ensure_ascii=False))
if maven_local:
    print('[maven]')
    print('prepend-repositories = ["mavenLocal"]')
PY
# A restored Gradle cache may predate a dependency update. Retry only when
# the Gradle failure includes an HTTP 429 from Maven Central.
gradle_log="$work/gradle.log"
for delay in 30 60 0; do
  if ./gradlew --no-daemon --console=plain "${tasks[@]}" 2>&1 | tee "$gradle_log"; then
    break
  else
    status=$?
  fi
  if (( delay == 0 )) || ! grep -FA 1 'https://repo.maven.apache.org/maven2/' "$gradle_log" \
    | grep -E 'HTTP 429|Received status code 429' >/dev/null; then
    exit "$status"
  fi
  echo "Maven Central rate limited the Gradle build. Retrying in ${delay}s."
  sleep "$delay"
done

"$python" -m venv "$work/.venv-pyronaut"
"$work/.venv-pyronaut/bin/python" -m pip install pyronaut/build/wheel/dist/pyronaut-*.whl
"$work/.venv-pyronaut/bin/pyronaut" setup

# Pin the example from the pyronaut-0.1.2 branch used in the startup report.
git init -q "$work/pyronaut-examples"
git -C "$work/pyronaut-examples" fetch -q --depth 1 \
  https://github.com/micronaut-projects/pyronaut-examples.git 25c1e4a2277e6144f3dd3b60b28a5f62c32f6843
git -C "$work/pyronaut-examples" checkout -q --detach FETCH_HEAD
cd "$work/pyronaut-examples/hello-world/python"
"$work/.venv-pyronaut/bin/pyronaut" build main.py "$build_flag" --verbose

"$python" -m venv "$work/.venv-wheel-$mode"
"$work/.venv-wheel-$mode/bin/python" -m pip install --no-deps dist/main-0.1.0-py3-none-linux_x86_64.whl

# StartupEvent is published before the server can answer /hello. Launch from
# a clean directory so the application has to use its installed wheel.
mkdir "$work/launch"
cd "$work/launch"
log="$work/main.log"
# Create the log before launching: the background job opens it asynchronously, and
# reading a log that does not exist yet would end this script under `set -e`.
: > "$log"
# Let the server allocate a free port and read it from this launcher's own log.
MICRONAUT_SERVER_HOST=127.0.0.1 MICRONAUT_SERVER_PORT=-1 \
  setsid "$work/.venv-wheel-$mode/bin/main" > "$log" 2>&1 &
pid=$!
cleanup() {
  # The wheel entry point starts the native executable as a child.
  kill -TERM -- "-$pid" 2>/dev/null || true
  for ((i = 0; i < 5; i++)); do
    kill -0 -- "-$pid" 2>/dev/null || break
    sleep 1
  done
  kill -KILL -- "-$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  cat "$log"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
for ((attempt = 0; attempt < 120; attempt++)); do
  if ! kill -0 "$pid" 2>/dev/null; then
    echo "$mode wheel launcher exited before serving /hello" >&2
    exit 1
  fi
  port=$(sed -nE 's|.*Server Running: http://[^/ ]+:([0-9]+).*|\1|p' "$log" | tail -1)
  if [[ -n $port ]] && response=$(curl --fail --silent --noproxy '*' --max-time 2 "http://127.0.0.1:$port/hello"); then
    [[ "$response" == 'Hello World' ]]
    printf '%s wheel returned %s\n' "$mode" "$response"
    exit 0
  fi
  sleep 1
done
echo "$mode wheel did not serve /hello before the timeout" >&2
exit 1
