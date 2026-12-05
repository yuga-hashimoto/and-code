#!/usr/bin/env python3
"""Collect pinned OpenCode build sources locally, not a complete license offer."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import gzip
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

ROOT = Path(__file__).resolve().parents[1]
LOCK = Path("runtime_tools/play-opencode/source-lock.json")
SOURCE_HOST = "codeload.github.com"
MAX_SOURCE_BYTES = 1024**3
REPOS = {
    "opencode": "anomalyco/opencode",
    "models": "anomalyco/models.dev",
    "bun": "oven-sh/bun",
}
RECIPES = (
    "scripts/build_play_opencode_candidate.sh",
    "scripts/verify_play_opencode_rebuild.sh",
    "runtime_tools/play-opencode/loopback-tls.patch",
    "runtime_tools/play-opencode/canonical-json.ts",
    "runtime_tools/play-opencode/canonical-json.test.ts",
    "runtime_tools/play-opencode/model-snapshot.ts",
    "runtime_tools/play-opencode/ci-sha256.txt",
    "runtime_tools/play-opencode/README.md",
)
BUNDLE_NOTE = """Local Play OpenCode source evidence. Do not treat as a release or license offer.
Upstream snapshots are pinned; see source-lock.json. recipes/ contains the
actual Play TLS patch, dependency-locked build recipe and CI executable hashes.
Exact prebuilt Bun stub build inputs, dependency source/attribution, JavaScriptCore
relink instructions and a corresponding-source distribution method still need review.
Other Play libraries, Linux packages and rootfs are outside this source bundle.
"""


def validate_url(url):
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or parsed.hostname != SOURCE_HOST or parsed.username or parsed.password or
            parsed.port not in (None, 443) or parsed.query or parsed.fragment):
        raise ValueError("Unexpected source host or non-HTTPS URL")


class SourceRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        validate_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1024 * 1024):
            result.update(chunk)
    return result.hexdigest()


def download(url, target, expected, opener):
    validate_url(url)
    observed = hashlib.sha256()
    count = 0
    with opener(url, timeout=90) as source, target.open("xb") as output:
        while chunk := source.read(1024 * 1024):
            count += len(chunk)
            if count > MAX_SOURCE_BYTES:
                raise ValueError(f"Source exceeds size limit: {target.name}")
            observed.update(chunk)
            output.write(chunk)
    if observed.hexdigest() != expected:
        raise ValueError(f"Source SHA-256 mismatch: {target.name}")


def export_webkit(pin, repo, temporary, target):
    if repo is None:
        repo = temporary / "webkit.git"
        subprocess.run(["git", "init", "--bare", "--quiet", repo], check=True, timeout=60)
        subprocess.run(
            ["git", "-C", repo, "-c", "transfer.fsckObjects=true", "fetch", "--depth=1", "--no-tags",
             "https://github.com/oven-sh/WebKit.git", pin["commit"]],
            check=True, timeout=900,
        )
    git = ["git", "-C", repo]
    observed = subprocess.check_output(git + ["rev-parse", pin["commit"] + "^{tree}"], text=True, timeout=30).strip()
    if observed != pin["tree"]:
        raise ValueError("WebKit tree does not match the pinned commit")
    subprocess.run(git + ["fsck", "--strict", "--no-dangling", pin["commit"]], check=True, timeout=300)
    # codeload can refuse archives for this large fork; stream the verified Git tree instead.
    with target.open("xb") as raw:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=1) as compressed:
            with subprocess.Popen(
                git + ["-c", "tar.umask=0022", "archive", "--format=tar",
                       f"--prefix=WebKit-{pin['commit']}/", pin["commit"]],
                stdout=subprocess.PIPE,
            ) as archive:
                try:
                    shutil.copyfileobj(archive.stdout, compressed, 1024 * 1024)
                finally:
                    archive.stdout.close()
                if archive.wait(timeout=30):
                    raise ValueError("WebKit source archive failed")


def collect(root, output, source_dir=None, webkit_repo=None, opener=None):
    lock_path = root / LOCK
    lock = json.loads(lock_path.read_text())
    if lock.get("schemaVersion") != 1 or set(lock["snapshots"]) != set(REPOS):
        raise ValueError("Source lock does not pin the expected repositories")
    webkit = lock["webkit"]
    if webkit["repo"] != "oven-sh/WebKit" or any(
        not re.fullmatch(r"[a-f0-9]{40}", webkit[key]) for key in ("commit", "tree")
    ):
        raise ValueError("Invalid WebKit revision or tree")
    snapshots = lock["snapshots"]
    for component, item in snapshots.items():
        if item["repo"] != REPOS[component] or not re.fullmatch(r"[a-f0-9]{40}", item["commit"]):
            raise ValueError(f"Invalid source revision: {component}")
        if not re.fullmatch(r"[a-f0-9]{64}", item["sha256"]):
            raise ValueError(f"Invalid source digest: {component}")
    output = output.resolve()
    if output.exists():
        raise FileExistsError(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    opener = opener or build_opener(SourceRedirects()).open

    with tempfile.TemporaryDirectory(prefix=".play-opencode-src-", dir=output.parent) as work:
        staging = Path(work) / "bundle"
        (staging / "upstream").mkdir(parents=True)

        def stage(item):
            component, pin = item
            name = f"{component}.tar.gz"
            target = staging / "upstream" / name
            if source_dir is None:
                url = f"https://{SOURCE_HOST}/{pin['repo']}/tar.gz/{pin['commit']}"
                download(url, target, pin["sha256"], opener)
            else:
                source = source_dir / name
                if source.stat().st_size > MAX_SOURCE_BYTES:
                    raise ValueError(f"Source exceeds size limit: {name}")
                shutil.copyfile(source, target)
                if digest(target) != pin["sha256"]:
                    raise ValueError(f"Source SHA-256 mismatch: {name}")

        with ThreadPoolExecutor(max_workers=4) as pool:
            futures = [pool.submit(stage, item) for item in snapshots.items()]
            futures.append(pool.submit(export_webkit, webkit, webkit_repo, Path(work), staging / "upstream/webkit.tar.gz"))
            for future in futures:
                future.result()
        for recipe in RECIPES:
            path = staging / "recipes" / recipe
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(root / recipe, path)
        shutil.copyfile(lock_path, staging / "source-lock.json")
        (staging / "README.txt").write_text(BUNDLE_NOTE)
        sums = [
            f"{digest(path)}  {path.relative_to(staging).as_posix()}"
            for path in sorted(staging.rglob("*")) if path.is_file()
        ]
        (staging / "SHA256SUMS").write_text("\n".join(sums) + "\n")
        staging.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--source-dir", type=Path, help="use three previously fetched, hash-verified tarballs")
    parser.add_argument("--webkit-repo", type=Path, help="use a previously fetched copy of the exact WebKit commit")
    args = parser.parse_args()
    collect(ROOT, args.output, args.source_dir, args.webkit_repo)
    print(f"Local Play OpenCode source evidence: {args.output}")


if __name__ == "__main__":
    main()
