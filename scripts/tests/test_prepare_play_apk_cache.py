import hashlib
import base64
import importlib.util
import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request

path = Path(__file__).resolve().parents[1] / 'prepare_play_apk_cache.py'
spec = importlib.util.spec_from_file_location('prepare_play_apk_cache', path)
try:
    cache = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(cache)
except FileNotFoundError:
    cache = None

PRIMARY_URL = 'https://dl-cdn.alpinelinux.org/alpine/v3.24/main/x86_64/libffi-3.8.1-r0.apk'
MIRROR_URL = 'https://mirrors.edge.kernel.org/alpine/v3.24/main/x86_64/libffi-3.8.1-r0.apk'
CACHE_NAME = 'libffi-3.8.1-r0.c69b6272.apk'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def package_entry(payload, url=PRIMARY_URL):
    return {'url': url, 'cacheName': CACHE_NAME, 'sha256': sha(payload)}


class PreparePlayApkCacheTest(unittest.TestCase):
    def test_transient_not_found_is_retried_before_building_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            def opener(url):
                attempts.append(url)
                if len(attempts) == 1:
                    raise HTTPError(url, 404, 'Not Found', {}, None)
                return io.BytesIO(b'package')
            entry = {'url': 'https://dl-cdn.alpinelinux.org/p.apk',
                     'cacheName': 'p-1.12345678.apk', 'sha256': sha(b'package')}
            with patch('time.sleep'):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            with tarfile.open(root / 'cache.tgz', 'r:gz') as archive:
                self.assertEqual(b'package', archive.extractfile(entry['cacheName']).read())
            self.assertEqual(2, len(attempts))

    def test_persistent_not_found_identifies_the_package(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            entry = {'url': 'https://dl-cdn.alpinelinux.org/p.apk',
                     'cacheName': 'p-1.12345678.apk', 'sha256': sha(b'package')}
            def opener(url):
                raise HTTPError(url, 404, 'Not Found', {}, None)
            with patch('time.sleep'), self.assertRaisesRegex(Exception, 'p-1.12345678.apk'):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)

    def test_forbidden_response_fails_without_retry_or_fallback(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            entry = package_entry(b'package')
            def opener(url):
                attempts.append(url)
                raise HTTPError(url, 403, 'Forbidden', {}, None)
            with patch('time.sleep'), self.assertRaisesRegex(RuntimeError, CACHE_NAME):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            self.assertEqual([PRIMARY_URL], attempts)

    def test_falls_back_to_official_kernel_mirror_after_cdn_unavailable(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            package = b'from the official mirror'
            entry = package_entry(package)
            def opener(url):
                attempts.append(url)
                if url == PRIMARY_URL:
                    raise HTTPError(url, 404, 'Not Found', {}, None)
                if url == MIRROR_URL:
                    return io.BytesIO(package)
                raise AssertionError(f'unexpected package URL: {url}')
            with patch('time.sleep'):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            self.assertEqual([PRIMARY_URL] * cache.PRIMARY_ATTEMPTS + [MIRROR_URL], attempts)
            self.assertEqual(MIRROR_URL, cache.fallback_url(PRIMARY_URL))
            with tarfile.open(root / 'cache.tgz', 'r:gz') as archive:
                self.assertEqual(package, archive.extractfile(CACHE_NAME).read())

    def test_fallback_hash_mismatch_is_rejected_immediately(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            entry = package_entry(b'expected package')
            def opener(url):
                attempts.append(url)
                if url == PRIMARY_URL:
                    raise HTTPError(url, 404, 'Not Found', {}, None)
                return io.BytesIO(b'corrupted package')
            with patch('time.sleep'), self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            self.assertEqual([PRIMARY_URL] * cache.PRIMARY_ATTEMPTS + [MIRROR_URL], attempts)
            self.assertFalse((root / 'downloads' / CACHE_NAME).exists())
            self.assertFalse((root / 'cache.tgz').exists())

    def test_cdn_hash_mismatch_does_not_trigger_fallback(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            entry = package_entry(b'expected package')
            def opener(url):
                attempts.append(url)
                return io.BytesIO(b'corrupted package')
            with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            self.assertEqual([PRIMARY_URL], attempts)

    def test_mirror_retries_and_total_network_attempts_are_bounded(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            attempts = []
            entry = package_entry(b'package')
            def opener(url):
                attempts.append(url)
                raise HTTPError(url, 404, 'Not Found', {}, None)
            with patch('time.sleep'), self.assertRaisesRegex(RuntimeError, CACHE_NAME):
                cache.build_cache({'indexes': [], 'packages': [entry]}, root, root / 'downloads',
                                  root / 'cache.tgz', opener=opener)
            self.assertEqual([PRIMARY_URL] * cache.PRIMARY_ATTEMPTS +
                             [MIRROR_URL] * cache.FALLBACK_ATTEMPTS, attempts)

    def test_rejects_disallowed_lock_urls_and_redirect_hosts(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = b'package'
            for url in (MIRROR_URL, PRIMARY_URL.replace('https://', 'http://', 1)):
                entry = package_entry(payload, url=url)
                with self.subTest(url=url), self.assertRaises(ValueError):
                    cache.download_package(entry, root, lambda _: io.BytesIO(payload))
            primary = Request(PRIMARY_URL)
            primary_redirects = cache.HttpsRedirectsOnly({cache.PRIMARY_HOST})
            for target in ('https://evil.example/alpine/x.apk',
                           PRIMARY_URL.replace('https://', 'http://', 1), MIRROR_URL):
                with self.subTest(target=target), self.assertRaises(ValueError):
                    primary_redirects.redirect_request(primary, None, 302, 'Found', {}, target)
            mirror_redirects = cache.HttpsRedirectsOnly({cache.FALLBACK_HOST})
            with self.assertRaises(ValueError):
                mirror_redirects.redirect_request(primary, None, 302, 'Found', {}, PRIMARY_URL)
            self.assertIsNone(cache.fallback_url(
                'https://dl-cdn.alpinelinux.org/alpine/../outside.apk'))

    def test_package_metadata_must_match_the_pinned_repository_index(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            index = root / 'index.tar.gz'
            digest = b'\x12\x34\x56\x78' + b'\0' * 16
            data = ('C:Q1' + base64.b64encode(digest).decode() + '\nP:bash\nV:5-r0\n'
                    'L:GPL-3.0-or-later\no:bash\nc:' + 'a' * 40 + '\n\n').encode()
            with tarfile.open(index, 'w:gz') as tar:
                info = tarfile.TarInfo('APKINDEX')
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
            lock = {'indexes': [{'file': 'index.tar.gz', 'repository': 'main', 'sha256': sha(index.read_bytes())}],
                    'packages': [{'package': 'bash', 'version': '5-r0', 'repository': 'main',
                                  'origin': 'bash', 'license': 'GPL-3.0-or-later', 'aportsCommit': 'a' * 40,
                                  'cacheName': 'bash-5-r0.12345678.apk', 'sha256': 'b' * 64,
                                  'url': 'https://dl-cdn.alpinelinux.org/alpine/v3.24/main/aarch64/bash-5-r0.apk'}]}
            cache.verify_package_inventory(lock, root, 'aarch64', '3.24')
            lock['packages'][0]['license'] = 'MIT'
            with self.assertRaises(ValueError):
                cache.verify_package_inventory(lock, root, 'aarch64', '3.24')

    def test_base_inventory_must_match_the_pinned_rootfs(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / 'alpine.tgz'
            data = b'P:apk-tools\nV:3-r0\no:apk-tools\nL:GPL-2.0-only\nc:' + b'a' * 40 + b'\n\n'
            with tarfile.open(archive, 'w:gz') as tar:
                info = tarfile.TarInfo('./lib/apk/db/installed')
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
            expected = [{'abi': 'arm64-v8a', 'name': 'apk-tools', 'version': '3-r0', 'origin': 'apk-tools',
                         'license': 'GPL-2.0-only', 'aportsCommit': 'a' * 40, 'repository': 'main'}]
            cache.verify_base_inventory(expected, 'arm64-v8a', archive)
            expected[0]['version'] = 'wrong'
            with self.assertRaises(ValueError):
                cache.verify_base_inventory(expected, 'arm64-v8a', archive)

    def test_signed_index_and_verified_package_make_deterministic_flat_archive(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'index.gz').write_bytes(b'signed index')
            lock = {'indexes': [{'file': 'index.gz', 'cacheName': 'APKINDEX.1234.tar.gz',
                                 'sha256': sha(b'signed index')}],
                    'packages': [{'url': 'https://dl-cdn.alpinelinux.org/p.apk',
                                  'cacheName': 'p-1.12345678.apk', 'sha256': sha(b'package')}]}
            def opener(_):
                return io.BytesIO(b'package')
            out = root / 'cache.tgz'
            cache.build_cache(lock, root, root / 'downloads', out, opener=opener)
            first = out.read_bytes()
            with tarfile.open(out, 'r:gz') as archive:
                self.assertEqual(['APKINDEX.1234.tar.gz', 'p-1.12345678.apk'], archive.getnames())
                self.assertEqual(b'package', archive.extractfile('p-1.12345678.apk').read())
            cache.build_cache(lock, root, root / 'downloads', out, opener=opener)
            self.assertEqual(first, out.read_bytes())

    def test_bad_hash_does_not_replace_existing_archive(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            out = root / 'cache.tgz'
            out.write_bytes(b'previous')
            lock = {'indexes': [], 'packages': [{'url': 'https://dl-cdn.alpinelinux.org/p.apk',
                    'cacheName': 'p-1.12345678.apk', 'sha256': sha(b'expected')}]}
            with self.assertRaises(ValueError):
                cache.build_cache(lock, root, root / 'downloads', out, opener=lambda _: io.BytesIO(b'wrong'))
            self.assertEqual(b'previous', out.read_bytes())

    def test_rejects_paths_and_duplicate_names(self):
        self.assertIsNotNone(cache, 'offline APK cache builder is required')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for names in (['../escape.apk'], ['same.apk', 'same.apk']):
                lock = {'indexes': [], 'packages': [{'url': 'https://dl-cdn.alpinelinux.org/p.apk',
                        'cacheName': name, 'sha256': sha(b'package')} for name in names]}
                with self.subTest(names=names), self.assertRaises(ValueError):
                    cache.build_cache(lock, root, root / 'downloads', root / 'cache.tgz', opener=lambda _: io.BytesIO(b'package'))

if __name__ == '__main__':
    unittest.main()
