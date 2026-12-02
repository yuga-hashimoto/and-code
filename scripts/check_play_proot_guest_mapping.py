#!/usr/bin/env python3
"""Model PRoot's ELF mapping and detect guest-page/offset skew.

PRoot's ``src/execve/enter.c:add_mapping()`` rounds both the guest
``p_vaddr`` and ``p_offset`` down to the *host* page size, then the
32-bit loader maps that window from the rounded file offset.  The guest
address is preserved only when ``(p_offset - p_vaddr)`` is congruent
modulo the host page size.  A 4 KB Linux guest is not necessarily 16 KB
congruent, so on a 16 KB host its segments can be placed at the wrong
address.

This is a research/verification helper.  It does not run or replace a
loader and it does not relax the 16 KB ELF gate.  It inspects ELF headers
and PRoot's rounding arithmetic only: it cannot verify that anonymous
pages are really zero-cleared, that the resulting image is executable, or
that the guest starts.

Rounded file-backed and anonymous zero-fill windows are checked for
overlap conservatively.  Even if some loader/layout could tolerate an
overlap, this research checker reports it as a failure because a later
MAP_FIXED mapping can replace an earlier one.
"""
import argparse
from dataclasses import dataclass, replace
import json
from pathlib import Path
import struct
import sys

MAX_ELF_BYTES = 128 * 1024 * 1024
MIN_HOST_PAGE_SIZE = 4096
MAX_HOST_PAGE_SIZE = 1024 * 1024
MACHINES = {
    3: 'x86',
    40: 'ARM',
    62: 'x86_64',
    183: 'AArch64',
}


class ElfError(ValueError):
    """The input is not a supported ELF image."""


@dataclass(frozen=True)
class Segment:
    index: int
    offset: int
    vaddr: int
    filesz: int
    memsz: int
    flags: int
    align: int


@dataclass(frozen=True)
class Mapping:
    segment: Segment
    addr: int
    offset: int
    length: int
    skew: int
    clear_length: int
    anon_addr: int
    anon_length: int
    errors: tuple[str, ...]

    @property
    def ok(self) -> bool:
        return not self.errors


def _read_exact_header(data: bytes, endian: str, is_64: bool) -> tuple[int, int, int]:
    if len(data) < (64 if is_64 else 52):
        raise ElfError('truncated ELF header')
    if is_64:
        phoff = struct.unpack_from(endian + 'Q', data, 32)[0]
        entsize, count = struct.unpack_from(endian + 'HH', data, 54)
        minimum = 56
    else:
        phoff = struct.unpack_from(endian + 'I', data, 28)[0]
        entsize, count = struct.unpack_from(endian + 'HH', data, 42)
        minimum = 32
    if not count or entsize < minimum:
        raise ElfError('ELF has no usable program header table')
    if phoff + count * entsize > len(data):
        raise ElfError('truncated ELF program header table')
    return phoff, entsize, count


def parse_elf(data: bytes) -> tuple[int, int, list[Segment]]:
    """Return (ELF class bits, e_machine, PT_LOAD segments)."""
    if len(data) < 52 or data[:4] != b'\x7fELF':
        raise ElfError('not an ELF file')
    elf_class, encoding = data[4], data[5]
    if elf_class not in (1, 2) or encoding not in (1, 2):
        raise ElfError('unsupported ELF class or byte order')
    if data[6] != 1:
        raise ElfError('unsupported ELF version')
    is_64 = elf_class == 2
    endian = '<' if encoding == 1 else '>'
    bits = 64 if is_64 else 32
    word_limit = 1 << bits
    machine = struct.unpack_from(endian + 'H', data, 18)[0]
    if machine not in MACHINES:
        raise ElfError(f'unsupported ELF machine {machine}')
    phoff, entsize, count = _read_exact_header(data, endian, is_64)
    segments: list[Segment] = []
    for index in range(count):
        position = phoff + index * entsize
        if is_64:
            kind, flags, offset, vaddr, _paddr, filesz, memsz, align = struct.unpack_from(
                endian + 'IIQQQQQQ', data, position)
        else:
            kind, offset, vaddr, _paddr, filesz, memsz, flags, align = struct.unpack_from(
                endian + 'IIIIIIII', data, position)
        if kind != 1:
            continue
        if filesz > memsz:
            raise ElfError(f'PT_LOAD[{index}] has p_filesz > p_memsz')
        if offset > len(data) or filesz > len(data) - offset:
            raise ElfError(f'PT_LOAD[{index}] extends past the end of the file')
        if vaddr + filesz >= word_limit:
            raise ElfError(f'PT_LOAD[{index}] virtual address range wraps')
        if vaddr + memsz >= word_limit:
            raise ElfError(f'PT_LOAD[{index}] virtual address range wraps')
        if align and (align & (align - 1)):
            raise ElfError(f'PT_LOAD[{index}] p_align is not a power of two')
        segments.append(Segment(index, offset, vaddr, filesz, memsz, flags, align))
    if not segments:
        raise ElfError('ELF has no PT_LOAD segments')
    return bits, machine, segments


