#!/usr/bin/env python3
"""Audit ELF LOAD alignment in Play-bundled Alpine and OpenCode archives."""
import argparse
from collections import Counter, defaultdict
import io
import json
from pathlib import Path
import re
import struct
import sys
import tarfile
import zipfile
import zlib

from check_android_elf_alignment import load_alignments, load_segments_congruent, PAGE_SIZE

MAX_APK_PART = 256 * 1024 * 1024
MAX_NATIVE_ELF = 128 * 1024 * 1024


def verify_emulated_qemu(jni, apk, aab):
    # Import lazily: the QEMU packager also imports the guest alignment helpers.
    from prepare_play_qemu_native_libs import SYSTEM, needed_libraries, verify_elf

    files = {}
    for path in jni.glob('libandq*.so'):
        if path.is_symlink() or not path.is_file() or not re.fullmatch(r'libandq(?:emu|[0-9]{2})\.so', path.name):
            raise ValueError(f'Unexpected QEMU native file: {path}')
        if path.stat().st_size > MAX_NATIVE_ELF:
            raise ValueError(f'Oversized QEMU native file: {path}')
        verify_elf(path)
        files[path.name] = path
    if 'libandqemu.so' not in files:
        raise ValueError('Packaged x86_64 QEMU executable is missing')

    visited = set()
    pending = ['libandqemu.so']
    while pending:
        name = pending.pop()
        if name in visited or name in SYSTEM:
            continue
        if name not in files:
            raise ValueError(f'Missing QEMU dependency: {name}')
        visited.add(name)
        pending.extend(needed_libraries(files[name]))
    if visited != set(files):
        raise ValueError('QEMU native payload contains unused or unreachable libraries')

    for artifact, prefix in ((apk, 'lib/x86_64/'), (aab, 'base/lib/x86_64/')):
        with zipfile.ZipFile(artifact) as archive:
            entries = [item for item in archive.infolist()
                       if item.filename.startswith(prefix + 'libandq') and item.filename.endswith('.so')]
            names = [item.filename[len(prefix):] for item in entries]
            if len(names) != len(set(names)) or set(names) != set(files):
                raise ValueError(f'QEMU payload mismatch in {artifact}')
            for item in entries:
                source = files[item.filename[len(prefix):]]
                if item.file_size != source.stat().st_size or item.file_size > MAX_NATIVE_ELF:
                    raise ValueError(f'QEMU file size mismatch: {item.filename}')
                if archive.read(item) != source.read_bytes():
                    raise ValueError(f'QEMU file contents differ: {item.filename}')


class Report:
    def __init__(self, emulated_x86=False):
        self.counts = defaultdict(Counter)
        self.examples = []
        self.emulated_x86 = emulated_x86

    def record(self, category, name, header):
        if not header.startswith(b'\x7fELF'):
            return
        if self.emulated_x86 and (len(header) < 20 or header[4:6] != b'\x02\x01' or
                                  struct.unpack_from('<H', header, 18)[0] != 62):
            raise ValueError(f'Unsupported emulated guest ELF: {name}')
        try:
            alignments = load_alignments(header)
        except ValueError as exc:
            raise ValueError(f'Cannot inspect {name}: {exc}') from exc
        congruent = load_segments_congruent(header)
        ok = all(a >= PAGE_SIZE and a & (a - 1) == 0 for a in alignments) and congruent
        result = 'aligned' if ok else ('emulated' if self.emulated_x86 else 'unaligned')
        self.counts[category][result] += 1
        if not ok and len(self.examples) < 20:
            self.examples.append(f'{name}: ' + ', '.join(hex(a) for a in alignments) +
                                 ('' if congruent else '; file offset and address differ modulo 16 KB'))


def scan_tar(archive, category, prefix, report):
    for member in archive:
        if not member.isfile():
            continue
        source = archive.extractfile(member)
        if source is not None:
            report.record(category, f'{prefix}/{member.name}', source.read(65536))


def scan_apk(data, name, report):
    parts = 0
    while data:
        decoder = zlib.decompressobj(16 + zlib.MAX_WBITS)
        try:
            raw = decoder.decompress(data, MAX_APK_PART + 1)
        except zlib.error as exc:
            raise ValueError(f'Invalid APK gzip member: {name}') from exc
        if len(raw) > MAX_APK_PART or not decoder.eof:
            raise ValueError(f'Oversized or truncated APK member: {name}')
        data = decoder.unused_data
        parts += 1
        try:
            with tarfile.open(fileobj=io.BytesIO(raw), mode='r:') as archive:
                scan_tar(archive, 'packages', name, report)
        except tarfile.TarError as exc:
            raise ValueError(f'Invalid APK tar member: {name}') from exc
    if not parts:
        raise ValueError(f'Empty APK: {name}')


def audit(abi, runtime, cache, emulated_x86=False):
    if emulated_x86 and abi != 'x86_64':
        raise ValueError('Only x86_64 guests can use the QEMU exception')
    report = Report(emulated_x86=emulated_x86)
    for category, path in (
        ('base', runtime / 'play-runtime' / abi / 'alpine.tgz'),
        ('opencode', runtime / 'play-runtime' / abi / 'opencode.tgz'),
    ):
        with tarfile.open(path, mode='r:gz') as archive:
            scan_tar(archive, category, path.name, report)
    with tarfile.open(cache / 'play-runtime' / abi / 'apk-cache.tgz', mode='r:gz') as archive:
        for member in archive:
            if member.isfile() and member.name.endswith('.apk'):
                if member.size > 128 * 1024 * 1024:
                    raise ValueError(f'Oversized APK: {member.name}')
                scan_apk(archive.extractfile(member).read(), member.name, report)
    for category in ('base', 'opencode', 'packages'):
        if sum(report.counts[category].values()) == 0:
            raise ValueError(f'No ELF files found for {abi}/{category}')
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--cache', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--emulated-x86-qemu-jni', type=Path)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--aab', type=Path)
    args = parser.parse_args()
    proof = (args.emulated_x86_qemu_jni, args.apk, args.aab)
    if any(proof) and not all(proof):
        parser.error('x86 emulation requires the generated QEMU JNI directory, APK and AAB')
    result = {}
    try:
        if all(proof):
            verify_emulated_qemu(*proof)
        for abi in ('arm64-v8a', 'x86_64'):
            report = audit(abi, args.runtime, args.cache, emulated_x86=bool(all(proof) and abi == 'x86_64'))
            result[abi] = {'counts': dict(report.counts), 'examples': report.examples}
            print(abi, json.dumps(result[abi]['counts'], sort_keys=True))
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    except (OSError, ValueError, tarfile.TarError, zipfile.BadZipFile) as exc:
        print(f'ERROR: {exc}', file=sys.stderr)
        return 2
    return int(any(counts.get('unaligned', 0) for abi in result.values() for counts in abi['counts'].values()))


if __name__ == '__main__':
    raise SystemExit(main())
