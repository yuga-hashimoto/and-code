#!/usr/bin/env python3
"""Verify that the native files in the Play APK are mapped to sources and notices.

This checks the built artifact, not just the build inputs. It does not download anything and does
not establish license compliance or reproducible package builds. All expected hashes come from
checked-in locks/manifests; hashes embedded in the APK are treated as untrusted metadata.
"""
import argparse
import hashlib
import io
import json
import re
import sys
import tarfile
import zipfile
from collections import deque
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_APK = ROOT / 'app/build/outputs/apk/play/debug/app-play-debug.apk'
DEFAULT_QEMU_DEBS = ROOT / 'build/play-qemu-downloads'
DEFAULT_QEMU_PAYLOAD = ROOT / 'build/generated/play-qemu-payload'
CHECKED_IN_MANIFEST = 'app/src/play/assets/local-runtime-manifest.json'
ALPINE_LOCK = 'runtime_tools/play-apk-cache.lock.json'
NATIVE_LOCK = 'runtime_tools/play-native-artifacts.lock.json'
QEMU_LOCK = 'runtime_tools/play-qemu-experiment.lock.json'
ABIS = ('arm64-v8a', 'x86_64')
COMMON_NATIVE = {
    'libandroid-shmem.so',
    'libandroidx.graphics.path.so',
    'libjnidispatch.so',
    'libopencode_android_proot.so',
    'libopencode_android_proot_loader.so',
    'libopencode_android_proot_loader32.so',
    'libtalloc.so',
    'libvosk.so',
}
QEMU_NAME = re.compile(r'^libandq(?:emu|[0-9]{2})\.so$')
NOTICE_TOKENS = (
    'proot',
    'libtalloc',
    'libandroid-shmem',
    'libvosk.so',
    'libjnidispatch.so',
    'libandroidx.graphics.path.so',
    'QEMU user-mode 11.1.3',
    'libandqemu.so',
    'OpenCode',
    'Alpine',
)
LICENSE_ASSETS = (
    'Apache-2.0.txt',
    'BSD-3-Clause-libandroid-shmem.txt',
    'GPL-2.0.txt',
    'GPL-3.0.txt',
    'LGPL-3.0.txt',
    'MIT-OpenCode.txt',
    'OFL-1.1-JetBrainsMono.txt',
)


def fail(errors, message):
    errors.append(message)
    print(f'FAIL {message}')


def names(cell):
    return [part.strip().strip('`') for part in cell.split(',') if part.strip()]


def read_json(path, errors, description):
    try:
        return json.loads(Path(path).read_text())
    except (OSError, json.JSONDecodeError) as exc:
        fail(errors, f'cannot read {description}: {exc}')
        return None


def load_qemu_inventory(errors, root=ROOT):
    path = Path(root) / 'docs/play-store/QEMU_SOURCE_INVENTORY.md'
    rows = []
    try:
        document = path.read_text()
    except OSError as exc:
        fail(errors, f'cannot read QEMU source inventory: {exc}')
        return [], None
    try:
        for line in document.splitlines():
            if not line.startswith('| `'):
                continue
            cells = [cell.strip() for cell in line.strip().strip('|').split('|')]
            if len(cells) != 6:
                raise ValueError(f'expected 6 columns, got {len(cells)}: {line[:80]}')
            rows.append({
                'package': cells[0].strip('`'),
                'version': cells[1].strip('`'),
                'original': names(cells[2]),
                'shipped': names(cells[3]),
                'recipe': cells[4],
                'license': cells[5],
            })
    except ValueError as exc:
        fail(errors, f'cannot parse QEMU source inventory: {exc}')
        return [], document
    return rows, document


