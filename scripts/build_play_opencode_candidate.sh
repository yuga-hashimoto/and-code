#!/usr/bin/env bash
# Build experimental Play-only OpenCode archives from fixed upstream sources.
# No files are uploaded and the app's runtime manifest is not modified.
set -euo pipefail
umask 077

if [[ $# -ne 1 || "$(uname -s):$(uname -m)" != Linux:x86_64 ]]; then
    echo "Usage (Linux x86_64): $0 NEW_OUTPUT_DIR" >&2
    exit 2
fi
repo=$(cd -- "$(dirname -- "$0")/.." && pwd)
output=$(realpath -m -- "$1")
mkdir -- "$output"

opencode_revision=f4e363c8295fa90a03dddc451882fffe8fbce357
models_revision=96e6812f5219280f1f2b70b982a2af4bfda631c7
bun_version=1.4.4
# Bun embeds path-sensitive chunk IDs. A clean rebuild at the same output path
# must use the same checkout path. The output directory was just created privately.
scratch="$output/.work"
mkdir -- "$scratch"
trap 'rm -rf -- "$scratch"' EXIT
cd -- "$scratch"

verify_sha() {
    printf '%s  %s\n' "$1" "$2" | sha256sum -c
}

extract_bun() {
    local name=$1 digest=$2
    curl --fail --silent --show-error --location --retry 2 --max-time 180 \
        --proto '=https' --proto-redir '=https' -o "$name.zip" \
        "https://github.com/oven-sh/bun/releases/download/bun-v$bun_version/$name.zip"
    verify_sha "$digest" "$name.zip"
    unzip -q -- "$name.zip" "$name/bun"
    test -x "$name/bun"
}

checkout() {
    local name=$1 url=$2 revision=$3 lock_sha=$4
    git init -q "$name"
    git -C "$name" fetch --no-tags --depth=1 "$url" "$revision"
    git -C "$name" checkout --quiet --detach FETCH_HEAD
    [[ "$(git -C "$name" rev-parse HEAD)" == "$revision" ]]
    verify_sha "$lock_sha" "$name/bun.lock"
}

extract_bun bun-linux-x64 bf8ccbfb2b0b80159e0f9a6d15c55317add8077534dbc6130a3edb52fccb395c
extract_bun bun-linux-aarch64-musl 57f01b02ac7113c61c935f28f38c2eab849e3c970dab21f8b640a87b1ef65009
extract_bun bun-linux-x64-musl a5a8ccc5e74dcb883fe974f125a7bdb3b41e5195ed1b870e73f17effd3eb2b2d
export PATH="$scratch/bun-linux-x64:$PATH"
[[ "$(bun --version)" == "$bun_version" ]]
bun test "$repo/runtime_tools/play-opencode/canonical-json.test.ts"
export BUN_INSTALL_CACHE_DIR="$scratch/bun-cache" LC_ALL=C TZ=UTC

checkout models https://github.com/anomalyco/models.dev.git "$models_revision" \
    d1646e70ffeffd33c35a1a22f656ab2ae42292c7c6455dbd3de7f4d322ff13ae
checkout opencode https://github.com/anomalyco/opencode.git "$opencode_revision" \
    3dcba6333708d2829ac29e550aebf117ce90dbec187c63e55c2190330ea80487

(
    cd models
    bun install --frozen-lockfile --ignore-scripts
    cp -- "$repo/runtime_tools/play-opencode/model-snapshot.ts" andcode-model-snapshot.ts
    cp -- "$repo/runtime_tools/play-opencode/canonical-json.ts" andcode-canonical-json.ts
    bun run "$scratch/models/andcode-model-snapshot.ts" "$scratch/models.json"
    verify_sha d0651853f462479ec2ffe419c8d94288ac8e4880fa97003d88556bf5fbcfa690 "$scratch/models.json"
)
(
    cd opencode
    git apply --check "$repo/runtime_tools/play-opencode/loopback-tls.patch"
    git apply "$repo/runtime_tools/play-opencode/loopback-tls.patch"
    bun install --frozen-lockfile --ignore-scripts --os linux --cpu '*' --libc '*'
    # Setting OPENCODE_RELEASE in the upstream script would attempt an upload.
    unset OPENCODE_RELEASE
    export OPENCODE_VERSION=1.19.6 OPENCODE_CHANNEL=latest
    export MODELS_DEV_API_JSON="$scratch/models.json"
    export ANDCODE_BUN_ARM64_MUSL="$scratch/bun-linux-aarch64-musl/bun"
    export ANDCODE_BUN_X64_MUSL="$scratch/bun-linux-x64-musl/bun"
    bun run "$scratch/opencode/packages/opencode/script/build.ts" --skip-install
)

for target in arm64 x64; do
    bin="$scratch/opencode/packages/opencode/dist/opencode-linux-$target-musl/bin"
    test -x "$bin/opencode"
    # Keep release archive names and a single top-level executable, without host ownership or times.
    tar --format=ustar --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=0755 \
        -C "$bin" -cf - opencode | gzip -n > "opencode-linux-$target-musl.tar.gz"
done
cp -- models.json "opencode-linux-arm64-musl.tar.gz" "opencode-linux-x64-musl.tar.gz" "$output/"
(
    cd -- "$output"
    sha256sum models.json opencode-linux-arm64-musl.tar.gz opencode-linux-x64-musl.tar.gz > SHA256SUMS
)
