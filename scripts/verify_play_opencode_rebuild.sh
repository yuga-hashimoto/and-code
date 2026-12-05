#!/usr/bin/env bash
# Compare clean builds and optionally retain the exact checked output for local packaging.
set -euo pipefail
if [[ $# -lt 1 || $# -gt 3 || ( $# -ge 2 && "$2" != --check-ci-lock ) ||
      ( $# -eq 3 && "$3" != --retain-verified-output ) ]]; then
    echo "Usage: $0 NEW_PARENT_DIRECTORY [--check-ci-lock [--retain-verified-output]]" >&2
    exit 2
fi
umask 077
repo=$(cd -- "$(dirname -- "$0")/.." && pwd)
parent=$(realpath -m -- "$1")
mkdir -- "$parent"
trap 'rm -rf -- "$parent"' EXIT

for attempt in 1 2; do
    printf '\nStarting clean Play OpenCode build %s\n' "$attempt"
    "$repo/scripts/build_play_opencode_candidate.sh" "$parent/output"
    (
        cd -- "$parent/output"
        sha256sum --quiet -c SHA256SUMS
        for archive in opencode-linux-arm64-musl.tar.gz opencode-linux-x64-musl.tar.gz; do
            # The archive must expose only a single executable, not ambiguous entries.
            test "$(tar -tzf "$archive")" = opencode
            digest=$(tar -xOzf "$archive" opencode | sha256sum)
            printf '%s  %s:opencode\n' "${digest%% *}" "$archive"
        done
    ) | tee "$parent/elf-$attempt.txt"
    mv -- "$parent/output/SHA256SUMS" "$parent/archive-$attempt.txt"
    if [[ $attempt -eq 1 ]]; then
        rm -rf -- "$parent/output"
    fi
done
diff -u "$parent/archive-1.txt" "$parent/archive-2.txt"
diff -u "$parent/elf-1.txt" "$parent/elf-2.txt"
if [[ ${2:-} == --check-ci-lock ]]; then
    # An independent run must match the reviewed Ubuntu runner output, not just itself.
    cat "$parent/archive-1.txt" "$parent/elf-1.txt" > "$parent/combined.txt"
    diff -u "$repo/runtime_tools/play-opencode/ci-sha256.txt" "$parent/combined.txt"
    echo "The rebuilt archives, extracted executables, and model snapshot match the CI lock."
fi
echo "Two clean builds at the same path produced identical Play OpenCode archives and executables."
cat "$parent/archive-1.txt"

if [[ ${3:-} == --retain-verified-output ]]; then
    # Keep only the verified archives and their evidence, never an unchecked build or tool cache.
    mkdir -- "$parent/verified"
    mv -- "$parent/output"/{models.json,opencode-linux-arm64-musl.tar.gz,opencode-linux-x64-musl.tar.gz} "$parent/verified/"
    mv -- "$parent/combined.txt" "$parent/verified/SHA256SUMS.evidence"
    rm -- "$parent"/{archive-1,archive-2,elf-1,elf-2}.txt
    rm -rf -- "$parent/output"
    trap - EXIT
fi
