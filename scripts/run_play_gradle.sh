#!/usr/bin/env bash
# Retry only the observed pre-task KSP artifact resolution error, not test or build failures.
set -euo pipefail
if [[ $# -eq 0 ]]; then
  echo "Usage: $0 GRADLE_TASK_OR_OPTION ..." >&2
  exit 2
fi
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
set +e
./gradlew --console=plain "$@" 2>&1 | tee "$log"
statuses=("${PIPESTATUS[@]}")
set -e
if [[ ${statuses[1]} != 0 ]]; then
  exit "${statuses[1]}"
fi
if [[ ${statuses[0]} == 0 ]]; then
  exit 0
fi
if grep -Fqi "could not resolve plugin artifact 'com.google.devtools.ksp:symbol-processing-gradle-plugin:" "$log" &&
   ! grep -Eq '^> Task |^(FAIL|ERROR).*assertion' "$log"; then
  echo '::warning::KSP plugin resolution failed before tasks started; retrying the same Gradle checks once with refreshed dependencies.'
  ./gradlew --console=plain --refresh-dependencies "$@"
else
  exit "${statuses[0]}"
fi