def check_qemu_inventory(rows, document, errors):
    """Check the inventory against the checked-in lock and recipe snapshot.

    Package/ELF ownership is deliberately not inferred from the host build cache here. Normal
    CLI/CI runs must call check_qemu_deb_ownership explicitly with a deb cache; unit tests can
    validate the checked-in inventory without depending on whether build/play-qemu-downloads
    exists or is complete.
    """
    lock = read_json(Path(ROOT) / QEMU_LOCK, errors, 'QEMU lock')
    if lock is None:
        return None, None, None
    locked = {item['name']: item['version'] for item in lock.get('packages', [])}
    seen_packages = set()
    seen_shipped = set()
    for row in rows:
        package = row['package']
        seen_packages.add(package)
        if package not in locked:
            fail(errors, f'QEMU inventory package is not in the lock: {package}')
        elif row['version'] != locked[package]:
            fail(errors, f'QEMU inventory version mismatch for {package}: {row["version"]} != {locked[package]}')
        if not row['original'] or len(row['original']) != len(row['shipped']):
            fail(errors, f'QEMU inventory original/shipped name count mismatch for {package}')
        for shipped in row['shipped']:
            if not QEMU_NAME.fullmatch(shipped):
                fail(errors, f'invalid QEMU shipped name for {package}: {shipped!r}')
            if shipped in seen_shipped:
                fail(errors, f'duplicate QEMU shipped name: {shipped}')
            seen_shipped.add(shipped)
    if seen_packages != set(locked):
        fail(errors, f'QEMU inventory packages differ from lock: {sorted(set(locked) ^ seen_packages)}')
    try:
        commits = set(re.findall(
            r'https://github\.com/termux/termux-packages/blob/([0-9a-f]{40})/',
            document,
        ))
    except TypeError:
        commits = set()
    if len(commits) != 1:
        fail(errors, f'QEMU inventory must link exactly one Termux recipe snapshot, found {sorted(commits)}')
    if 'libandqemu.so' not in seen_shipped:
        fail(errors, 'QEMU inventory does not map qemu-x86_64 to libandqemu.so')
    return lock, (next(iter(commits)) if len(commits) == 1 else None), seen_shipped


def check_qemu_inventory_owners(rows, owners, errors):
    if owners is None:
        fail(errors, 'QEMU package/ELF ownership was not verified for the inventory')
        return
    for row in rows:
        for original in row['original']:
            actual = owners.get(original)
            if actual is None:
                fail(errors, f'QEMU inventory ELF {original!r} is absent from the locked package payloads')
            elif actual != row['package']:
                fail(errors, f'QEMU inventory maps {original} to {row["package"]}, '
                             f'but the hash-verified deb owns it as {actual}')
        for shipped in row['shipped']:
            if not QEMU_NAME.fullmatch(shipped):
                fail(errors, f'invalid QEMU shipped name for {row["package"]}: {shipped!r}')


def load_qemu_deb_owners(lock, debs_dir, errors):
    """Return original ELF name -> package after verifying every deb against the lock."""
    debs_dir = Path(debs_dir)
    if not debs_dir.is_dir():
        fail(errors, f'QEMU deb cache not found: {debs_dir}; cannot verify package/ELF ownership')
        return None
    sys.path.insert(0, str(ROOT / 'runtime_tools'))
    try:
        from termux_assets import load_data_tar_bytes_from_deb, open_data_tar
    except (ImportError, OSError) as exc:
        fail(errors, f'cannot import deb reader: {exc}')
        return None
    owners = {}
    verified = set()
    for item in lock.get('packages', []):
        name = item['name']
        digest = item['sha256']
        candidates = [debs_dir / f'{digest}.deb', debs_dir / Path(item['filename']).name]
        path = next((candidate for candidate in candidates if candidate.is_file()), None)
        if path is None:
            fail(errors, f'QEMU deb missing for {name}; cannot verify package/ELF ownership')
            continue
        payload = path.read_bytes()
        if sha256(payload) != digest:
            fail(errors, f'QEMU deb hash mismatch for {name}: {path.name}')
            continue
        try:
            data, member_name = load_data_tar_bytes_from_deb(payload)
            with open_data_tar(data, member_name) as archive:
                for member in archive.getmembers():
                    relative = member.name.split('files/usr/', 1)[-1]
                    if not (relative.startswith('lib/') or relative == 'bin/qemu-x86_64'):
                        continue
                    if not (member.isfile() or member.issym() or member.islnk()):
                        continue
                    if member.isfile():
                        fileobj = archive.extractfile(member)
                        if fileobj is None or fileobj.read(4) != b'\x7fELF':
                            continue
                    original = relative.rsplit('/', 1)[-1]
                    previous = owners.get(original)
                    if previous is not None and previous != name:
                        fail(errors, f'ELF {original!r} is owned by both {previous} and {name}')
                    owners[original] = name
        except (OSError, ValueError, KeyError, tarfile.TarError, UnicodeError) as exc:
            fail(errors, f'cannot inspect QEMU deb {path.name}: {exc}')
            continue
        verified.add(name)
    expected = {item['name'] for item in lock.get('packages', [])}
    missing = expected - verified
    if missing:
        fail(errors, f'QEMU ownership was not verified for packages: {sorted(missing)}')
        return None
    return owners


