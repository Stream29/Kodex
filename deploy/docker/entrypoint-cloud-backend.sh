#!/bin/sh
set -eu

# Unified ergonomics flags: MUST remain identical to the aot-train stage in
# deploy/docker/Dockerfile.cloud-backend so both kodex-api (2C/1152MiB) and
# kodex-worker (3C/1408MiB) pass JDK 26 -XX:AOTMode=on ergonomics validation.
AOT_COMMON_FLAGS="-Xms256m -Xmx640m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+UseCompressedOops -XX:+UseCompressedClassPointers"

AOT_MODE="${KODEX_AOT_MODE:-on}"
case "${AOT_MODE}" in
  on)
    AOT_FLAGS="-XX:AOTCache=/opt/kodex/app.aot -XX:AOTMode=on"
    ;;
  off)
    AOT_FLAGS="-XX:AOTMode=off"
    ;;
  *)
    echo "ERROR: KODEX_AOT_MODE must be 'on' or 'off', got '${AOT_MODE}'." >&2
    exit 2
    ;;
esac

AOT_LOG_FLAGS=""
case "${KODEX_AOT_LOG:-false}" in
  true|TRUE|1|yes|YES)
    AOT_LOG_FLAGS="-Xlog:cds=info,class+load=info"
    ;;
  false|FALSE|0|no|NO|"")
    ;;
  *)
    echo "ERROR: KODEX_AOT_LOG must be boolean ('true' or 'false'), got '${KODEX_AOT_LOG}'." >&2
    exit 2
    ;;
esac

# Optional non-ergonomics JVM options (e.g. -Djavax.net.ssl.trustStore=...).
# Do not override heap, GC, compressed oops, or ActiveProcessorCount here.
EXTRA_OPTS="${KODEX_EXTRA_JAVA_OPTS:-}"

# shellcheck disable=SC2086
exec java \
  ${AOT_COMMON_FLAGS} \
  ${AOT_FLAGS} \
  ${AOT_LOG_FLAGS} \
  ${EXTRA_OPTS} \
  -jar /opt/kodex/app.jar \
  "$@"
