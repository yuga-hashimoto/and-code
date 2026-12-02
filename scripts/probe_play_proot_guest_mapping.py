#!/usr/bin/env python3
"""Execute PRoot's guest mapping window with host mmap and verify placement.

This is the runnable counterpart to check_play_proot_guest_mapping.py.
For each PT_LOAD it computes the address/file-offset window that PRoot's
``add_mapping()`` would use, maps a temporary copy of the ELF at that
window, and checks that the bytes a guest would see at ``p_vaddr`` are
the bytes from ``p_offset``.  A nonzero skew is therefore observed as a
real mmap mismatch, not just an arithmetic assertion.

The probe uses a temporary copy only.  It does not execute the guest, a
loader, adb, or a VM.
"""
import argparse
import mmap
import os
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_play_proot_guest_mapping as checker

MAX_SAMPLES = 4


def _sample_positions(filesz: int) -> list[int]:
    if filesz <= 0:
        return []
    return sorted({0, min(filesz - 1, 1), min(filesz - 1, 16), filesz - 1})


def _probe_mapping(data: bytes, mapping: checker.Mapping,
                   granularity: int) -> tuple[list[str], int]:
    segment = mapping.segment
    if segment.filesz == 0:
        return [], 0
    map_offset = mapping.offset - (mapping.offset % granularity)
    delta = mapping.offset - map_offset
    map_length = mapping.length + delta
    expected_end = segment.offset + segment.filesz
    need = max(map_offset + map_length, expected_end, 1)
    base = delta + (segment.vaddr - mapping.addr)

    failures: list[str] = []
    samples = 0
    with tempfile.TemporaryDirectory() as temporary:
        image = Path(temporary) / 'image'
        image.write_bytes(data + b'\0' * (need - len(data)))
        fd = os.open(image, os.O_RDONLY)
        try:
            mapped = mmap.mmap(fd, map_length, prot=mmap.PROT_READ,
                               flags=mmap.MAP_PRIVATE, offset=map_offset)
        finally:
            os.close(fd)
        try:
            for position in _sample_positions(segment.filesz):
                guest_position = base + position
                if guest_position < 0 or guest_position >= map_length:
                    failures.append(
                        f'PT_LOAD[{segment.index}] guest offset '
                        f'0x{segment.vaddr + position:x} is outside the mapped window')
                    continue
                expected = data[segment.offset + position]
                actual = mapped[guest_position]
                samples += 1
                if actual != expected:
                    mapped_file_offset = map_offset + guest_position
                    failures.append(
                        f'PT_LOAD[{segment.index}] guest=0x{segment.vaddr + position:x} '
                        f'expected file 0x{segment.offset + position:x}=0x{expected:02x}, '
                        f'got file 0x{mapped_file_offset:x}=0x{actual:02x} '
                        f'(skew {checker._signed_hex(mapping.skew)})')
        finally:
            mapped.close()
    return failures, samples


def _static_failures(result: dict) -> list[str]:
    return [
        f'PT_LOAD[{mapping.segment.index}] {error}'
        for mapping in result['mappings']
        for error in mapping.errors
    ]


def probe(path: Path, host_page_size: int) -> dict:
    result = checker.inspect(path, host_page_size)
    if 'error' in result:
        return result
    static_ok = result['ok']
    static_failures = _static_failures(result)
    try:
        data = path.read_bytes()
        granularity = mmap.ALLOCATIONGRANULARITY
        mmap_failures: list[str] = []
        samples = 0
        for mapping in result['mappings']:
            mapping_failures, mapping_samples = _probe_mapping(data, mapping, granularity)
            mmap_failures.extend(mapping_failures)
            samples += mapping_samples
    except (OSError, ValueError) as error:
        return {'path': str(path), 'ok': False, 'error': str(error)}
    mmap_ok = not mmap_failures
    return {
        'path': str(path),
        'ok': static_ok and mmap_ok,
        'static_ok': static_ok,
        'mmap_ok': mmap_ok,
        'host_page_size': host_page_size,
        'mmap_granularity': granularity,
        'samples': samples,
        'static_failures': static_failures,
        'mmap_failures': mmap_failures,
        'failures': static_failures + mmap_failures,
        'mappings': result['mappings'],
    }


def _print_result(result: dict) -> None:
    if 'error' in result:
        print(f'ERROR {result["path"]}: {result["error"]}', file=sys.stderr)
        return
    status = 'PASS' if result['ok'] else 'FAIL'
    print(f'{status} {result["path"]}: host_page_size={result["host_page_size"]} '
          f'mmap_granularity={result["mmap_granularity"]} samples={result["samples"]}')
    print(f'  static: {"PASS" if result["static_ok"] else "FAIL"}')
    for failure in result['static_failures']:
        print(f'    {failure}')
    print(f'  mmap: {"PASS" if result["mmap_ok"] else "FAIL"} '
          f'samples={result["samples"]}')
    for failure in result['mmap_failures']:
        print(f'    {failure}')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('images', nargs='+', type=Path,
                        help='ELF image (candidate loader or guest executable)')
    parser.add_argument('--host-page-size', type=int, default=16384,
                        help='PRoot host page size used by enter.c (default: 16384)')
    args = parser.parse_args()
    try:
        if args.host_page_size & (args.host_page_size - 1):
            raise ValueError('--host-page-size must be a power of two')
        results = [probe(path, args.host_page_size) for path in args.images]
    except (OSError, ValueError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 2
    for result in results:
        _print_result(result)
    if any('error' in result for result in results):
        return 2
    return 0 if all(result['ok'] for result in results) else 1


if __name__ == '__main__':
    sys.exit(main())
