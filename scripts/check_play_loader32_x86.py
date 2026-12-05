#!/usr/bin/env python3
"""Validate the research-only x86 32-bit PRoot loader and 16 KB guest inputs."""
import argparse
from pathlib import Path
import struct
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))

from check_android_elf_alignment import PAGE_SIZE, load_alignments, load_segments_congruent
from prepare_play_proot_loader32 import verify_loader

MAX_ELF_BYTES = 8 * 1024 * 1024
X86_MACHINE = 3
SENTINEL = b'andcode-loader32-ok\n'


def read_elf(path, label):
    if not path.is_file():
        raise ValueError(f'{label} is not a regular file: {path}')
    if path.stat().st_size > MAX_ELF_BYTES:
        raise ValueError(f'{label} is too large: {path}')
    data = path.read_bytes()
    if len(data) < 52 or data[:6] != b'\x7fELF\x01\x01':
        raise ValueError(f'{label} is not a little-endian ELF32 executable: {path}')
    return data


def verify_static_x86(data, label):
    kind, machine = struct.unpack_from('<HH', data, 16)
    if kind != 2 or machine != X86_MACHINE:
        raise ValueError(f'{label} must be an x86 ELF32 executable')
    entry = struct.unpack_from('<I', data, 24)[0]
    phoff = struct.unpack_from('<I', data, 28)[0]
    entsize, count = struct.unpack_from('<HH', data, 42)
    if not count or entsize < 32 or phoff + count * entsize > len(data):
        raise ValueError(f'{label} has an invalid program table')
    entry_is_executable = False
    for index in range(count):
        segment, offset, address, _, filesz, memsz, flags, _ = struct.unpack_from(
            '<IIIIIIII', data, phoff + index * entsize)
        if segment in (2, 3):
            raise ValueError(f'{label} must be statically linked')
        if segment != 1:
            continue
        if filesz > memsz or offset + filesz > len(data):
            raise ValueError(f'{label} has an invalid LOAD segment')
        if flags & 1 and address <= entry < address + memsz:
            entry_is_executable = True
    if not entry_is_executable:
        raise ValueError(f'{label} entry point is not executable')
    return entry


def verify_candidate(path):
    verify_loader(read_elf(path, 'candidate loader'), 'x86_64')


def verify_shipped(path):
    # The shipped loader is expected to retain its 4 KB alignment. This run
    # compares it on a 16 KB host; it does not excuse alignment or promote it.
    verify_static_x86(read_elf(path, 'shipped loader'), 'shipped loader')


def verify_guest(path):
    data = read_elf(path, 'guest fixture')
    verify_static_x86(data, 'guest fixture')
    alignments = load_alignments(data)
    if (not all(alignment >= PAGE_SIZE and alignment & (alignment - 1) == 0
                for alignment in alignments)
            or not load_segments_congruent(data)):
        raise ValueError('guest fixture is not 16 KB aligned and congruent')
    if data.count(SENTINEL) != 1:
        raise ValueError(f'guest fixture must contain exactly one sentinel: {SENTINEL!r}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--candidate', type=Path, help='16 KB-aligned x86 32-bit PRoot loader candidate')
    parser.add_argument('--shipped', type=Path, help='x86 32-bit loader extracted from the installed APK')
    parser.add_argument('--guest', type=Path, help='16 KB-aligned static x86 guest fixture')
    args = parser.parse_args()
    if not any((args.candidate, args.shipped, args.guest)):
        parser.error('at least one input is required')
    try:
        if args.shipped:
            verify_shipped(args.shipped)
            print(f'PASS shipped loader: {args.shipped}')
        if args.candidate:
            verify_candidate(args.candidate)
            print(f'PASS candidate loader: {args.candidate}')
        if args.guest:
            verify_guest(args.guest)
            print(f'PASS guest fixture: {args.guest}')
    except (OSError, ValueError, struct.error) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
