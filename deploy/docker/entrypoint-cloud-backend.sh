#!/bin/sh
set -eu

# Start with the same defaults as the aot-train stage in Dockerfile.cloud-backend.
AOT_COMMON_FLAGS="-Xms256m -Xmx640m -XX:+UseG1GC -XX:ActiveProcessorCount=2 -XX:+UseCompressedOops"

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

# Keep extra options last so the worker manifest can override -Xmx.
# GC, compressed oops and ActiveProcessorCount must still match AOT training.
EXTRA_OPTS="${KODEX_EXTRA_JAVA_OPTS:-}"

# shellcheck disable=SC2086
exec java \
  ${AOT_COMMON_FLAGS} \
  ${AOT_FLAGS} \
  ${AOT_LOG_FLAGS} \
  ${EXTRA_OPTS} \
  -jar /opt/kodex/app.jar \
  "$@"
