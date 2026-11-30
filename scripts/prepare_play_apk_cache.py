#!/usr/bin/env python3
"""Build verified, deterministic Alpine package caches for the Play flavor."""
from concurrent.futures import ThreadPoolExecutor
import argparse
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import tarfile
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener

MAX_ITEM_BYTES = 128 * 1024 * 1024
SAFE_NAME = re.compile(r'^[A-Za-z0-9_+@.-]+$')
PRIMARY_HOST = 'dl-cdn.alpinelinux.org'
FALLBACK_HOST = 'mirrors.edge.kernel.org'
FALLBACK_PATH_PREFIX = '/alpine/'
PRIMARY_ATTEMPTS = 3
FALLBACK_ATTEMPTS = 2


def validate_https_destination(url, allowed_hosts, description):
    parsed = urlsplit(url)
    if (parsed.scheme != 'https' or parsed.hostname not in allowed_hosts or
            parsed.username or parsed.password):
        raise ValueError(f'{description} must use HTTPS on an allowed Alpine host')
    return parsed


class HttpsRedirectsOnly(HTTPRedirectHandler):
    def __init__(self, allowed_hosts):
        super().__init__()
        self.allowed_hosts = frozenset(allowed_hosts)

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        validate_https_destination(newurl, self.allowed_hosts, 'Redirect target')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


class AlpineRedirectsOnly(HttpsRedirectsOnly):
    def __init__(self):
        super().__init__({PRIMARY_HOST})


def validate_url(url):
    parsed = urlsplit(url)
    if parsed.scheme != 'https' or parsed.hostname != PRIMARY_HOST or parsed.username or parsed.password:
        raise ValueError('Package URL must use the official Alpine HTTPS CDN')
    return parsed


def fallback_url(primary_url):
    """Return the pinned Linux Kernel Archives mirror URL for a validated CDN path."""
    parsed = validate_url(primary_url)
    path = parsed.path
    if (not path.startswith(FALLBACK_PATH_PREFIX) or parsed.query or parsed.fragment or
            '..' in path.split('/') or '\\' in path or '//' in path):
        return None
    mirror = f'https://{FALLBACK_HOST}{path}'
    validate_https_destination(mirror, {FALLBACK_HOST}, 'Mirror package URL')
    return mirror


def validate_name(name):
    if not SAFE_NAME.fullmatch(name) or name in ('.', '..') or '..' in name:
        raise ValueError('Invalid cache file name')


def verified_file(path, digest):
    return path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == digest


def verify_base_inventory(expected, abi, archive):
    with tarfile.open(archive, 'r:gz') as tar:
        installed = tar.extractfile('./lib/apk/db/installed').read().decode('utf-8')
    actual = []
    for paragraph in installed.split('\n\n'):
        fields = dict(line.split(':', 1) for line in paragraph.splitlines() if len(line) > 2 and line[1] == ':')
        if fields:
            actual.append((fields['P'], fields['V'], fields.get('o', fields['P']),
                           fields.get('L', 'unknown'), fields.get('c', '')))
    recorded = [(item['name'], item['version'], item['origin'], item['license'], item['aportsCommit'])
                for item in expected if item['abi'] == abi and item['repository'] == 'main']
    if sorted(actual) != sorted(recorded):
        raise ValueError(f'Alpine base package inventory does not match {abi} rootfs')


def verify_package_inventory(lock, index_dir, arch, branch):
    packages = {}
    for entry in lock['indexes']:
        validate_name(entry['file'])
        path = index_dir / entry['file']
        if not verified_file(path, entry['sha256']):
            raise ValueError(f'Signed Alpine index hash mismatch: {entry["file"]}')
        with tarfile.open(path, 'r:gz') as archive:
            data = archive.extractfile('APKINDEX').read().decode('utf-8')
        for paragraph in data.split('\n\n'):
            fields = dict(line.split(':', 1) for line in paragraph.splitlines() if len(line) > 2 and line[1] == ':')
            if all(key in fields for key in ('P', 'V', 'C')):
                packages[(entry['repository'], fields['P'], fields['V'])] = fields
    for entry in lock['packages']:
        key = (entry['repository'], entry['package'], entry['version'])
        fields = packages.get(key)
        if fields is None or not fields['C'].startswith('Q1'):
            raise ValueError(f'Package not present in signed index: {key}')
        checksum = base64.b64decode(fields['C'][2:], validate=True).hex()[:8]
        name = f'{entry["package"]}-{entry["version"]}'
        expected_path = f'/alpine/v{branch}/{entry["repository"]}/{arch}/{name}.apk'
        if (entry['cacheName'] != f'{name}.{checksum}.apk' or
                urlsplit(entry['url']).path != expected_path or
                entry['origin'] != fields.get('o', fields['P']) or
                entry['license'] != fields.get('L', 'unknown') or
                entry['aportsCommit'] != fields.get('c', '')):
            raise ValueError(f'Package metadata differs from signed index: {key}')


def retryable_download_error(error):
    return not isinstance(error, HTTPError) or error.code in (404, 429) or error.code >= 500


