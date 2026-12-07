import importlib.util
import hashlib
import io
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import call, patch
from urllib.error import HTTPError
from urllib.request import Request

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('experiment', ROOT / 'scripts/prepare_play_qemu_experiment.py')
experiment = importlib.util.module_from_spec(spec)
spec.loader.exec_module(experiment)


class QemuExperimentExtractionTest(unittest.TestCase):
    def test_cached_package_is_hash_verified_before_reuse(self):
        with tempfile.TemporaryDirectory() as tmp:
            payload = b'authenticated package bytes'
            digest = hashlib.sha256(payload).hexdigest()
            cache = Path(tmp)
            (cache / (digest + '.deb')).write_bytes(b'corrupted cache')
            entry = {'filename': 'pool/main/s/sample/sample.deb', 'sha256': digest}
            with patch.object(experiment, 'build_opener') as builder:
                builder.return_value.open.return_value = io.BytesIO(payload)
                result = experiment.download_package(entry, cache)
            self.assertEqual(payload, result)
            self.assertEqual(payload, (cache / (digest + '.deb')).read_bytes())

    def test_rejects_mismatched_package_before_creating_payload(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / 'payload'
            lock = {'architecture': 'x86_64', 'packages': [
                {'name': 'sample', 'filename': 'pool/main/s/sample/sample.deb', 'sha256': '0' * 64},
            ]}
            with patch.object(experiment, 'build_opener') as builder:
                builder.return_value.open.return_value = io.BytesIO(b'untrusted data')
                with self.assertRaises(ValueError):
                    experiment.prepare(lock, output)
            self.assertFalse(output.exists())

    def test_missing_primary_uses_only_listed_mirror_and_pinned_hash(self):
        payload = b'archive at the mirror'
        entry = {'filename': 'pool/main/s/sample/sample.deb',
                 'sha256': hashlib.sha256(payload).hexdigest()}
        uri = experiment.BASE + entry['filename']
        with patch.object(experiment, 'read_package', side_effect=[
                HTTPError(uri, 404, 'not found', {}, None), payload]) as fetch:
            self.assertEqual(payload, experiment.download_package(entry))
        self.assertEqual([
            call(entry['filename'], experiment.BASE),
            call(entry['filename'], experiment.FALLBACK_BASE),
        ], fetch.call_args_list)

    def test_bad_bytes_are_not_cached_or_retried(self):
        entry = {'filename': 'pool/main/s/sample/sample.deb', 'sha256': '0' * 64}
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(experiment, 'read_package', return_value=b'wrong') as fetch:
                with self.assertRaisesRegex(ValueError, 'integrity failure'):
                    experiment.download_package(entry, Path(tmp))
            fetch.assert_called_once_with(entry['filename'], experiment.BASE)
            self.assertEqual([], list(Path(tmp).iterdir()))

    def test_mirror_redirects_remain_https_and_same_host(self):
        request = Request(experiment.FALLBACK_BASE + 'sample.deb')
        policy = experiment.Redirects(experiment.FALLBACK_BASE)
        for url in (experiment.BASE + 'sample.deb', 'http://mirrors.sau.edu.cn/sample.deb',
                    'https://mirrors.sau.edu.cn:444/sample.deb',
                    'https://user@mirrors.sau.edu.cn/sample.deb'):
            with self.subTest(url=url), self.assertRaisesRegex(ValueError, 'Unexpected package redirect'):
                policy.redirect_request(request, None, 302, '', {}, url)
        good = 'https://mirrors.sau.edu.cn/termux/other.deb'
        self.assertEqual(good, policy.redirect_request(request, None, 302, '', {}, good).full_url)

    def test_extracts_only_runtime_files_and_flattens_library_links(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            data = io.BytesIO()
            with tarfile.open(fileobj=data, mode='w') as archive:
                for name, contents in [('data/data/com.termux/files/usr/bin/qemu-x86_64', b'executable'),
                                       ('data/data/com.termux/files/usr/lib/libdemo.so.1.2', b'library'),
                                       ('etc/unwanted', b'ignore')]:
                    entry = tarfile.TarInfo(name)
                    entry.size = len(contents)
                    archive.addfile(entry, io.BytesIO(contents))
                entry = tarfile.TarInfo('data/data/com.termux/files/usr/lib/libdemo.so.1')
                entry.type = tarfile.SYMTYPE
                entry.linkname = 'libdemo.so.1.2'
                archive.addfile(entry)
            data.seek(0)
            links = {}
            with tarfile.open(fileobj=data) as archive:
                experiment.extract_runtime(archive, base, links)
            experiment.materialize_links(base, links)
            self.assertEqual(b'executable', (base / 'qemu-x86_64').read_bytes())
            self.assertEqual(b'library', (base / 'lib/libdemo.so.1').read_bytes())
            self.assertFalse((base / 'etc/unwanted').exists())

    def test_rejects_library_link_that_escapes_runtime_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                experiment.materialize_links(Path(tmp), {'libbad.so': '../../outside'})


if __name__ == '__main__':
    unittest.main()
