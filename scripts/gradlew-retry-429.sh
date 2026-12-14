#!/usr/bin/env bash
set -euo pipefail

# Runs ./gradlew with bounded exponential-backoff retries when Maven Central returns HTTP 429.
# Designed for GitHub Actions (Linux, macOS, and Windows Git Bash).

max_attempts="${KODEX_GRADLE_429_MAX_ATTEMPTS:-5}"
base_delay="${KODEX_GRADLE_429_BASE_DELAY_SECONDS:-15}"
gradle_bin="${KODEX_GRADLEW_BIN:-./gradlew}"

log_file="$(mktemp "${RUNNER_TEMP:-/tmp}/kodex-gradlew-429.XXXXXX")"
trap 'rm -f "$log_file"' EXIT

for ((attempt = 1; attempt <= max_attempts; attempt++)); do
  : > "$log_file"
  set +e
  "$gradle_bin" "$@" 2>&1 | tee "$log_file"
  status="${PIPESTATUS[0]}"
  set -e
  if (( status == 0 )); then
    exit 0
  fi
  if (( attempt == max_attempts )) || ! grep -Eiq "https://repo\.maven\.apache\.org/maven2/.*(status code 429|HTTP 429|Too Many Requests)|Received status code 429 from server" "$log_file"; then
    exit "$status"
  fi
  delay="$((base_delay * (1 << (attempt - 1))))"
  echo "::warning::Maven Central rate limited Gradle (attempt ${attempt}/${max_attempts}); retrying in ${delay}s with cached downloads."
  sleep "$delay"
done
