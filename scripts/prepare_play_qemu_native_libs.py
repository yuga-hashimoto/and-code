#!/usr/bin/env python3
"""Repackage a pinned QEMU research payload as isolated Android native libraries."""
import argparse
from collections import deque
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile

from check_android_elf_alignment import load_alignments, PAGE_SIZE
from check_play_guest_elf_alignment import load_segments_congruent

SYSTEM = {'libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libandroid.so', 'libz.so', 'libstdc++.so'}


def needed_libraries(path):
    data = path.read_bytes()
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01':
        raise ValueError(f'Unsupported ELF: {path}')
    if struct.unpack_from('<H', data, 18)[0] != 62:
        raise ValueError(f'Unexpected ELF architecture: {path}')
    phoff = struct.unpack_from('<Q', data, 32)[0]
    entsize, count = struct.unpack_from('<HH', data, 54)
    if entsize < 56 or not count or phoff + entsize * count > len(data):
        raise ValueError(f'Invalid ELF program headers: {path}')
    segments = []
    dynamic = None
    for index in range(count):
        kind, _, off, addr, _, filesz, _, _ = struct.unpack_from('<IIQQQQQQ', data, phoff + index * entsize)
        if off + filesz > len(data):
            raise ValueError(f'Invalid ELF segment: {path}')
        if kind == 1:
            segments.append((addr, off, filesz))
        elif kind == 2:
            if dynamic is not None:
                raise ValueError(f'Multiple dynamic sections: {path}')
            dynamic = (off, filesz)
    if dynamic is None:
        raise ValueError(f'No dynamic section: {path}')
    off, size = dynamic
    if size % 16:
        raise ValueError(f'Invalid dynamic section: {path}')
    entries = []
    for offset in range(off, off + size, 16):
        tag, value = struct.unpack_from('<qQ', data, offset)
        if tag == 0:
            break
        entries.append((tag, value))
    else:
        raise ValueError(f'Unterminated dynamic section: {path}')
    tables = [value for tag, value in entries if tag == 5]
    lengths = [value for tag, value in entries if tag == 10]
    if len(tables) != 1 or len(lengths) != 1:
        raise ValueError(f'Invalid dynamic strings: {path}')
    table, length = tables[0], lengths[0]
    matches = [fileoff + table - addr for addr, fileoff, n in segments if addr <= table and table + length <= addr + n]
    if len(matches) != 1:
        raise ValueError(f'Unmapped dynamic strings: {path}')
    strings = data[matches[0]:matches[0] + length]
    result = []
    for tag, value in entries:
        if tag != 1:
            continue
        if value >= len(strings):
            raise ValueError(f'Invalid dependency offset: {path}')
        end = strings.find(b'\0', value)
        if end < 0:
            raise ValueError(f'Unterminated dependency: {path}')
        name = strings[value:end].decode('ascii')
        if not name or '/' in name or name in ('.', '..'):
            raise ValueError(f'Invalid dependency name: {path}')
        result.append(name)
    return result


def verify_elf(path):
    data = path.read_bytes()
    alignments = load_alignments(data)
    if not all(a >= PAGE_SIZE and a & (a - 1) == 0 for a in alignments) or not load_segments_congruent(data):
        raise ValueError(f'Invalid 16 KB native alignment: {path}')


def prepare(payload, output, patchelf):
    exe = payload / 'qemu-x86_64'
    queue = deque(needed_libraries(exe))
    names = {}
    files = {}
    while queue:
        name = queue.popleft()
        if name in SYSTEM or name in names:
            continue
        source = payload / 'lib' / name
        if not source.is_file():
            raise ValueError(f'Missing QEMU dependency: {name}')
        digest = hashlib.sha256(source.read_bytes()).hexdigest()
        if digest not in files:
            files[digest] = (source, f'libandq{len(files):02d}.so')
            queue.extend(needed_libraries(source))
        names[name] = files[digest][1]
    if output.exists():
        raise ValueError('Output already exists')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        stage = Path(directory) / 'x86_64'
        stage.mkdir()
        binaries = [(exe, 'libandqemu.so', False)] + [(src, dest, True) for src, dest in files.values()]
        for source, dest, has_soname in binaries:
            target = stage / dest
            shutil.copyfile(source, target)
            args = [str(patchelf), '--page-size', str(PAGE_SIZE), '--remove-rpath']
            if has_soname:
                args += ['--set-soname', dest]
            for dependency in needed_libraries(source):
                if dependency in names:
                    args += ['--replace-needed', dependency, names[dependency]]
            subprocess.run(args + [str(target)], check=True)
            verify_elf(target)
            if any(dep not in SYSTEM and dep not in names.values() for dep in needed_libraries(target)):
                raise ValueError(f'Unresolved patched dependency: {target}')
        os.rename(stage, output)
    print(f'Prepared {len(binaries)} isolated QEMU ELF files')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--inspect', type=Path)
    parser.add_argument('--payload', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--patchelf', type=Path)
    args = parser.parse_args()
    try:
        if args.inspect:
            print(json.dumps(needed_libraries(args.inspect)))
        elif args.payload and args.output and args.patchelf:
            prepare(args.payload, args.output, args.patchelf)
        else:
            parser.error('provide --inspect or --payload, --output and --patchelf')
    except (OSError, ValueError, UnicodeError, struct.error, subprocess.CalledProcessError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
