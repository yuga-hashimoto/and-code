import contextlib
import gzip
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import types
import unittest
from unittest import mock
import warnings
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location(
    'check_play_native_sources',
    ROOT / 'scripts/check_play_native_sources.py',
)
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def tar_gz(members):
    buffer = io.BytesIO()
    with gzip.GzipFile(filename='', mode='wb', fileobj=buffer, mtime=0, compresslevel=1) as gz:
        with tarfile.open(fileobj=gz, mode='w') as archive:
            for info, payload in members:
                archive.addfile(info, io.BytesIO(payload) if payload is not None else None)
    return buffer.getvalue()


def tgz(files):
    entries = files.items() if isinstance(files, dict) else files
    members = []
    for name, payload in entries:
        info = tarfile.TarInfo(name)
        info.size = len(payload)
        info.mtime = 0
        info.mode = 0o600
        members.append((info, payload))
    return tar_gz(members)


def duplicate_link_tgz(payload):
    file_info = tarfile.TarInfo('opencode')
    file_info.size = len(payload)
    file_info.mtime = 0
    file_info.mode = 0o600
    link_info = tarfile.TarInfo('opencode')
    link_info.type = tarfile.SYMTYPE
    link_info.linkname = 'opencode-target'
    link_info.mtime = 0
    link_info.mode = 0o777
    return tar_gz([(file_info, payload), (link_info, None)])


def write_json(path, payload):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, indent=2, sort_keys=True) + '\n')


def write_apk(path, entries):
    path.parent.mkdir(parents=True, exist_ok=True)
    items = sorted(entries.items()) if isinstance(entries, dict) else list(entries)
    with warnings.catch_warnings():
        warnings.simplefilter('ignore', UserWarning)
        with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_STORED) as archive:
            for name, payload in items:
                archive.writestr(name, payload)


def build_apk_fixture(directory):
    root = Path(directory) / 'root'
    entries = {}
    native = b'\x7fELF' + b'\0' * 60
    executable = b'\x7fELF' + b'\1' * 80
    package = tgz({
        '.PKGINFO': b'pkgname = fake\npkgver = 1.0-r0\nlicense = MIT\n',
    })
    index = b'index-payload'
    package_name = 'fake-1.0-r0.apk'
    index_name = 'APKINDEX.deadbeef.tar.gz'
    cache = tgz({package_name: package, index_name: index})
    alpine = tgz({'lib/apk/db/installed': b''})
    opencode = tgz({'opencode': executable})
    lock = {
        'alpineRelease': '3.24.1',
        'basePackages': [],
        'architectures': {},
    }
    manifest = {
        'schemaVersion': 1,
        'runtimeVersion': 'test',
        'openCodeVersion': 'test',
        'alpineVersion': '3.24.1',
        'port': 4107,
        'architectures': {},
    }
    native_lock = {'schemaVersion': 1, 'nativeLibraries': {}, 'openCodeExecutables': {}}
    for abi in checker.ABIS:
        lock['architectures'][abi] = {
            'indexes': [{'cacheName': index_name, 'sha256': sha256(index)}],
            'packages': [{
                'cacheName': package_name,
                'package': 'fake',
                'version': '1.0-r0',
                'origin': 'fake',
                'license': 'MIT',
                'sha256': sha256(package),
            }],
        }
        manifest['architectures'][abi] = {
            'alpineUrl': 'https://example.invalid/alpine.tgz',
            'alpineSha256': sha256(alpine),
            'openCodeUrl': 'https://example.invalid/opencode.tgz',
            'openCodeSha256': sha256(opencode),
        }
        native_lock['nativeLibraries'][abi] = {
            'libfake.so': {
                'sha256': sha256(native),
                'generatedFrom': f'gen/{abi}/libfake.so',
            },
        }
        native_lock['openCodeExecutables'][abi] = {
            'sha256': sha256(executable),
            'archiveSha256': sha256(opencode),
            'generatedFrom': f'gen/{abi}/opencode.tgz',
        }
        generated_native = root / 'gen' / abi / 'libfake.so'
        generated_native.parent.mkdir(parents=True, exist_ok=True)
        generated_native.write_bytes(native)
        (root / 'gen' / abi / 'opencode.tgz').write_bytes(opencode)
        entries[f'lib/{abi}/libfake.so'] = native
        entries[f'assets/play-runtime/{abi}/alpine.tgz'] = alpine
        entries[f'assets/play-runtime/{abi}/opencode.tgz'] = opencode
        entries[f'assets/play-runtime/{abi}/apk-cache.tgz'] = cache
    entries['assets/local-runtime-manifest.json'] = json.dumps(manifest, sort_keys=True).encode()
    entries['assets/play-runtime/apk-cache-hashes.json'] = json.dumps({
        abi: sha256(cache) for abi in checker.ABIS
    }, sort_keys=True).encode()
    notice = b'test notice'
    entries['assets/legal/oss_licenses.md'] = notice
    for name in checker.LICENSE_ASSETS:
        entries[f'assets/legal/licenses/{name}'] = b''
    write_json(root / checker.CHECKED_IN_MANIFEST, manifest)
    write_json(root / checker.ALPINE_LOCK, lock)
    write_json(root / checker.NATIVE_LOCK, native_lock)
    notice_path = root / 'app/src/play/assets/legal/oss_licenses.md'
    notice_path.parent.mkdir(parents=True, exist_ok=True)
    notice_path.write_bytes(notice)
    apk = Path(directory) / 'app-play-debug.apk'
    write_apk(apk, entries)
    return types.SimpleNamespace(root=root, apk=apk, entries=entries, manifest=manifest,
                                 lock=lock, native_lock=native_lock, native=native,
                                 executable=executable, package=package, index=index,
                                 cache=cache, alpine=alpine, opencode=opencode,
                                 notice=notice, package_name=package_name,
                                 index_name=index_name)


