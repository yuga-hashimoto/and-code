#!/usr/bin/env python3
"""Validate the research-only ARM32 PRoot loader comparison inputs."""
import argparse
from pathlib import Path
import struct
import sys
from zipfile import BadZipFile, ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parent))

from check_android_elf_alignment import PAGE_SIZE, load_alignments, load_segments_congruent
from prepare_play_proot_loader32 import verify_loader

MAX_ELF_BYTES = 8 * 1024 * 1024
ARM_MACHINE = 40
SENTINEL = b'andcode-loader32-arm-ok\n'


def read_elf(path, label):
    if not path.is_file():
        raise ValueError(f'{label} is not a regular file: {path}')
    if path.stat().st_size > MAX_ELF_BYTES:
        raise ValueError(f'{label} is too large: {path}')
    data = path.read_bytes()
    if len(data) < 52 or data[:6] != b'\x7fELF\x01\x01':
        raise ValueError(f'{label} is not a little-endian ELF32 executable: {path}')
    return data


def verify_static_arm32(data, label):
    kind, machine = struct.unpack_from('<HH', data, 16)
    if kind != 2 or machine != ARM_MACHINE:
        raise ValueError(f'{label} must be an ARM32 executable')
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


def verify_aligned_arm32(data, label):
    verify_static_arm32(data, label)
    alignments = load_alignments(data)
    if (not all(alignment >= PAGE_SIZE and alignment & (alignment - 1) == 0 for alignment in alignments)
            or not load_segments_congruent(data)):
        raise ValueError(f'{label} is not 16 KB aligned and congruent')


def verify_candidate(path):
    verify_loader(read_elf(path, 'candidate loader'), 'arm64-v8a')


def verify_shipped(path):
    # Permit the original APK as a historical comparison input. The Play packaging
    # workflow separately requires 16 KB alignment and exact source-built bytes.
    verify_static_arm32(read_elf(path, 'shipped loader'), 'shipped loader')


def verify_installed_bytes(apk, shipped):
    member = 'lib/arm64-v8a/libopencode_android_proot_loader32.so'
    with ZipFile(apk) as archive:
        entries = [entry for entry in archive.infolist() if entry.filename == member]
        if len(entries) != 1 or entries[0].file_size > MAX_ELF_BYTES:
            raise ValueError(f'APK has a missing, duplicate, or oversized {member}')
        if archive.read(entries[0]) != shipped.read_bytes():
            raise ValueError('Installed ARM32 loader bytes differ from the verified APK')


def verify_guest(path):
    data = read_elf(path, 'guest fixture')
    verify_aligned_arm32(data, 'guest fixture')
    if data.count(SENTINEL) != 1:
        raise ValueError(f'guest fixture must contain exactly one sentinel: {SENTINEL!r}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--candidate', type=Path, help='16 KB-aligned ARM32 PRoot loader candidate')
    parser.add_argument('--shipped', type=Path, help='ARM32 loader extracted from the installed APK')
    parser.add_argument('--guest', type=Path, help='16 KB-aligned ARM32 guest fixture')
    parser.add_argument('--apk', type=Path, help='Verified APK used to install the shipped loader')
    args = parser.parse_args()
    if args.apk and not args.shipped:
        parser.error('--apk requires --shipped')
    if not any((args.candidate, args.shipped, args.guest)):
        parser.error('at least one input is required')
    try:
        if args.shipped:
            verify_shipped(args.shipped)
            if args.apk:
                verify_installed_bytes(args.apk, args.shipped)
            print(f'PASS shipped loader: {args.shipped}')
        if args.candidate:
            verify_candidate(args.candidate)
            print(f'PASS candidate loader: {args.candidate}')
        if args.guest:
            verify_guest(args.guest)
            print(f'PASS guest fixture: {args.guest}')
    except (BadZipFile, OSError, ValueError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