def check_qemu_deb_ownership(rows, lock, debs_dir, errors):
    """Verify inventory package/ELF ownership from an explicit, hash-checked deb cache.

    A missing, empty, partial, or mismatched cache is a failure: ownership is never inferred
    from the inventory itself or silently skipped when DEFAULT_QEMU_DEBS is absent.
    """
    if lock is None:
        fail(errors, 'QEMU package/ELF ownership cannot be checked without the QEMU lock')
        return None
    owners = load_qemu_deb_owners(lock, debs_dir, errors)
    if owners is None:
        return None
    check_qemu_inventory_owners(rows, owners, errors)
    return owners


def check_notice(notice, recipe_commit, errors):
    for token in NOTICE_TOKENS:
        if token not in notice:
            fail(errors, f'Play notice is missing native mapping token: {token!r}')
    if recipe_commit:
        match = re.search(r'packaging snapshot: commit ([0-9a-f]{40})', notice)
        if match is None:
            fail(errors, 'Play notice does not name a QEMU candidate recipe commit')
        elif match.group(1) != recipe_commit:
            fail(errors, 'Play notice QEMU recipe commit differs from QEMU_SOURCE_INVENTORY.md')


def check_docs(errors, root=ROOT):
    root = Path(root)
    map_path = root / 'docs/play-store/NATIVE_ARTIFACT_SOURCES.md'
    try:
        mapping = map_path.read_text()
    except OSError as exc:
        fail(errors, f'cannot read native artifact source map: {exc}')
        return
    for token in (
        'libandqemu.so',
        'libjnidispatch.so',
        'libandroidx.graphics.path.so',
        'alpine.tgz',
        'apk-cache.tgz',
        'opencode.tgz',
        'play-native-artifacts.lock.json',
    ):
        if token not in mapping:
            fail(errors, f'NATIVE_ARTIFACT_SOURCES.md does not name {token}')
    try:
        build_doc = (root / 'docs/play-store/BUILD_AND_RELEASE.md').read_text()
    except OSError as exc:
        fail(errors, f'cannot read BUILD_AND_RELEASE.md: {exc}')
        return
    if 'f4e363c8295fa90a03dddc451882fffe8fbce357' not in build_doc:
        fail(errors, 'BUILD_AND_RELEASE.md no longer records the OpenCode source snapshot')
    if 'prepare_play_alpine_sources.py' not in build_doc:
        fail(errors, 'BUILD_AND_RELEASE.md no longer documents the Alpine source generator')


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def duplicate_names(names):
    seen = set()
    duplicates = set()
    for name in names:
        if name in seen:
            duplicates.add(name)
        else:
            seen.add(name)
    return sorted(duplicates)


def parse_installed(text):
    result = []
    for paragraph in text.split('\n\n'):
        fields = {}
        for line in paragraph.splitlines():
            if len(line) > 2 and line[1] == ':':
                fields[line[0]] = line[2:]
        if 'P' in fields and 'V' in fields:
            result.append((
                fields['P'],
                fields['V'],
                fields.get('o', fields['P']),
                fields.get('L', 'unknown'),
                fields.get('c', ''),
            ))
    return result


def parse_pkginfo(package):
    with tarfile.open(fileobj=io.BytesIO(package), mode='r:gz') as tar:
        for member in tar.getmembers():
            if member.name == '.PKGINFO':
                data = tar.extractfile(member).read().decode('utf-8')
                fields = {}
                for line in data.splitlines():
                    if ' = ' in line:
                        key, value = line.split(' = ', 1)
                        fields[key] = value
                return fields
    raise ValueError('package has no .PKGINFO')


