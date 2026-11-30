import importlib.util
import io
from pathlib import Path
import struct
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
spec = importlib.util.spec_from_file_location('loader32', ROOT / 'scripts/prepare_play_proot_loader32.py')
loader = importlib.util.module_from_spec(spec)
spec.loader.exec_module(loader)


def elf32(machine, entry, alignment=16384, offset=0, address=None):
    data = bytearray(84)
    data[:16] = b'\x7fELF\x01\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, 2, machine)
    struct.pack_into('<I', data, 24, entry)
    struct.pack_into('<I', data, 28, 52)
    struct.pack_into('<HH', data, 42, 32, 1)
    if address is None:
        address = entry
    struct.pack_into('<IIIIIIII', data, 52, 1, offset, address, address, 84, 84, 5, alignment)
    struct.pack_into('<I', data, 80, alignment)
    return bytes(data)


class LoaderVerificationTest(unittest.TestCase):
    def test_accepts_expected_arm_and_x86_loaders(self):
        loader.verify_loader(elf32(40, 0x20000000), 'arm64-v8a')
        loader.verify_loader(elf32(3, 0xa0000000), 'x86_64')

    def test_rejects_wrong_architecture_entry_and_alignment(self):
        for payload, abi in (
            (elf32(3, 0xa0000000), 'arm64-v8a'),
            (elf32(40, 0x20000004), 'arm64-v8a'),
            (elf32(3, 0xa0000000, alignment=4096), 'x86_64'),
            (elf32(3, 0xa0000000, offset=4096), 'x86_64'),
            (b'not ELF', 'x86_64'),
        ):
            with self.subTest(abi=abi, size=len(payload)), self.assertRaises(ValueError):
                loader.verify_loader(payload, abi)

    def test_rejects_source_archive_with_wrong_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / 'source.zip'
            archive.write_bytes(b'not the pinned source')
            with self.assertRaises(ValueError):
                loader.read_source(archive)

    def test_source_extraction_rejects_parent_traversal(self):
        payload = io.BytesIO()
        with zipfile.ZipFile(payload, 'w') as archive:
            archive.writestr('proot-5.1.107.102/src/../../outside', b'bad')
        with tempfile.TemporaryDirectory() as directory, self.assertRaises(ValueError):
            loader.extract_source(payload.getvalue(), Path(directory))

    def test_rejects_unknown_abi(self):
        with self.assertRaises(ValueError):
            loader.verify_loader(elf32(40, 0x20000000), 'other')


if __name__ == '__main__':
    unittest.main()
