#!/usr/bin/env bash
# From Kodex root, after building desktop + Native + Wasm test executables with both smoke properties.
# Uses a real visible Chrome app on the current Linux graphical session. No other host is touched.
set -euo pipefail
umask 077
out=${1:?supply existing output folder}
scratch=$(mktemp -d)
pg="fhp08-pg-${scratch##*.}"
redis="fhp08-redis-${scratch##*.}"
export KODEX_FHP_DESKTOP_TMP=$scratch KODEX_FHP_DESKTOP_WEB=$scratch/web
export KODEX_FHP_FIXTURE_MANIFEST=$scratch/manifest
export KODEX_CACHE_DIR=$scratch/cache
export JAVA_HOME=${JAVA_HOME:-"$HOME/.gradle/jdks/eclipse_adoptium-25-amd64-linux.2"}
export CHROME_BIN=${CHROME_BIN:-/usr/bin/google-chrome}
cloud_pid=
host_pid=
shutdown() {
    [ -e "$KODEX_FHP_FIXTURE_MANIFEST" ] || return 0
    python3 - "$KODEX_FHP_FIXTURE_MANIFEST" <<'PY'
import sys, urllib.request
from pathlib import Path
m = dict(line.split("=", 1) for line in Path(sys.argv[1]).read_text().splitlines())
r = urllib.request.Request(m["url"]+"/__fixture/control/shutdown", method="POST",
                           headers={"Authorization": "Bearer "+m["operator"]})
with urllib.request.urlopen(r, timeout=6) as f:
    assert f.status == 204
PY
}
cleanup() {
    : > "$scratch/browser-done"
    if [[ -n "$host_pid" ]]; then wait "$host_pid" 2>/dev/null || true; fi
    shutdown || true
    if [[ -n "$cloud_pid" ]]; then
        for ((i=0; i<80; i++)); do
            if ! kill -0 "$cloud_pid" 2>/dev/null; then break; fi
            sleep .25
        done
        kill "$cloud_pid" 2>/dev/null || true
        wait "$cloud_pid" 2>/dev/null || true
    fi
    docker rm -f "$pg" "$redis" >/dev/null 2>&1 || true
    rm -rf -- "$scratch"
}
trap cleanup EXIT
mkdir "$KODEX_FHP_DESKTOP_WEB"
wasm=rpc/browser-client/build/compileSync/wasmJs/test/testDevelopmentExecutable/kotlin
find "$wasm" -maxdepth 1 -type f \( -name '*.wasm' -o -name '*.mjs' -o -name '*.js' \) -exec cp -t "$KODEX_FHP_DESKTOP_WEB" {} +
cp build/wasm/node_modules/@js-joda/core/dist/js-joda.esm.js "$KODEX_FHP_DESKTOP_WEB/js-joda.mjs"
# The product CSP disallows inline import maps and string eval. Only in our private test copy,
# resolve the bare specifier and use TestBalloon's known non-Node branch. The linked Wasm,
# business client, fixture faults, and relay CSP stay unchanged.
sed -i -e "s|from '@js-joda/core'|from './js-joda.mjs'|" \
    -e "/'de.infix.testBalloon.framework.core.runtimeIsNodeJs'/s/: () => .*,$/: () => false,/" \
    "$KODEX_FHP_DESKTOP_WEB/"*import-object.mjs
cat > "$scratch/chrome" <<'SH'
#!/bin/sh
for arg in "$@"; do
    case "$arg" in
        --user-data-dir=*) printf '%s\n' "${arg#*=}" > "$KODEX_FHP_DESKTOP_TMP/profile";;
    esac
done
exec "$CHROME_BIN" --disable-background-networking --remote-debugging-port=0 "$@"
SH
chmod 700 "$scratch/chrome"

docker run -d --pull=never --rm --name "$pg" -p 127.0.0.1::5432 \
    -e POSTGRES_PASSWORD=fixture-db -e POSTGRES_DB=kodex_test postgres:17-alpine >/dev/null
docker run -d --pull=never --rm --name "$redis" -p 127.0.0.1::6379 \
    redis:7.4-alpine redis-server --save '' --appendonly no --maxmemory-policy noeviction >/dev/null