def check_qemu_payload_mapping(rows, payload, errors):
    """Recompute the deterministic shipped-name mapping from the generated QEMU payload."""
    payload = Path(payload)
    if not payload.is_dir():
        fail(errors, f'QEMU payload not generated: {payload}; build :app:preparePlayQemuPayload '
                     'or pass --skip-payload-check for an APK-only check')
        return
    sys.path.insert(0, str(ROOT / 'scripts'))
    try:
        from prepare_play_qemu_native_libs import SYSTEM, needed_libraries
    except (ImportError, OSError) as exc:
        fail(errors, f'cannot import QEMU packaging helper: {exc}')
        return
    exe = payload / 'qemu-x86_64'
    if not exe.is_file():
        fail(errors, f'QEMU payload executable is missing: {exe}')
        return
    queue = deque(needed_libraries(exe))
    names = {}
    files = {}
    try:
        while queue:
            name = queue.popleft()
            if name in SYSTEM or name in names:
                continue
            source = payload / 'lib' / name
            if not source.is_file():
                raise ValueError(f'missing QEMU dependency in payload: {name}')
            digest = sha256(source.read_bytes())
            if digest not in files:
                files[digest] = (source, f'libandq{len(files):02d}.so')
                queue.extend(needed_libraries(source))
            names[name] = files[digest][1]
    except (OSError, ValueError, UnicodeError) as exc:
        fail(errors, f'cannot recompute QEMU payload mapping: {exc}')
        return
    expected = {source.name: shipped for source, shipped in files.values()}
    expected['qemu-x86_64'] = 'libandqemu.so'
    documented = {}
    for row in rows:
        for original, shipped in zip(row['original'], row['shipped']):
            if original in documented:
                fail(errors, f'QEMU inventory repeats original ELF name: {original}')
            documented[original] = shipped
    if set(documented) != set(expected):
        fail(errors, f'QEMU inventory original ELF names differ from generated payload: '
                     f'{sorted(set(documented) ^ set(expected))}')
    for original, shipped in documented.items():
        if expected.get(original) != shipped:
            fail(errors, f'QEMU shipped name mismatch for {original}: '
                         f'{shipped} != {expected.get(original)}')


def load_native_lock(root, errors):
    path = Path(root) / NATIVE_LOCK
    lock = read_json(path, errors, 'native artifact hash lock')
    if lock is None:
        return None
    if lock.get('schemaVersion') != 1 or not isinstance(lock.get('nativeLibraries'), dict):
        fail(errors, f'invalid native artifact hash lock: {path}')
        return None
    return lock


def generated_input_path(root, entry, abi, name):
    relative = entry.get('generatedFrom')
    if not relative:
        return None
    path = Path(root) / relative
    if path.is_dir():
        matches = sorted(path.glob(f'**/out/lib/{abi}/{name}'))
        if not matches:
            matches = sorted(path.glob(f'**/{abi}/{name}'))
        return matches[0] if len(matches) == 1 else None
    return path


def check_native_artifacts(archive, abi, expected, native_lock, root, errors,
                           require_generated=True):
    prefix = f'lib/{abi}/'
    actual = {
        name[len(prefix):]
        for name in archive.namelist()
        if name.startswith(prefix) and name.endswith('.so')
    }
    locked = native_lock['nativeLibraries'].get(abi, {})
    expected_names = set(expected)
    if set(locked) != expected_names:
        fail(errors, f'{abi} fixed native hash set differs from the artifact map: '
                     f'missing={sorted(expected_names - set(locked))}, '
                     f'unexpected={sorted(set(locked) - expected_names)}')
    if actual != expected_names:
        fail(errors, f'{abi} native library set differs: missing={sorted(expected_names - actual)}, '
                     f'unexpected={sorted(actual - expected_names)}')
    for name in sorted(actual):
        entry = locked.get(name)
        if not isinstance(entry, dict):
            fail(errors, f'UNVERIFIED native artifact {abi}/{name}: no fixed hash entry')
            continue
        digest = entry.get('sha256')
        if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
            reason = entry.get('unverified', 'no pinned SHA-256')
            fail(errors, f'UNVERIFIED native artifact {abi}/{name}: {reason}')
            continue
        payload = archive.read(prefix + name)
        actual_hash = sha256(payload)
        if actual_hash != digest:
            fail(errors, f'{abi} native artifact hash mismatch: {name}: '
                         f'{actual_hash} != {digest}')
        if not require_generated:
            continue
        generated = generated_input_path(root, entry, abi, name)
        if generated is None or not generated.is_file():
            fail(errors, f'UNVERIFIED native artifact {abi}/{name}: trusted generated input is '
                         f'missing or ambiguous ({entry.get("generatedFrom")})')
            continue
        generated_hash = sha256(generated.read_bytes())
        if generated_hash != digest:
            fail(errors, f'trusted generated input hash mismatch for {abi}/{name}: '
                         f'{generated_hash} != {digest}')


