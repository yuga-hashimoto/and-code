import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))

import check_play_proot_guest_mapping as checker

X86 = 3
ARM = 40
X86_64 = 62


def elf32(machine=X86, segments=(), size=0x5000, bytes_at=None):
    data = bytearray(size)
    data[:16] = b'\x7fELF\x01\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, 2, machine)
    struct.pack_into('<I', data, 20, 1)
    struct.pack_into('<I', data, 24, 0x400000)
    struct.pack_into('<I', data, 28, 52)
    struct.pack_into('<H', data, 40, 52)
    struct.pack_into('<HH', data, 42, 32, len(segments))
    for index, (offset, vaddr, filesz, memsz, flags, align) in enumerate(segments):
        struct.pack_into('<IIIIIIII', data, 52 + index * 32,
                         1, offset, vaddr, vaddr, filesz, memsz, flags, align)
    for offset, value in (bytes_at or {}).items():
        data[offset] = value
    return bytes(data)


def elf64(machine=X86_64, segments=(), size=0x20000, bytes_at=None):
    data = bytearray(size)
    data[:16] = b'\x7fELF\x02\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, 2, machine)
    struct.pack_into('<I', data, 20, 1)
    struct.pack_into('<Q', data, 24, 0x10000)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<H', data, 52, 64)
    struct.pack_into('<H', data, 54, 56)
    struct.pack_into('<H', data, 56, len(segments))
    for index, (offset, vaddr, filesz, memsz, flags, align) in enumerate(segments):
        struct.pack_into('<IIQQQQQQ', data, 64 + index * 56,
                         1, flags, offset, vaddr, vaddr, filesz, memsz, align)
    for offset, value in (bytes_at or {}).items():
        data[offset] = value
    return bytes(data)


def guest_segments(second_vaddr, align=None):
    if align is None:
        align = 0x4000 if second_vaddr % 0x4000 == 0 else 0x1000
    return (
        (0, 0x400000, 0xC8, 0xC8, 5, align),
        (0xC8, second_vaddr, 0x1F, 0x1F, 5, align),
    )