def model_mapping(segment: Segment, host_page_size: int, bits: int) -> Mapping:
    """Reproduce PRoot's add_mapping() arithmetic for one PT_LOAD."""
    word_limit = 1 << bits
    word_mask = word_limit - 1
    if host_page_size < MIN_HOST_PAGE_SIZE or host_page_size > MAX_HOST_PAGE_SIZE:
        raise ValueError('host page size is outside the supported range')
    if host_page_size & (host_page_size - 1):
        raise ValueError('host page size is not a power of two')

    page_mask = ~(host_page_size - 1) & word_mask
    addr = segment.vaddr & page_mask
    offset = segment.offset & page_mask
    file_window_end = segment.vaddr + segment.filesz + host_page_size
    if file_window_end >= word_limit:
        raise ElfError(f'PT_LOAD[{segment.index}] mapped window wraps')
    end = file_window_end & page_mask
    if end <= addr:
        raise ElfError(f'PT_LOAD[{segment.index}] mapped window wraps')
    length = end - addr
    skew = (addr - offset) - (segment.vaddr - segment.offset)
    clear_length = (end - segment.vaddr - segment.filesz
                    if segment.memsz > segment.filesz else 0)
    anon_start = end
    mem_window_end = segment.vaddr + segment.memsz + host_page_size
    if mem_window_end >= word_limit:
        raise ElfError(f'PT_LOAD[{segment.index}] anonymous zero-fill window wraps')
    anon_end = mem_window_end & page_mask
    anon_length = max(0, anon_end - anon_start)

    errors: list[str] = []
    if addr > segment.vaddr:
        errors.append('PRoot mapping starts above p_vaddr')
    if segment.vaddr + segment.filesz > addr + length:
        errors.append('PRoot mapping does not cover the file-backed bytes')
    if addr % host_page_size:
        errors.append('PRoot address is not host-page aligned')
    if offset % host_page_size:
        errors.append('PRoot file offset is not host-page aligned')
    if length % host_page_size:
        errors.append('PRoot mapping length is not host-page aligned')
    if clear_length < 0 or clear_length > length:
        errors.append('invalid zero-fill length')
    if anon_length:
        if anon_start % host_page_size or anon_end % host_page_size:
            errors.append('anonymous zero-fill tail is not host-page aligned')
        if anon_start > segment.vaddr + segment.memsz:
            errors.append('anonymous zero-fill tail starts past p_memsz')
    if skew:
        errors.append(
            f'guest address 0x{segment.vaddr:x} reads file offset '
            f'0x{segment.offset - skew:x} instead of 0x{segment.offset:x} '
            f'(skew {_signed_hex(skew)})')

    return Mapping(segment, addr, offset, length, skew, clear_length,
                   anon_start, anon_length, tuple(errors))


def _rounded_overlap_errors(mappings: list[Mapping]) -> dict[int, list[str]]:
    """Return conservative overlap errors for rounded PRoot mapping windows.

    PRoot maps both the file-backed window and, when p_memsz exceeds
    p_filesz, an anonymous zero-fill tail using MAP_FIXED.  Two rounded
    windows can overlap even when every segment individually has zero
    skew, so a later RW mapping may silently replace an earlier RX one.
    Compare half-open ranges and fail both PT_LOADs on any overlap.
    """
    windows: list[tuple[int, int, int, str]] = []
    for mapping in mappings:
        if mapping.length:
            windows.append((mapping.addr, mapping.addr + mapping.length,
                            mapping.segment.index, 'file-backed'))
        if mapping.anon_length:
            windows.append((mapping.anon_addr,
                            mapping.anon_addr + mapping.anon_length,
                            mapping.segment.index, 'anonymous zero-fill'))

    errors: dict[int, list[str]] = {}
    for position, first in enumerate(windows):
        first_start, first_end, first_index, first_kind = first
        for second in windows[position + 1:]:
            second_start, second_end, second_index, second_kind = second
            if first_start >= second_end or second_start >= first_end:
                continue
            first_overlap = (
                f'PRoot {first_kind} mapping '
                f'[0x{first_start:x},0x{first_end:x}) overlaps '
                f'PT_LOAD[{second_index}] {second_kind} mapping '
                f'[0x{second_start:x},0x{second_end:x})')
            second_overlap = (
                f'PRoot {second_kind} mapping '
                f'[0x{second_start:x},0x{second_end:x}) overlaps '
                f'PT_LOAD[{first_index}] {first_kind} mapping '
                f'[0x{first_start:x},0x{first_end:x})')
            errors.setdefault(first_index, []).append(first_overlap)
            if second_index != first_index:
                errors.setdefault(second_index, []).append(second_overlap)
    return errors