def check_alpine_archive(payload, abi, lock, errors):
    with tarfile.open(fileobj=io.BytesIO(payload), mode='r:gz') as tar:
        installed_members = [
            member for member in tar.getmembers()
            if member.name.lstrip('./') == 'lib/apk/db/installed'
        ]
        if not installed_members:
            fail(errors, f'{abi} Alpine archive has no apk installed database')
            return
        if len(installed_members) > 1:
            fail(errors, f'{abi} Alpine archive has duplicate apk installed database entries; '
                         'refusing ambiguous archive')
            return
        installed = installed_members[0]
        if not installed.isfile():
            fail(errors, f'{abi} Alpine apk installed database is not a regular file')
            return
        installed_file = tar.extractfile(installed)
        if installed_file is None:
            fail(errors, f'{abi} Alpine apk installed database cannot be read')
            return
        actual = sorted(parse_installed(installed_file.read().decode('utf-8')))
    expected = sorted(
        (item['name'], item['version'], item['origin'], item['license'], item['aportsCommit'])
        for item in lock['basePackages']
        if item['abi'] == abi and item['repository'] == 'main'
    )
    if actual != expected:
        fail(errors, f'{abi} Alpine base package inventory differs from the lock')


def check_apk_cache(payload, abi, lock, errors):
    architecture = lock.get('architectures', {}).get(abi)
    if not isinstance(architecture, dict):
        fail(errors, f'{abi} Alpine cache lock entry is missing')
        return
    expected_packages = {}
    for item in architecture.get('packages', []):
        name = item.get('cacheName')
        if not isinstance(name, str) or '/' in name or name in ('.', '..'):
            fail(errors, f'{abi} invalid cache package name in lock: {name!r}')
            continue
        if name in expected_packages:
            fail(errors, f'{abi} duplicate cache package name in lock: {name}')
        expected_packages[name] = item
    expected_indexes = {}
    for item in architecture.get('indexes', []):
        name = item.get('cacheName')
        if not isinstance(name, str) or '/' in name or name in ('.', '..'):
            fail(errors, f'{abi} invalid cache index name in lock: {name!r}')
            continue
        if name in expected_indexes:
            fail(errors, f'{abi} duplicate cache index name in lock: {name}')
        expected_indexes[name] = item
    expected = set(expected_packages) | set(expected_indexes)
    try:
        with tarfile.open(fileobj=io.BytesIO(payload), mode='r:gz') as tar:
            members = {}
            for member in tar.getmembers():
                name = member.name.lstrip('./')
                if name in members:
                    fail(errors, f'{abi} duplicate Alpine cache member: {name}')
                members[name] = member
            actual = {name for name, member in members.items() if member.isfile()}
            if actual != expected:
                fail(errors, f'{abi} Alpine cache filenames differ from the lock: '
                             f'missing={sorted(expected - actual)}, '
                             f'unexpected={sorted(actual - expected)}')
            for name in sorted(actual & expected):
                member = members[name]
                data = tar.extractfile(member).read()
                entry = expected_packages.get(name) or expected_indexes[name]
                digest = entry.get('sha256')
                if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
                    fail(errors, f'{abi} Alpine cache lock entry has no fixed SHA-256: {name}')
                elif sha256(data) != digest:
                    fail(errors, f'{abi} Alpine cache payload hash mismatch: {name}')
                if name in expected_packages:
                    fields = parse_pkginfo(data)
                    metadata = (fields.get('pkgname'), fields.get('pkgver'), fields.get('license'))
                    wanted = (entry['package'], entry['version'], entry['license'])
                    if metadata != wanted:
                        fail(errors, f'{abi} Alpine cache metadata mismatch for {name}: '
                                     f'{metadata} != {wanted}')
    except (tarfile.TarError, OSError, ValueError, UnicodeError) as exc:
        fail(errors, f'cannot inspect {abi} Alpine cache: {exc}')