class MappingModelTest(unittest.TestCase):
    def inspect(self, data, host_page_size=16384):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(data)
            return checker.inspect(path, host_page_size)

    def test_16k_congruent_x86_guest_passes(self):
        result = self.inspect(elf32(segments=guest_segments(0x4040C8)))
        self.assertTrue(result['ok'], result)
        self.assertEqual('x86', result['machine'])
        self.assertTrue(all(not segment['errors'] for segment in result['segments']))

    def test_4k_x86_guest_reports_minus_4k_skew(self):
        result = self.inspect(elf32(segments=guest_segments(0x4010C8)))
        self.assertFalse(result['ok'])
        segment = result['segments'][1]
        self.assertEqual(-0x1000, segment['skew'])
        self.assertIn('0x10c8', ' '.join(segment['errors']))
        self.assertEqual(0x400000, segment['proot_addr'])
        self.assertEqual(0, segment['proot_offset'])

    def test_16k_congruent_arm_guest_passes(self):
        result = self.inspect(elf32(machine=ARM, segments=guest_segments(0x140C8, align=0x4000)))
        self.assertTrue(result['ok'], result)
        self.assertEqual('ARM', result['machine'])

    def test_4k_arm_guest_reports_minus_4k_skew(self):
        result = self.inspect(elf32(machine=ARM, segments=guest_segments(0x110C8)))
        self.assertFalse(result['ok'])
        meaningful = [segment for segment in result['segments'] if segment['errors']]
        self.assertEqual(1, len(meaningful))
        self.assertEqual(-0x1000, meaningful[0]['skew'])

    def test_4k_alignment_is_not_itself_a_failure(self):
        # p_align stays 0x1000, but p_offset and p_vaddr are still
        # congruent modulo 16 KB, so PRoot's rounding preserves them.
        # Keep the rounded windows disjoint so this tests alignment only.
        segments = (
            (0, 0x400000, 0xC8, 0xC8, 5, 0x1000),
            (0x4000, 0x404000, 0x1F, 0x1F, 5, 0x1000),
        )
        result = self.inspect(elf32(segments=segments))
        self.assertTrue(result['ok'], result)
        self.assertEqual(0, result['segments'][1]['skew'])

    def test_rounded_rx_and_rw_overlap_fails_without_skew(self):
        # On a 16 KB host both congruent segments round to 0x400000:
        # the RX window is [0x400000,0x404000) and the RW window is the
        # same.  The later MAP_FIXED RW mapping would replace RX, so the
        # checker must fail even though both segments have zero skew.
        segments = (
            (0, 0x400000, 0x1000, 0x1000, 5, 0x1000),
            (0x1000, 0x401000, 0x1000, 0x1000, 6, 0x1000),
        )
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'], result)
        for segment in result['segments']:
            self.assertEqual(0, segment['skew'])
            self.assertEqual(0x400000, segment['proot_addr'])
            self.assertTrue(
                any('overlaps' in error and 'file-backed' in error
                    for error in segment['errors']), result)

    def test_anonymous_tail_overlapping_file_window_fails(self):
        # PT_LOAD[0] has an anonymous zero-fill tail
        # [0x404000,0x408000); PT_LOAD[1]'s rounded file window is the
        # same range.  Neither segment has skew, but the later file
        # mapping would replace the zero-fill tail.
        segments = (
            (0, 0x400000, 0x100, 0x5000, 5, 0x4000),
            (0x4000, 0x404000, 0x100, 0x100, 6, 0x4000),
        )
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'], result)
        for segment in result['segments']:
            self.assertEqual(0, segment['skew'])
        self.assertTrue(
            any('overlaps' in error and 'anonymous zero-fill' in error
                for error in result['segments'][0]['errors']), result)
        self.assertTrue(
            any('overlaps' in error and 'file-backed' in error
                for error in result['segments'][1]['errors']), result)

    def test_4k_host_page_makes_4k_guest_congruent(self):
        result = self.inspect(elf32(segments=guest_segments(0x4010C8)), host_page_size=4096)
        self.assertTrue(result['ok'], result)
        self.assertEqual(0x401000, result['segments'][1]['proot_addr'])

    def test_64bit_busybox_like_final_rw_segment_reports_skew(self):
        segments = (
            (0, 0, 0x5B40, 0x5B40, 4, 0x1000),
            (0xC0830, 0xC1830, 0x3800, 0x4328, 6, 0x1000),
        )
        result = self.inspect(elf64(segments=segments, size=0x100000))
        self.assertFalse(result['ok'])
        rw = result['segments'][1]
        self.assertEqual(-0x1000, rw['skew'])
        self.assertEqual(0xC0000, rw['proot_addr'])
        self.assertEqual(0xC0000, rw['proot_offset'])

    def test_truncated_elf_is_rejected(self):
        result = self.inspect(elf32(segments=guest_segments(0x4010C8))[:60])
        self.assertFalse(result['ok'])
        self.assertIn('truncated', result['error'])

    def test_zero_fill_tail_is_modeled_after_the_16k_page(self):
        segments = (
            (0, 0x400000, 0x100, 0x100, 5, 0x4000),
            (0x4434, 0xA0008434, 0xC, 0x3BCC, 6, 0x4000),
        )
        result = self.inspect(elf32(segments=segments, size=0x5000))
        self.assertTrue(result['ok'], result)
        tail = result['segments'][1]
        self.assertEqual(0x3BC0, tail['clear_length'])
        mapping = result['mappings'][1]
        self.assertEqual(0xA000C000, mapping.anon_addr)
        self.assertEqual(0x4000, mapping.anon_length)

    def test_elf32_memsz_past_address_space_fails_closed(self):
        segments = ((0, 0xFFFF0000, 0x100, 0x20000, 5, 0x4000),)
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'])
        self.assertIn('wraps', result['error'])

    def test_elf32_memsz_ending_at_top_of_address_space_fails_closed(self):
        segments = ((0, 0xFFFF0000, 0x100, 0x10000, 5, 0x4000),)
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'])
        self.assertIn('wraps', result['error'])

    def test_elf32_file_window_page_rounding_past_top_fails_closed(self):
        segments = ((0, 0xFFFFC000, 0x100, 0x100, 5, 0x4000),)
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'])
        self.assertIn('wraps', result['error'])

    def test_elf32_zero_fill_page_rounding_past_top_fails_closed(self):
        segments = ((0, 0xFFFF8000, 0x100, 0x4000, 5, 0x4000),)
        result = self.inspect(elf32(segments=segments))
        self.assertFalse(result['ok'])
        self.assertIn('wraps', result['error'])

    def test_elf32_last_page_window_below_top_passes(self):
        segments = ((0, 0xFFFF0000, 0x100, 0x8000, 5, 0x4000),)
        result = self.inspect(elf32(segments=segments))
        self.assertTrue(result['ok'], result)
        mapping = result['mappings'][0]
        self.assertEqual(0xFFFF4000, mapping.anon_addr)
        self.assertEqual(0x8000, mapping.anon_length)

    def test_elf64_memsz_past_address_space_fails_closed(self):
        segments = ((0, (1 << 64) - 0x100, 0x100, 0x200, 5, 0x1000),)
        result = self.inspect(elf64(segments=segments))
        self.assertFalse(result['ok'])
        self.assertIn('wraps', result['error'])

    def test_loader_candidate_like_fixture_passes(self):
        segments = (
            (0, 0x400000, 0xF4, 0xF4, 4, 0x4000),
            (0x4000, 0x20000000, 0x3F8, 0x3F8, 5, 0x4000),
        )
        result = self.inspect(elf32(machine=ARM, segments=segments))
        self.assertTrue(result['ok'], result)


class MappingCliTest(unittest.TestCase):
    def run_cli(self, data, *extra):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(data)
            return subprocess.run(
                [sys.executable, str(ROOT / 'scripts/check_play_proot_guest_mapping.py'),
                 str(path), *extra],
                capture_output=True, text=True,
            )

    def test_cli_fails_a_4k_guest(self):
        result = self.run_cli(elf32(segments=guest_segments(0x4010C8)))
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('FAIL', result.stdout)
        self.assertIn('skew=-0x1000', result.stdout)

    def test_cli_fails_rounded_rx_rw_overlap(self):
        segments = (
            (0, 0x400000, 0x1000, 0x1000, 5, 0x1000),
            (0x1000, 0x401000, 0x1000, 0x1000, 6, 0x1000),
        )
        result = self.run_cli(elf32(segments=segments))
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('overlaps', result.stdout)

    def test_cli_passes_a_16k_guest(self):
        result = self.run_cli(elf32(segments=guest_segments(0x4040C8)))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('PASS', result.stdout)

    def test_cli_json_reports_segment_details(self):
        result = self.run_cli(elf32(segments=guest_segments(0x4010C8)), '--json')
        self.assertEqual(1, result.returncode)
        payload = json.loads(result.stdout)
        self.assertFalse(payload['images'][0]['ok'])
        self.assertEqual(-0x1000, payload['images'][0]['segments'][1]['skew'])


if __name__ == '__main__':
    unittest.main()