def _signed_hex(value: int) -> str:
    return f'-0x{-value:x}' if value < 0 else f'0x{value:x}'


def inspect(path: Path, host_page_size: int) -> dict:
    try:
        if not path.is_file():
            raise ElfError(f'not a regular file: {path}')
        if path.stat().st_size > MAX_ELF_BYTES:
            raise ElfError(f'file is larger than {MAX_ELF_BYTES} bytes')
        data = path.read_bytes()
        bits, machine, segments = parse_elf(data)
        mappings = [model_mapping(segment, host_page_size, bits) for segment in segments]
        overlap_errors = _rounded_overlap_errors(mappings)
        if overlap_errors:
            mappings = [
                replace(
                    mapping,
                    errors=mapping.errors
                    + tuple(overlap_errors.get(mapping.segment.index, ())))
                for mapping in mappings
            ]
    except (OSError, ElfError, ValueError, struct.error) as error:
        return {'path': str(path), 'ok': False, 'error': str(error)}
    return {
        'path': str(path),
        'ok': all(mapping.ok for mapping in mappings),
        'elf_class': bits,
        'machine': MACHINES[machine],
        'host_page_size': host_page_size,
        'segments': [
            {
                'index': mapping.segment.index,
                'p_offset': mapping.segment.offset,
                'p_vaddr': mapping.segment.vaddr,
                'p_filesz': mapping.segment.filesz,
                'p_memsz': mapping.segment.memsz,
                'p_align': mapping.segment.align,
                'proot_addr': mapping.addr,
                'proot_offset': mapping.offset,
                'proot_length': mapping.length,
                'skew': mapping.skew,
                'clear_length': mapping.clear_length,
                'errors': list(mapping.errors),
            }
            for mapping in mappings
        ],
        'mappings': mappings,
    }


def _print_result(result: dict) -> None:
    if 'error' in result:
        print(f'ERROR {result["path"]}: {result["error"]}', file=sys.stderr)
        return
    status = 'PASS' if result['ok'] else 'FAIL'
    print(f'{status} {result["path"]}: ELF{result["elf_class"]} {result["machine"]} '
          f'host_page_size={result["host_page_size"]}')
    for mapping in result['mappings']:
        segment = mapping.segment
        print(f'  {"PASS" if mapping.ok else "FAIL"} PT_LOAD[{segment.index}] '
              f'p_offset=0x{segment.offset:x} p_vaddr=0x{segment.vaddr:x} '
              f'p_filesz=0x{segment.filesz:x} p_memsz=0x{segment.memsz:x} '
              f'p_align=0x{segment.align:x}')
        print(f'       PRoot addr=0x{mapping.addr:x} offset=0x{mapping.offset:x} '
              f'length=0x{mapping.length:x} skew={_signed_hex(mapping.skew)} '
              f'clear=0x{mapping.clear_length:x}')
        for error in mapping.errors:
            print(f'       {error}')


def main() -> int:
    parser = argparse.ArgumentParser(
        description=__doc__,
        epilog='This checker does not verify zero-clearing of anonymous pages, '
               'overall executability, or that the guest starts. Overlapping '
               'rounded mapping windows are failed conservatively.')
    parser.add_argument('images', nargs='+', type=Path,
                        help='ELF image (candidate loader or guest executable)')
    parser.add_argument('--host-page-size', type=int, default=16384,
                        help='PRoot host page size used by enter.c (default: 16384)')
    parser.add_argument('--json', action='store_true', help='emit machine-readable results')
    args = parser.parse_args()
    try:
        if args.host_page_size & (args.host_page_size - 1):
            raise ValueError('--host-page-size must be a power of two')
        results = [inspect(path, args.host_page_size) for path in args.images]
    except (OSError, ValueError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps({
            'host_page_size': args.host_page_size,
            'images': [
                {key: value for key, value in result.items() if key != 'mappings'}
                for result in results
            ],
        }, indent=2, sort_keys=True))
    else:
        for result in results:
            _print_result(result)
    if any('error' in result for result in results):
        return 2
    return 0 if all(result['ok'] for result in results) else 1


if __name__ == '__main__':
    sys.exit(main())