for ((i=0; i<60; i++)); do
    if docker exec "$pg" pg_isready -h 127.0.0.1 -U postgres -d kodex_test >/dev/null &&
       [[ $(docker exec "$redis" redis-cli ping) == PONG ]]; then break; fi
    sleep .25
done
docker exec "$pg" psql -U postgres -d kodex_test -v ON_ERROR_STOP=1 \
    -c "CREATE ROLE kodex_sql_ro LOGIN PASSWORD 'fixture-ro';" >/dev/null
export KODEX_TEST_CLOUD_PG_HOST=127.0.0.1
export KODEX_TEST_CLOUD_PG_PORT="$(docker port "$pg" 5432/tcp | cut -d: -f2)"
export KODEX_TEST_CLOUD_PG_DB=kodex_test KODEX_TEST_CLOUD_PG_USER=postgres KODEX_TEST_CLOUD_PG_PASSWORD=fixture-db
export KODEX_TEST_CLOUD_PG_RO_USER=kodex_sql_ro KODEX_TEST_CLOUD_PG_RO_PASSWORD=fixture-ro
export KODEX_TEST_CLOUD_REDIS_URI="redis://127.0.0.1:$(docker port "$redis" 6379/tcp | cut -d: -f2)"
cloud_gradle_opts=()
if [[ -n "${KODEX_FHP_DESKTOP_CLOUD_INIT:-}" ]]; then
    cloud_gradle_opts=(--no-configuration-cache -I "$KODEX_FHP_DESKTOP_CLOUD_INIT")
fi
./gradlew --offline --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process "${cloud_gradle_opts[@]}" \
    :app-cloud-backend:frontendHttpFixture -x :app-cloud-backend:precompressWebResources >"$out/fhp-08-cloud.log" 2>&1 &
cloud_pid=$!
for ((i=0; i<900; i++)); do
    [[ -s "$KODEX_FHP_FIXTURE_MANIFEST" ]] && break
    kill -0 "$cloud_pid"
    sleep .5
done
test -s "$KODEX_FHP_FIXTURE_MANIFEST"
# The desktop host now proxies public assets from the fixture's upstream static web root.
web_root=$(sed -n 's/^web_root=//p' "$KODEX_FHP_FIXTURE_MANIFEST")
test -n "$web_root" && test -d "$web_root"
cp -R "$KODEX_FHP_DESKTOP_WEB" "$web_root/test"
printf '%s\n' '<!doctype html><title>Desktop relay smoke</title>' > "$web_root/index.html"
printf 'isolated PG port %s; Redis port %s; Cloud %s\n' "$KODEX_TEST_CLOUD_PG_PORT" \
    "${KODEX_TEST_CLOUD_REDIS_URI##*:}" "$(sed -n 's/^url=//p' "$KODEX_FHP_FIXTURE_MANIFEST")"

rpc/client/build/bin/linuxX64/debugTest/test.kexe --ktest_filter='*LinuxFrontendFixtureSmoke*' >"$out/fhp-08-native.log" 2>&1
app/web/host/build/bin/linuxX64/debugTest/test.kexe >"$out/fhp-08-desktop-native.log" 2>&1 &
host_pid=$!
node app/web/host/src/fhpDesktopSmoke/run-browser.mjs | tee "$out/fhp-08-browser.log"
wait "$host_pid"
host_pid=
grep -q "testStarted name='real Linux Chrome app and loopback Connect sign-in'" "$out/fhp-08-desktop-native.log"
if grep -q '##teamcity\[testFailed ' "$out/fhp-08-desktop-native.log"; then exit 1; fi
test ! -e "$(cat "$scratch/profile")"
shutdown
wait "$cloud_pid"
cloud_pid=
test ! -e "$KODEX_FHP_FIXTURE_MANIFEST"
test "$(docker exec "$pg" psql -U postgres -d kodex_test -Atc "select count(*) from pg_namespace where nspname like 'fhp_fixture_%';")" = 0
echo 'Cloud shutdown, manifest removed, isolated PG schemas remaining: 0'
