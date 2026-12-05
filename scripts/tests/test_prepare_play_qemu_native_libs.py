import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/prepare_play_qemu_native_libs.py'


def elf64_with_needed():
    data = bytearray(512)
    data[:16] = b'\x7fELF\x02\x01\x01' + bytes(9)
    struct.pack_into('<H', data, 18, 62)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<HH', data, 54, 56, 2)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 4, 0, 0x10000, 0, len(data), len(data), 0x4000)
    struct.pack_into('<IIQQQQQQ', data, 120, 2, 4, 256, 0x10100, 0, 64, 64, 8)
    strings = b'\0libexample.so.1\0'
    data[320:320 + len(strings)] = strings
    struct.pack_into('<qQqQqQqQ', data, 256, 5, 0x10140, 10, len(strings), 1, 1, 0, 0)
    return bytes(data)


class QemuElfInspectionTest(unittest.TestCase):
    def test_reads_needed_library_from_elf_dynamic_table(self):
        with tempfile.TemporaryDirectory() as tmp:
            elf = Path(tmp) / 'example.so'
            elf.write_bytes(elf64_with_needed())
            result = subprocess.run([sys.executable, str(SCRIPT), '--inspect', str(elf)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(['libexample.so.1'], json.loads(result.stdout))

    def test_rejects_wrong_cpu_architecture(self):
        with tempfile.TemporaryDirectory() as tmp:
            elf = Path(tmp) / 'arm.so'
            data = bytearray(elf64_with_needed())
            struct.pack_into('<H', data, 18, 183)
            elf.write_bytes(data)
            result = subprocess.run([sys.executable, str(SCRIPT), '--inspect', str(elf)], capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)

    def test_rejects_truncated_elf_instead_of_accepting_missing_dependencies(self):
        with tempfile.TemporaryDirectory() as tmp:
            elf = Path(tmp) / 'bad.so'
            elf.write_bytes(elf64_with_needed()[:150])
            result = subprocess.run([sys.executable, str(SCRIPT), '--inspect', str(elf)], capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)


if __name__ == '__main__':
    unittest.main()