def download_attempt(url, name, digest, target, opener):
    temp = None
    try:
        with opener(url) as source, tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
            temp = Path(output.name)
            sha = hashlib.sha256()
            size = 0
            while True:
                chunk = source.read(1024 * 1024)
                if not chunk:
                    break
                size += len(chunk)
                if size > MAX_ITEM_BYTES:
                    raise ValueError('Alpine package exceeds size limit')
                sha.update(chunk)
                output.write(chunk)
            if sha.hexdigest() != digest:
                raise ValueError(f'SHA-256 mismatch for {name}')
        os.replace(temp, target)
        return target
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)


def download_package(entry, directory, opener, fallback_opener=None):
    url, name, digest = entry['url'], entry['cacheName'], entry['sha256']
    validate_url(url)
    target = directory / name
    if verified_file(target, digest):
        return target
    fallback_opener = fallback_opener or opener
    sources = [(url, opener, PRIMARY_ATTEMPTS)]
    mirror = fallback_url(url)
    if mirror is not None:
        sources.append((mirror, fallback_opener, FALLBACK_ATTEMPTS))
    last_error = None
    for source, source_opener, attempts in sources:
        for attempt in range(attempts):
            try:
                return download_attempt(source, name, digest, target, source_opener)
            except (HTTPError, URLError, TimeoutError) as error:
                last_error = error
                if isinstance(error, HTTPError):
                    error.close()
                if not retryable_download_error(error):
                    raise RuntimeError(f'Failed to download Alpine package {name}: {error}') from error
                if attempt == attempts - 1:
                    break
                time.sleep(0.5 * (2 ** attempt))
    raise RuntimeError(f'Failed to download Alpine package {name}: {last_error}') from last_error


def build_cache(lock, index_dir, download_dir, output, opener=None, fallback_opener=None):
    indexes, packages = lock['indexes'], lock['packages']
    items = indexes + packages
    names = [entry['cacheName'] for entry in items]
    for name in names:
        validate_name(name)
    if len(names) != len(set(names)):
        raise ValueError('Duplicate cache file name')
    for entry in items:
        if not re.fullmatch(r'[0-9a-f]{64}', entry['sha256']):
            raise ValueError('Invalid SHA-256')
    files = {}
    for entry in indexes:
        validate_name(entry['file'])
        path = index_dir / entry['file']
        if not verified_file(path, entry['sha256']):
            raise ValueError(f'Signed Alpine index hash mismatch: {entry["file"]}')
        files[entry['cacheName']] = path
    download_dir.mkdir(parents=True, exist_ok=True)
    if opener is None:
        network = build_opener(AlpineRedirectsOnly())
        opener = lambda url: network.open(url, timeout=30)
        if fallback_opener is None:
            mirror_network = build_opener(HttpsRedirectsOnly({FALLBACK_HOST}))
            fallback_opener = lambda url: mirror_network.open(url, timeout=30)
    elif fallback_opener is None:
        fallback_opener = opener
    with ThreadPoolExecutor(max_workers=8) as pool:
        paths = list(pool.map(lambda entry: download_package(entry, download_dir, opener, fallback_opener), packages))
    files.update((entry['cacheName'], path) for entry, path in zip(packages, paths))
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = None
    try:
        with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as raw:
            temp = Path(raw.name)
            with gzip.GzipFile(filename='', mode='wb', fileobj=raw, mtime=0, compresslevel=1) as gz:
                with tarfile.open(fileobj=gz, mode='w') as archive:
                    for name, path in sorted(files.items()):
                        info = tarfile.TarInfo(name)
                        info.size = path.stat().st_size
                        info.mode = 0o600
                        info.mtime = 0
                        with path.open('rb') as source:
                            archive.addfile(info, source)
        os.replace(temp, output)
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)
    return hashlib.sha256(output.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lock', type=Path, required=True)
    parser.add_argument('--indexes', type=Path, required=True)
    parser.add_argument('--base-assets', type=Path, required=True)
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--cache-dir', type=Path, required=True)
    args = parser.parse_args()
    lock = json.loads(args.lock.read_text())
    result = {}
    for abi in ('arm64-v8a', 'x86_64'):
        verify_base_inventory(lock['basePackages'], abi, args.base_assets / 'play-runtime' / abi / 'alpine.tgz')
        arch = 'aarch64' if abi == 'arm64-v8a' else 'x86_64'
        branch = '.'.join(lock['alpineRelease'].split('.')[:2])
        verify_package_inventory(lock['architectures'][abi], args.indexes, arch, branch)
        output = args.output_dir / 'play-runtime' / abi / 'apk-cache.tgz'
        result[abi] = build_cache(lock['architectures'][abi], args.indexes, args.cache_dir / abi, output)
        print(f'Verified Play Alpine package cache: {abi}')
    metadata = args.output_dir / 'play-runtime' / 'apk-cache-hashes.json'
    metadata.write_text(json.dumps(result, sort_keys=True) + '\n')


if __name__ == '__main__':
    main()
