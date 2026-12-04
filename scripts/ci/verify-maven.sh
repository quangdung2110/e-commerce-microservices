#!/usr/bin/env bash
set -euo pipefail
script_dir="$(cd "$(dirname "$0")" && pwd)"
log="$(mktemp)"
trap 'rm -f -- "$log"' EXIT

maven=(mvn -B -ntp
    -Daether.connector.http.retryHandler.count=5
    -Daether.connector.http.retryHandler.interval=10000
    verify)

if "${maven[@]}" 2>&1 | tee "$log"; then
    exit 0
else
    status=$?
fi

if ! grep -Eqi 'Could not transfer artifact .*https://repo\.maven\.apache\.org/maven2.*(HTTP Status|status code): 429([^[:digit:]]|$)' "$log"; then
    exit "$status"
fi

printf '%s\n' 'Maven Central throttled dependency downloads. Retrying once with the Google-hosted Central mirror.'
"${maven[@]}" --strict-checksums --settings "$script_dir/maven-central-mirror.xml"
