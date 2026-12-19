#!/usr/bin/env bash
# A shared runner can get rate-limited by Maven Central. Never retry failed tests.
set -euo pipefail
logs=$(mktemp -d)
trap 'rm -rf "$logs"' EXIT
for delay in 30 90 0; do
  if gradle "$@" >"$logs/out" 2>"$logs/err"; then
    cat "$logs/out"
    cat "$logs/err" >&2
    exit 0
  else
    code=$?
  fi
  if (( delay == 0 )) || ! grep -Eq 'repo\.maven\.apache\.org/.*[Ss]tatus code 429' "$logs/out" "$logs/err"; then
    cat "$logs/out"
    cat "$logs/err" >&2
    exit "$code"
  fi
  echo "Maven Central returned HTTP 429, retrying Gradle in ${delay}s" >&2
  sleep "$delay"
done