def check_opencode_archive(payload, abi, manifest_arch, entry, root, errors,
                           require_generated=True):
    expected_archive = manifest_arch.get('openCodeSha256')
    if sha256(payload) != expected_archive:
        fail(errors, f'{abi} OpenCode archive hash differs from the checked-in manifest')
    if not isinstance(entry, dict):
        fail(errors, f'UNVERIFIED OpenCode executable for {abi}: no fixed hash entry')
        return
    digest = entry.get('sha256')
    if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
        fail(errors, f'UNVERIFIED OpenCode executable for {abi}: '
                     f'{entry.get("unverified", "no pinned SHA-256")}')
        return
    pinned_manifest_executable = manifest_arch.get('openCodeExecutableSha256')
    if pinned_manifest_executable is not None and pinned_manifest_executable != digest:
        fail(errors, f'{abi} OpenCode executable hash differs from the checked-in manifest')
    archive_digest = entry.get('archiveSha256')
    if archive_digest != expected_archive:
        fail(errors, f'OpenCode hash lock archive hash differs from the checked-in manifest for {abi}')
    try:
        with tarfile.open(fileobj=io.BytesIO(payload), mode='r:gz') as tar:
            members = tar.getmembers()
            duplicates = duplicate_names(
                member.name.lstrip('./') for member in members
            )
            if duplicates:
                fail(errors, f'{abi} OpenCode archive contains duplicate entries: {duplicates}; '
                             'refusing ambiguous file/link entries')
                return
            files = [member for member in members if member.isfile()]
            if len(files) != 1 or files[0].name.lstrip('./') != 'opencode':
                fail(errors, f'{abi} OpenCode archive does not contain exactly the opencode executable')
                return
            executable = tar.extractfile(files[0]).read()
    except (tarfile.TarError, OSError) as exc:
        fail(errors, f'cannot inspect {abi} OpenCode archive: {exc}')
        return
    if executable[:4] != b'\x7fELF':
        fail(errors, f'{abi} OpenCode payload is not an ELF executable')
    actual = sha256(executable)
    if actual != digest:
        fail(errors, f'{abi} OpenCode executable hash mismatch: {actual} != {digest}')
    if not require_generated:
        return
    generated = generated_input_path(root, entry, abi, 'opencode.tgz')
    if generated is None or not generated.is_file():
        fail(errors, f'UNVERIFIED OpenCode executable for {abi}: trusted generated archive is '
                     f'missing or ambiguous ({entry.get("generatedFrom")})')
        return
    generated_hash = sha256(generated.read_bytes())
    if generated_hash != expected_archive:
        fail(errors, f'trusted generated OpenCode archive hash mismatch for {abi}: '
                     f'{generated_hash} != {expected_archive}')


