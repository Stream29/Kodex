#!/bin/sh
set -eu

# Pure JVM startup defaults; leave processor count container-derived.
JVM_COMMON_FLAGS="-Xms256m -Xmx640m -XX:+UseG1GC -XX:+UseCompressedOops"

# Keep extra options last so workload manifests can override heap/GC flags.
EXTRA_OPTS="${KODEX_EXTRA_JAVA_OPTS:-}"

# shellcheck disable=SC2086
exec java \
  ${JVM_COMMON_FLAGS} \
  ${EXTRA_OPTS} \
  -jar /opt/kodex/app.jar \
  "$@"
