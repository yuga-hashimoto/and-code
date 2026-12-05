#!/usr/bin/env python3
"""Stage digest-locked Alpine and OpenCode archives for the Play app."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

OPEN_CODE_SOURCE = "andcode-source-tls-v1"
OPEN_CODE_ARCHIVES = {
    "arm64-v8a": "opencode-linux-arm64-musl.tar.gz",
    "x86_64": "opencode-linux-x64-musl.tar.gz",
}
MAX_ARCHIVE_BYTES = 128 * 1024 * 1024
ABIS = ("arm64-v8a", "x86_64")


class HttpsRedirectsOnly(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if urlsplit(newurl).scheme != "https":
            raise ValueError("Runtime archive redirect must use HTTPS")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def write_verified(url: str, expected_sha256: str, destination: Path, opener=None) -> None:
    if urlsplit(url).scheme != "https" or not re.fullmatch(r"[0-9a-f]{64}", expected_sha256):
        raise ValueError("Invalid runtime archive URL or SHA-256")
    opener = opener or build_opener(HttpsRedirectsOnly()).open
    write_verified_from(lambda: opener(url), expected_sha256, destination, reuse_existing=True)


def write_verified_from(source_opener, expected_sha256: str, destination: Path, *, reuse_existing: bool = False) -> None:
    if not re.fullmatch(r"[0-9a-f]{64}", expected_sha256):
        raise ValueError("Invalid runtime archive SHA-256")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if reuse_existing and destination.is_file() and destination.stat().st_size <= MAX_ARCHIVE_BYTES:
        with destination.open("rb") as archive:
            digest = hashlib.sha256()
            for chunk in iter(lambda: archive.read(1024 * 1024), b""):
                digest.update(chunk)
            if digest.hexdigest() == expected_sha256:
                return
    temporary = None
    try:
        with source_opener() as source, tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as output:
            temporary = Path(output.name)
            digest = hashlib.sha256()
            total = 0
            while True:
                chunk = source.read(1024 * 1024)
                if not chunk:
                    break
                total += len(chunk)
                if total > MAX_ARCHIVE_BYTES:
                    raise ValueError("Runtime archive exceeds size limit")
                digest.update(chunk)
                output.write(chunk)
            if digest.hexdigest() != expected_sha256:
                raise ValueError("Runtime archive SHA-256 mismatch")
        os.replace(temporary, destination)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--opencode-source-dir", type=Path)
    args = parser.parse_args()
    manifest = json.loads(args.manifest.read_text())
    source = manifest.get("openCodeSource")
    if source not in (None, OPEN_CODE_SOURCE):
        parser.error("Unsupported Play OpenCode source")
    if (source is not None) != (args.opencode_source_dir is not None):
        parser.error("Play OpenCode source archives must be supplied exactly when the manifest requires them")
    if source is not None:
        # Never silently substitute an upstream release or an old staged archive for the
        # reviewed Play build. Check both inputs before fetching or updating Alpine.
        for abi in ABIS:
            arch = manifest["architectures"][abi]
            archive = args.opencode_source_dir / OPEN_CODE_ARCHIVES[abi]
            if not archive.is_file():
                parser.error(f"Missing Play OpenCode source archive for {abi}")
            opencode = args.output_dir / "play-runtime" / abi / "opencode.tgz"
            write_verified_from(lambda: archive.open("rb"), arch["openCodeSha256"], opencode)
    for abi in ABIS:
        arch = manifest["architectures"][abi]
        destination = args.output_dir / "play-runtime" / abi / "alpine.tgz"
        write_verified(arch["alpineUrl"], arch["alpineSha256"], destination)
        # aapt transforms .gz assets into a different name and payload; remove the old generated
        # name when reusing a build directory so it cannot inflate or confuse the final bundle.
        destination.with_name("alpine.tar.gz").unlink(missing_ok=True)
        opencode = args.output_dir / "play-runtime" / abi / "opencode.tgz"
        if source is None:
            write_verified(arch["openCodeUrl"], arch["openCodeSha256"], opencode)
        print(f"Verified Play runtime asset: {abi}")


if __name__ == "__main__":
    main()
