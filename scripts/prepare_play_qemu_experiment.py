#!/usr/bin/env python3
"""Prepare the pinned QEMU package payload for Play packaging and diagnostics."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tarfile
import tempfile
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'runtime_tools'))
from termux_assets import load_data_tar_bytes_from_deb  # noqa: E402

BASE = 'https://packages.termux.dev/apt/termux-main/'
# Listed by termux/termux-tools. Only try this static mirror on an unavailable
# primary package; neither source can override the exact checked-in digest.
FALLBACK_BASE = 'https://mirrors.sau.edu.cn/termux/apt/termux-main/'
PREFIX = 'data/data/com.termux/files/usr/'
NAME = re.compile(r'^[A-Za-z0-9_.+@-]+$')


def extract_runtime(archive, root, links):
    (root / 'lib').mkdir(parents=True, exist_ok=True)
    for member in archive:
        path = member.name.removeprefix('./')
        if not path.startswith(PREFIX):
            continue
        rel = path[len(PREFIX):]
        if rel == 'bin/qemu-x86_64' and member.isfile():
            target = root / 'qemu-x86_64'
        elif rel.startswith('lib/') and NAME.fullmatch(rel[4:]) and '.so' in rel[4:]:
            target = root / 'lib' / rel[4:]
            if member.issym() or member.islnk():
                links[rel[4:]] = member.linkname
                continue
            if not member.isfile():
                continue
        else:
            continue
        if member.size > 128 * 1024 * 1024:
            raise ValueError('Research file exceeds size limit')
        data = archive.extractfile(member).read()
        if target.exists() and target.read_bytes() != data:
            raise ValueError(f'Conflicting research payload: {target.name}')
        target.write_bytes(data)


def materialize_links(root, links):
    for name in links:
        current = name
        seen = set()
        while current in links:
            if current in seen:
                raise ValueError('Cyclic library link')
            seen.add(current)
            target = links[current]
            if not NAME.fullmatch(target) or target in ('.', '..'):
                raise ValueError('Unsafe library link')
            current = target
        source = root / 'lib' / current
        if not source.is_file():
            raise ValueError(f'Missing library link target: {current}')
        dest = root / 'lib' / name
        if dest.exists() and dest.read_bytes() != source.read_bytes():
            raise ValueError(f'Conflicting library link: {name}')
        shutil.copyfile(source, dest)


class Redirects(HTTPRedirectHandler):
    def __init__(self, base):
        self.host = urlsplit(base).hostname

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urlsplit(newurl)
        if (parsed.scheme != 'https' or parsed.hostname != self.host
                or parsed.port not in (None, 443) or parsed.username or parsed.password):
            raise ValueError('Unexpected package redirect')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def read_package(name, base):
    with build_opener(Redirects(base)).open(base + name, timeout=60) as response:
        return response.read(128 * 1024 * 1024 + 1)


def fetch_package_bytes(name):
    try:
        return read_package(name, BASE)
    except HTTPError as error:
        if error.code not in (404, 410, 429) and not 500 <= error.code <= 599:
            raise
    except (URLError, TimeoutError):
        pass
    return read_package(name, FALLBACK_BASE)

def download_package(entry, cache=None):
    name, digest = entry['filename'], entry['sha256']
    if not re.fullmatch(r'pool/main/[A-Za-z0-9_./+:-]+\.deb', name) or '..' in name.split('/'):
        raise ValueError('Unsafe package path')
    if not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise ValueError('Invalid package hash')
    cached = cache / (digest + '.deb') if cache is not None else None
    if cached and cached.is_file() and cached.stat().st_size <= 128 * 1024 * 1024:
        data = cached.read_bytes()
        if len(data) <= 128 * 1024 * 1024 and hashlib.sha256(data).hexdigest() == digest:
            return data
    data = fetch_package_bytes(name)
    if len(data) > 128 * 1024 * 1024 or hashlib.sha256(data).hexdigest() != digest:
        raise ValueError('Package integrity failure')
    if cached:
        cache.mkdir(parents=True, exist_ok=True)
        temp = None
        try:
            with tempfile.NamedTemporaryFile(dir=cache, delete=False) as file:
                temp = Path(file.name)
                file.write(data)
            os.replace(temp, cached)
        finally:
            if temp is not None:
                temp.unlink(missing_ok=True)
    return data


def prepare(lock, output, cache=None):
    if lock.get('architecture') != 'x86_64':
        raise ValueError('This experiment is limited to x86_64')
    packages = lock['packages']
    if len({p['name'] for p in packages}) != len(packages):
        raise ValueError('Duplicate package')
    with ThreadPoolExecutor(max_workers=6) as pool:
        payloads = list(pool.map(lambda entry: download_package(entry, cache), packages))
    if output.exists():
        raise ValueError('Research output already exists; choose a new directory')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        staging = Path(tmp) / 'payload'
        staging.mkdir()
        links = {}
        for payload in payloads:
            data, name = load_data_tar_bytes_from_deb(payload)
            with tarfile.open(fileobj=io.BytesIO(data), mode='r:*') as archive:
                extract_runtime(archive, staging, links)
        materialize_links(staging, links)
        if not (staging / 'qemu-x86_64').is_file():
            raise ValueError('QEMU executable missing')
        os.rename(staging, output)
    print(f'Prepared pinned QEMU package payload at {output}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lock', type=Path, default=ROOT / 'runtime_tools/play-qemu-experiment.lock.json')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--cache-dir', type=Path)
    args = parser.parse_args()
    prepare(json.loads(args.lock.read_text()), args.output, args.cache_dir)


if __name__ == '__main__':
    main()