def check_apk(path, rows, errors, root=ROOT, require_generated=True):
    root = Path(root)
    before = len(errors)
    try:
        archive = zipfile.ZipFile(path)
    except (OSError, zipfile.BadZipFile) as exc:
        fail(errors, f'cannot open APK {path}: {exc}')
        return
    with archive:
        apk_names = archive.namelist()
        duplicates = duplicate_names(apk_names)
        if duplicates:
            fail(errors, f'APK contains duplicate ZIP entries: {duplicates}; '
                         'refusing ambiguous artifact')
            return
        names_in_apk = set(apk_names)
        try:
            apk_manifest = json.loads(archive.read('assets/local-runtime-manifest.json'))
            cache_hashes = json.loads(archive.read('assets/play-runtime/apk-cache-hashes.json'))
            notice = archive.read('assets/legal/oss_licenses.md').decode('utf-8')
        except (KeyError, json.JSONDecodeError, UnicodeDecodeError) as exc:
            fail(errors, f'APK runtime metadata is missing or invalid: {exc}')
            return
        checked_manifest = read_json(root / CHECKED_IN_MANIFEST, errors, 'checked-in runtime manifest')
        lock = read_json(root / ALPINE_LOCK, errors, 'Alpine lock')
        native_lock = load_native_lock(root, errors)
        if checked_manifest is None or lock is None or native_lock is None:
            return
        if apk_manifest != checked_manifest:
            fail(errors, f'APK runtime manifest differs from {CHECKED_IN_MANIFEST}; '
                         'an APK-embedded manifest/hash cannot substitute for checked-in inputs')
        if checked_manifest.get('alpineVersion') != lock.get('alpineRelease'):
            fail(errors, 'checked-in runtime manifest Alpine version differs from the Alpine lock')
        qemu_shipped = {name for row in rows for name in row['shipped']}
        for abi in ABIS:
            expected = set(COMMON_NATIVE) | (qemu_shipped if abi == 'x86_64' else set())
            check_native_artifacts(archive, abi, expected, native_lock, root, errors,
                                   require_generated)
        for name in LICENSE_ASSETS:
            if f'assets/legal/licenses/{name}' not in names_in_apk:
                fail(errors, f'APK is missing bundled license text: {name}')
        try:
            source_notice = (root / 'app/src/play/assets/legal/oss_licenses.md').read_text()
        except OSError as exc:
            fail(errors, f'cannot read checked-in Play notice: {exc}')
        else:
            if notice != source_notice:
                fail(errors, 'APK notice differs from app/src/play/assets/legal/oss_licenses.md; rebuild the APK')
        for abi in ABIS:
            manifest_arch = checked_manifest.get('architectures', {}).get(abi, {})
            for name in ('alpine', 'opencode'):
                entry_path = f'assets/play-runtime/{abi}/{name}.tgz'
                if entry_path not in names_in_apk:
                    fail(errors, f'missing runtime archive: {entry_path}')
                    continue
                payload = archive.read(entry_path)
                if name == 'alpine':
                    expected_hash = manifest_arch.get('alpineSha256')
                    if sha256(payload) != expected_hash:
                        fail(errors, f'{abi} Alpine archive hash differs from the checked-in manifest')
                    else:
                        check_alpine_archive(payload, abi, lock, errors)
                else:
                    opencode_entry = native_lock.get('openCodeExecutables', {}).get(abi)
                    check_opencode_archive(payload, abi, manifest_arch, opencode_entry, root,
                                           errors, require_generated)
            cache_path = f'assets/play-runtime/{abi}/apk-cache.tgz'
            if cache_path not in names_in_apk:
                fail(errors, f'missing runtime archive: {cache_path}')
                continue
            cache_payload = archive.read(cache_path)
            actual_cache_hash = sha256(cache_payload)
            if cache_hashes.get(abi) != actual_cache_hash:
                fail(errors, f'{abi} APK cache metadata does not describe the bundled apk-cache.tgz')
            check_apk_cache(cache_payload, abi, lock, errors)
    if len(errors) == before:
        print(f'PASS native libraries and runtime archives: {path}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, default=DEFAULT_APK, help='Play APK to inspect')
    parser.add_argument(
        '--qemu-payload',
        type=Path,
        default=DEFAULT_QEMU_PAYLOAD,
        help='generated QEMU payload used to recompute the shipped-name mapping',
    )
    parser.add_argument(
        '--qemu-debs',
        type=Path,
        default=DEFAULT_QEMU_DEBS,
        help='hash-verified QEMU deb cache required to verify package/ELF ownership; '
             'a missing or incomplete cache fails the check',
    )
    parser.add_argument(
        '--skip-payload-check',
        action='store_true',
        help='do not recompute the generated QEMU payload mapping (reported as SKIP/UNVERIFIED; '
             'deb ownership is still required)',
    )
    args = parser.parse_args()
    errors = []
    rows, document = load_qemu_inventory(errors)
    lock, recipe_commit, shipped = check_qemu_inventory(rows, document or '', errors)
    check_qemu_deb_ownership(rows, lock, args.qemu_debs, errors)
    if not args.skip_payload_check:
        check_qemu_payload_mapping(rows, args.qemu_payload, errors)
    try:
        notice = (ROOT / 'app/src/play/assets/legal/oss_licenses.md').read_text()
    except OSError as exc:
        fail(errors, f'cannot read Play notice: {exc}')
    else:
        check_notice(notice, recipe_commit, errors)
    check_docs(errors)
    if not args.apk.is_file():
        fail(errors, f'APK not found: {args.apk}')
    else:
        check_apk(args.apk, rows, errors)
    if errors:
        print(f'FAILED: {len(errors)} check(s)', file=sys.stderr)
        return 1
    if args.skip_payload_check:
        print(f'SKIP QEMU payload mapping (UNVERIFIED): --skip-payload-check; '
              f'{len(rows)} locked packages, {len(shipped)} shipped names; '
              'generated payload was not checked')
    else:
        print(f'PASS QEMU mapping: {len(rows)} locked packages, {len(shipped)} shipped names')
    print('PASS source map and notice anchors')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
