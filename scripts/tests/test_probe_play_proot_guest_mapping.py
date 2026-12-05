import hashlib
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))

import probe_play_proot_guest_mapping as probe

X86 = 3
ARM = 40


def elf32(machine, second_vaddr, size=0x5000, bytes_at=None):
    data = bytearray(size)
    data[:16] = b'\x7fELF\x01\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, 2, machine)
    struct.pack_into('<I', data, 20, 1)
    struct.pack_into('<I', data, 24, 0x400000)
    struct.pack_into('<I', data, 28, 52)
    struct.pack_into('<H', data, 40, 52)
    struct.pack_into('<HH', data, 42, 32, 2)
    struct.pack_into('<IIIIIIII', data, 52, 1, 0, 0x400000, 0x400000, 0xC8, 0xC8, 5, 0x1000)
    struct.pack_into('<IIIIIIII', data, 84, 1, 0xC8, second_vaddr, second_vaddr,
                     0x1F, 0x1F, 5, 0x1000)
    for offset, value in (bytes_at or {}).items():
        data[offset] = value
    return bytes(data)


def elf64(size=0x100000, bytes_at=None):
    data = bytearray(size)
    data[:16] = b'\x7fELF\x02\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, 2, 62)
    struct.pack_into('<I', data, 20, 1)
    struct.pack_into('<Q', data, 24, 0x10000)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<H', data, 52, 64)
    struct.pack_into('<HH', data, 54, 56, 2)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 4, 0, 0, 0, 0x5B40, 0x5B40, 0x1000)
    struct.pack_into('<IIQQQQQQ', data, 120, 1, 6, 0xC0830, 0xC1830, 0xC1830,
                     0x3800, 0x4328, 0x1000)
    for offset, value in (bytes_at or {}).items():
        data[offset] = value
    return bytes(data)


def sample_match_skew_elf():
    """A 4 KB-congruent guest whose sampled bytes alias the skewed mmap window.

    With a -0x1000 skew PRoot maps guest 0x4010c8 to file 0x10c8 instead of
    0xc8.  The sampled positions happen to hold the same byte values at both
    file offsets, so an mmap-only success check would report PASS.
    """
    return elf32(X86, 0x4010C8, bytes_at={
        0xC8: 0xB8, 0xC9: 0x5A, 0xD8: 0x6B, 0xE6: 0x7C,
        0x10C8: 0xB8, 0x10C9: 0x5A, 0x10D8: 0x6B, 0x10E6: 0x7C,
    })


class MmapProbeTest(unittest.TestCase):
    def probe(self, data):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(data)
            return probe.probe(path, 16384)

    def test_probe_passes_16k_x86_guest(self):
        result = self.probe(elf32(X86, 0x4040C8, bytes_at={0xC8: 0xB8}))
        self.assertTrue(result['ok'], result)
        self.assertGreater(result['samples'], 0)

    def test_probe_observes_4k_x86_skew(self):
        result = self.probe(elf32(X86, 0x4010C8, bytes_at={0xC8: 0xB8}))
        self.assertFalse(result['ok'])
        self.assertTrue(any('expected file 0xc8=0xb8' in item for item in result['failures']),
                        result['failures'])
        self.assertTrue(any('got file 0x10c8=0x00' in item for item in result['failures']),
                        result['failures'])

    def test_probe_passes_16k_arm_guest(self):
        result = self.probe(elf32(ARM, 0x140C8, bytes_at={0xC8: 0xB8}))
        self.assertTrue(result['ok'], result)

    def test_probe_observes_4k_arm_skew(self):
        result = self.probe(elf32(ARM, 0x110C8, bytes_at={0xC8: 0xB8}))
        self.assertFalse(result['ok'])
        self.assertIn('skew -0x1000', ' '.join(result['failures']))

    def test_probe_observes_64bit_rw_segment_skew(self):
        result = self.probe(elf64(bytes_at={0xC0830: 0xB8}))
        self.assertFalse(result['ok'])
        self.assertIn('skew -0x1000', ' '.join(result['failures']))

    def test_probe_fails_static_skew_when_samples_match(self):
        result = self.probe(sample_match_skew_elf())
        self.assertFalse(result['ok'])
        self.assertFalse(result['static_ok'])
        self.assertTrue(result['mmap_ok'], result['mmap_failures'])
        self.assertGreater(result['samples'], 0)
        self.assertEqual([], result['mmap_failures'])
        self.assertTrue(any('skew -0x1000' in item
                            for item in result['static_failures']),
                        result['static_failures'])

    def test_probe_does_not_modify_input(self):
        data = elf32(X86, 0x4010C8, bytes_at={0xC8: 0xB8})
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(data)
            before = hashlib.sha256(path.read_bytes()).hexdigest()
            result = probe.probe(path, 16384)
            after = hashlib.sha256(path.read_bytes()).hexdigest()
        self.assertFalse(result['ok'])
        self.assertEqual(before, after)

    def test_cli_returns_nonzero_for_skew(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(elf32(X86, 0x4010C8, bytes_at={0xC8: 0xB8}))
            result = subprocess.run(
                [sys.executable, str(ROOT / 'scripts/probe_play_proot_guest_mapping.py'),
                 str(path)],
                capture_output=True, text=True,
            )
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('FAIL', result.stdout)
        self.assertIn('skew -0x1000', result.stdout)

    def test_cli_reports_static_and_mmap_verdicts_separately(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'image'
            path.write_bytes(sample_match_skew_elf())
            result = subprocess.run(
                [sys.executable, str(ROOT / 'scripts/probe_play_proot_guest_mapping.py'),
                 str(path)],
                capture_output=True, text=True,
            )
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('static: FAIL', result.stdout)
        self.assertIn('mmap: PASS', result.stdout)
        self.assertIn('skew -0x1000', result.stdout)


if __name__ == '__main__':
    unittest.main()