def check_fixture(fixture, entries=None):
    if entries is not None:
        write_apk(fixture.apk, entries)
    errors = []
    with mock.patch.object(checker, 'COMMON_NATIVE', {'libfake.so'}):
        checker.check_apk(fixture.apk, [], errors, root=fixture.root)
    return errors


def deb(package_files):
    members = [
        ('debian-binary', b'2.0\n'),
        ('control.tar.gz', tgz({'control': b'Package: fake\n'})),
        ('data.tar.gz', tgz(package_files)),
    ]
    output = bytearray(b'!<arch>\n')
    for name, payload in members:
        output += f'{name:<16}{0:<12}{0:<6}{0:<6}{100644:<8}{len(payload):<10}`\n'.encode()
        output += payload
        if len(payload) % 2:
            output += b'\n'
    return bytes(output)


class PlayNativeSourceMapTest(unittest.TestCase):
    def test_checked_in_qemu_inventory_matches_lock_and_recipe_snapshot(self):
        errors = []
        rows, document = checker.load_qemu_inventory(errors)
        lock, commit, shipped = checker.check_qemu_inventory(rows, document, errors)
        self.assertEqual([], errors)
        self.assertEqual(
            {item['name'] for item in lock['packages']},
            {row['package'] for row in rows},
        )
        self.assertIsNotNone(commit)
        self.assertEqual(24, len(shipped))
        self.assertIn('libandqemu.so', shipped)

    def test_qemu_inventory_is_independent_of_the_default_deb_cache(self):
        errors = []
        rows, document = checker.load_qemu_inventory(errors)
        self.assertEqual([], errors)
        with tempfile.TemporaryDirectory() as directory:
            empty_cache = Path(directory) / 'play-qemu-downloads'
            empty_cache.mkdir()
            with mock.patch.object(checker, 'DEFAULT_QEMU_DEBS', empty_cache), \
                    mock.patch.object(
                        checker, 'load_qemu_deb_owners',
                        side_effect=AssertionError('inventory check must not inspect debs')):
                with contextlib.redirect_stdout(io.StringIO()):
                    lock, commit, shipped = checker.check_qemu_inventory(rows, document, errors)
        self.assertEqual([], errors)
        self.assertIsNotNone(lock)
        self.assertIsNotNone(commit)
        self.assertIn('libandqemu.so', shipped)

    def test_qemu_version_drift_is_rejected(self):
        errors = []
        rows, document = checker.load_qemu_inventory(errors)
        self.assertEqual([], errors)
        rows[0]['version'] = '0.0.0'
        with contextlib.redirect_stdout(io.StringIO()):
            checker.check_qemu_inventory(rows, document, errors)
        self.assertTrue(any('version mismatch' in error for error in errors))

    def test_notice_refuses_a_different_recipe_commit(self):
        errors = []
        notice = (ROOT / 'app/src/play/assets/legal/oss_licenses.md').read_text()
        with contextlib.redirect_stdout(io.StringIO()):
            checker.check_notice(notice, '0' * 40, errors)
        self.assertTrue(any('recipe commit differs' in error for error in errors))

    def test_play_notice_names_the_native_components(self):
        errors = []
        rows, document = checker.load_qemu_inventory(errors)
        _, commit, _ = checker.check_qemu_inventory(rows, document, errors)
        notice = (ROOT / 'app/src/play/assets/legal/oss_licenses.md').read_text()
        checker.check_notice(notice, commit, errors)
        self.assertEqual([], errors)

    def test_source_map_and_docs_are_present(self):
        errors = []
        checker.check_docs(errors)
        self.assertEqual([], errors)

    def test_qemu_deb_ownership_rejects_argp_libdw_swap(self):
        elf = b'\x7fELF' + b'\0' * 60
        argp_deb = deb({'data/data/com.termux/files/usr/lib/libargp.so': elf})
        libdw_deb = deb({'data/data/com.termux/files/usr/lib/libdw.so.1': elf})
        lock = {'packages': [
            {'name': 'argp', 'version': '1.5.0-1',
             'filename': 'pool/main/a/argp/argp_1.5.0-1_x86_64.deb',
             'sha256': sha256(argp_deb)},
            {'name': 'libdw', 'version': '0.197',
             'filename': 'pool/main/libd/libdw/libdw_0.197_x86_64.deb',
             'sha256': sha256(libdw_deb)},
        ]}
        rows = [
            {'package': 'argp', 'version': '1.5.0-1', 'original': ['libargp.so'],
             'shipped': ['libandq09.so']},
            {'package': 'libdw', 'version': '0.197', 'original': ['libdw.so.1'],
             'shipped': ['libandq01.so']},
        ]
        with tempfile.TemporaryDirectory() as directory:
            debs = Path(directory) / 'debs'
            debs.mkdir()
            (debs / f'{sha256(argp_deb)}.deb').write_bytes(argp_deb)
            (debs / f'{sha256(libdw_deb)}.deb').write_bytes(libdw_deb)
            errors = []
            owners = checker.check_qemu_deb_ownership(rows, lock, debs, errors)
            self.assertEqual([], errors)
            self.assertEqual({'libargp.so': 'argp', 'libdw.so.1': 'libdw'}, owners)
            rows[0]['original'] = ['libdw.so.1']
            rows[1]['original'] = ['libargp.so']
            errors = []
            checker.check_qemu_inventory_owners(rows, owners, errors)
        self.assertTrue(any('libdw.so.1' in error and 'argp' in error and 'libdw' in error
                            for error in errors))
        self.assertTrue(any('libargp.so' in error and 'libdw' in error and 'argp' in error
                            for error in errors))

    def test_qemu_ownership_rejects_a_deb_with_the_wrong_hash(self):
        elf = b'\x7fELF' + b'\0' * 60
        payload = deb({'data/data/com.termux/files/usr/lib/libargp.so': elf})
        lock = {'packages': [{
            'name': 'argp', 'version': '1.5.0-1',
            'filename': 'pool/main/a/argp/argp_1.5.0-1_x86_64.deb',
            'sha256': '0' * 64,
        }]}
        with tempfile.TemporaryDirectory() as directory:
            debs = Path(directory) / 'debs'
            debs.mkdir()
            (debs / ('0' * 64 + '.deb')).write_bytes(payload)
            errors = []
            owners = checker.load_qemu_deb_owners(lock, debs, errors)
        self.assertIsNone(owners)
        self.assertTrue(any('hash mismatch' in error for error in errors))

    def test_qemu_deb_ownership_fails_closed_for_missing_or_empty_cache(self):
        elf = b'\x7fELF' + b'\0' * 60
        package = deb({'data/data/com.termux/files/usr/lib/libargp.so': elf})
        lock = {'packages': [{
            'name': 'argp', 'version': '1.5.0-1',
            'filename': 'pool/main/a/argp/argp_1.5.0-1_x86_64.deb',
            'sha256': sha256(package),
        }]}
        rows = [{'package': 'argp', 'version': '1.5.0-1', 'original': ['libargp.so'],
                 'shipped': ['libandq09.so']}]
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / 'missing'
            empty = Path(directory) / 'empty'
            empty.mkdir()
            for label, debs in (('missing', missing), ('empty', empty)):
                with self.subTest(cache=label):
                    errors = []
                    with contextlib.redirect_stdout(io.StringIO()):
                        owners = checker.check_qemu_deb_ownership(rows, lock, debs, errors)
                    self.assertIsNone(owners)
                    self.assertTrue(errors)
                    if label == 'missing':
                        self.assertTrue(any('deb cache not found' in error
                                            for error in errors), errors)
                    else:
                        self.assertTrue(any('deb missing for argp' in error
                                            for error in errors), errors)

    def test_valid_fixture_passes(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            errors = check_fixture(fixture)
        self.assertEqual([], errors)

    def test_duplicate_apk_entries_are_rejected(self):
        duplicate_entries = (
            f'lib/{checker.ABIS[0]}/libfake.so',
            'assets/local-runtime-manifest.json',
            f'assets/play-runtime/{checker.ABIS[0]}/alpine.tgz',
            'assets/legal/oss_licenses.md',
        )
        for name in duplicate_entries:
            with self.subTest(entry=name), tempfile.TemporaryDirectory() as directory:
                fixture = build_apk_fixture(directory)
                entries = list(fixture.entries.items())
                entries.append((name, b'duplicate'))
                errors = check_fixture(fixture, entries)
                with zipfile.ZipFile(fixture.apk) as archive:
                    self.assertEqual(2, archive.namelist().count(name))
                self.assertTrue(any('duplicate ZIP entries' in error and name in error
                                    for error in errors), errors)

    def test_duplicate_alpine_installed_database_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            alpine = tgz([
                ('lib/apk/db/installed', b''),
                ('lib/apk/db/installed', b'P:evil\nV:1.0-r0\n'),
            ])
            manifest = json.loads(json.dumps(fixture.manifest))
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                manifest['architectures'][abi]['alpineSha256'] = sha256(alpine)
                entries[f'assets/play-runtime/{abi}/alpine.tgz'] = alpine
            entries['assets/local-runtime-manifest.json'] = json.dumps(
                manifest, sort_keys=True).encode()
            write_json(fixture.root / checker.CHECKED_IN_MANIFEST, manifest)
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('duplicate apk installed database' in error for error in errors),
                        errors)

    def test_duplicate_opencode_file_and_link_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            opencode = duplicate_link_tgz(fixture.executable)
            manifest = json.loads(json.dumps(fixture.manifest))
            native_lock = json.loads(json.dumps(fixture.native_lock))
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                manifest['architectures'][abi]['openCodeSha256'] = sha256(opencode)
                native_lock['openCodeExecutables'][abi]['archiveSha256'] = sha256(opencode)
                entries[f'assets/play-runtime/{abi}/opencode.tgz'] = opencode
            entries['assets/local-runtime-manifest.json'] = json.dumps(
                manifest, sort_keys=True).encode()
            write_json(fixture.root / checker.CHECKED_IN_MANIFEST, manifest)
            write_json(fixture.root / checker.NATIVE_LOCK, native_lock)
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('duplicate entries' in error and 'OpenCode' in error
                            for error in errors), errors)

    def test_apk_self_declared_manifest_cannot_replace_checked_in_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            manifest = json.loads(json.dumps(fixture.manifest))
            manifest['architectures']['arm64-v8a']['alpineSha256'] = '0' * 64
            entries = dict(fixture.entries)
            entries['assets/local-runtime-manifest.json'] = json.dumps(
                manifest, sort_keys=True).encode()
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('runtime manifest differs' in error for error in errors),
                        errors)

    def test_aligned_fake_cache_hash_is_rejected_by_member_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            fake_package = fixture.package + b'extension'
            fake_cache = tgz({fixture.package_name: fake_package,
                              fixture.index_name: fixture.index})
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                entries[f'assets/play-runtime/{abi}/apk-cache.tgz'] = fake_cache
            entries['assets/play-runtime/apk-cache-hashes.json'] = json.dumps({
                abi: sha256(fake_cache) for abi in checker.ABIS
            }, sort_keys=True).encode()
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('Alpine cache payload hash mismatch' in error for error in errors),
                        errors)

    def test_aligned_fake_cache_index_is_rejected_by_member_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            fake_index = fixture.index + b'extension'
            fake_cache = tgz({fixture.package_name: fixture.package,
                              fixture.index_name: fake_index})
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                entries[f'assets/play-runtime/{abi}/apk-cache.tgz'] = fake_cache
            entries['assets/play-runtime/apk-cache-hashes.json'] = json.dumps({
                abi: sha256(fake_cache) for abi in checker.ABIS
            }, sort_keys=True).encode()
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('Alpine cache payload hash mismatch' in error for error in errors),
                        errors)

    def test_duplicate_alpine_cache_member_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            cache = tgz([
                (fixture.package_name, fixture.package),
                (fixture.package_name, fixture.package),
                (fixture.index_name, fixture.index),
            ])
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                entries[f'assets/play-runtime/{abi}/apk-cache.tgz'] = cache
            entries['assets/play-runtime/apk-cache-hashes.json'] = json.dumps({
                abi: sha256(cache) for abi in checker.ABIS
            }, sort_keys=True).encode()
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('duplicate Alpine cache member' in error for error in errors),
                        errors)

    def test_fake_native_library_is_rejected_by_fixed_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            entries = dict(fixture.entries)
            for abi in checker.ABIS:
                entries[f'lib/{abi}/libfake.so'] = b'\x7fELF' + b'fake' * 10
            errors = check_fixture(fixture, entries)
        self.assertTrue(any('native artifact hash mismatch' in error for error in errors),
                        errors)

    def test_aligned_fake_opencode_executable_is_rejected_by_fixed_hash(self):
        fake_executable = b'\x7fELF' + b'fake' * 10
        fake_archive = tgz({'opencode': fake_executable})
        entry = {
            'sha256': sha256(b'\x7fELF' + b'\1' * 80),
            'archiveSha256': sha256(fake_archive),
            'generatedFrom': 'build/generated/unused.tgz',
        }
        errors = []
        with tempfile.TemporaryDirectory() as directory:
            checker.check_opencode_archive(
                fake_archive,
                'x86_64',
                {'openCodeSha256': sha256(fake_archive)},
                entry,
                Path(directory),
                errors,
                require_generated=False,
            )
        self.assertTrue(any('OpenCode executable hash mismatch' in error for error in errors),
                        errors)

    def test_unverified_native_entry_is_not_a_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = build_apk_fixture(directory)
            native_lock = json.loads(json.dumps(fixture.native_lock))
            for abi in checker.ABIS:
                native_lock['nativeLibraries'][abi]['libfake.so'] = {
                    'unverified': 'build-time strip is not reproducible',
                    'generatedFrom': f'gen/{abi}/libfake.so',
                }
            write_json(fixture.root / checker.NATIVE_LOCK, native_lock)
            errors = check_fixture(fixture)
        self.assertTrue(any('UNVERIFIED native artifact' in error for error in errors), errors)

    def test_skip_payload_check_reports_unverified_and_keeps_ownership_check(self):
        rows = [{'package': 'argp', 'version': '1.5.0-1', 'original': ['libargp.so'],
                 'shipped': ['libandq09.so']}]
        shipped = {'libandq09.so'}
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / 'app-play-debug.apk'
            apk.write_bytes(b'')
            argv = ['check_play_native_sources.py', '--apk', str(apk), '--skip-payload-check']
            with mock.patch.object(sys, 'argv', argv), \
                    mock.patch.object(checker, 'load_qemu_inventory',
                                      return_value=(rows, 'inventory')), \
                    mock.patch.object(checker, 'check_qemu_inventory',
                                      return_value=({'packages': []}, 'a' * 40, shipped)), \
                    mock.patch.object(checker, 'check_qemu_deb_ownership',
                                      return_value={}) as ownership, \
                    mock.patch.object(checker, 'check_qemu_payload_mapping') as payload, \
                    mock.patch.object(checker, 'check_notice'), \
                    mock.patch.object(checker, 'check_docs'), \
                    mock.patch.object(checker, 'check_apk'):
                stdout = io.StringIO()
                with contextlib.redirect_stdout(stdout):
                    exit_code = checker.main()
        self.assertEqual(0, exit_code)
        payload.assert_not_called()
        ownership.assert_called_once()
        self.assertEqual(checker.DEFAULT_QEMU_DEBS, ownership.call_args.args[2])
        output = stdout.getvalue()
        self.assertNotIn('PASS QEMU mapping', output)
        self.assertIn('SKIP QEMU payload mapping (UNVERIFIED)', output)
        self.assertIn('PASS source map and notice anchors', output)

    def test_default_run_reports_pass_qemu_mapping(self):
        rows = [{'package': 'argp', 'version': '1.5.0-1', 'original': ['libargp.so'],
                 'shipped': ['libandq09.so']}]
        shipped = {'libandq09.so'}
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / 'app-play-debug.apk'
            apk.write_bytes(b'')
            argv = ['check_play_native_sources.py', '--apk', str(apk)]
            with mock.patch.object(sys, 'argv', argv), \
                    mock.patch.object(checker, 'load_qemu_inventory',
                                      return_value=(rows, 'inventory')), \
                    mock.patch.object(checker, 'check_qemu_inventory',
                                      return_value=({'packages': []}, 'a' * 40, shipped)), \
                    mock.patch.object(checker, 'check_qemu_deb_ownership',
                                      return_value={}), \
                    mock.patch.object(checker, 'check_qemu_payload_mapping') as payload, \
                    mock.patch.object(checker, 'check_notice'), \
                    mock.patch.object(checker, 'check_docs'), \
                    mock.patch.object(checker, 'check_apk'):
                stdout = io.StringIO()
                with contextlib.redirect_stdout(stdout):
                    exit_code = checker.main()
        self.assertEqual(0, exit_code)
        payload.assert_called_once()
        output = stdout.getvalue()
        self.assertIn('PASS QEMU mapping: 1 locked packages, 1 shipped names', output)
        self.assertNotIn('SKIP QEMU payload mapping', output)

    def test_ci_keeps_the_strict_elf_failure_while_running_the_native_audit(self):
        workflow = (ROOT / '.github/workflows/play-validation.yml').read_text()
        strict = workflow.index('id: strict-elf-audit')
        native = workflow.index('name: Verify native artifact source mapping')
        self.assertLess(strict, native)
        native_step = workflow[native:workflow.index('name: Preserve strict ELF audit failure')]
        self.assertIn('if: always()', native_step)
        self.assertIn("steps.strict-elf-audit.outcome == 'failure'", workflow)
        self.assertIn('exit 1', workflow[workflow.index('name: Preserve strict ELF audit failure'):])


if __name__ == '__main__':
    unittest.main()
