import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
spec = importlib.util.spec_from_file_location('arm32_probe', ROOT / 'scripts/check_play_arm32_probe.py')
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)

from test_run_play_proot_loader32_arm_research import SENTINEL, arm_elf


class Arm32ProbeVerificationTest(unittest.TestCase):
    def verify(self, name, payload):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / name
            path.write_bytes(payload)
            return path

    def test_accepts_aligned_candidate_guest_and_unaligned_shipped_loader(self):
        with tempfile.TemporaryDirectory() as directory:
            candidate = Path(directory) / 'candidate'
            guest = Path(directory) / 'guest'
            shipped = Path(directory) / 'shipped'
            candidate.write_bytes(arm_elf(entry=0x20000000, alignment=16384))
            guest.write_bytes(arm_elf(entry=0x10000, alignment=16384,
                                      sentinel=SENTINEL.encode() + b'\n'))
            shipped.write_bytes(arm_elf(entry=0x20000000, alignment=4096))
            probe.verify_candidate(candidate)
            probe.verify_guest(guest)
            probe.verify_shipped(shipped)

    def test_rejects_candidate_that_is_not_16_kb_aligned(self):
        with self.assertRaises(ValueError):
            probe.verify_candidate(self.verify('candidate', arm_elf(entry=0x20000000, alignment=4096)))

    def test_rejects_guest_with_wrong_architecture_or_alignment(self):
        for payload in (
            arm_elf(entry=0x10000, machine=3, sentinel=SENTINEL.encode() + b'\n'),
            arm_elf(entry=0x10000, alignment=4096, sentinel=SENTINEL.encode() + b'\n'),
        ):
            with self.subTest(size=len(payload)), self.assertRaises(ValueError):
                probe.verify_guest(self.verify('guest', payload))

    def test_rejects_guest_without_exactly_one_sentinel(self):
        for payload in (
            arm_elf(entry=0x10000),
            arm_elf(entry=0x10000, sentinel=SENTINEL.encode() + b'\n' + SENTINEL.encode() + b'\n'),
        ):
            with self.subTest(sentinel=payload.count(probe.SENTINEL)), self.assertRaises(ValueError):
                probe.verify_guest(self.verify('guest', payload))

    def test_rejects_non_elf_and_dynamic_program_headers(self):
        with self.assertRaises(ValueError):
            probe.verify_candidate(self.verify('candidate', b'not ELF'))

        dynamic = bytearray(arm_elf(entry=0x20000000, alignment=16384))
        dynamic[84:116] = b'\x02' + bytes(31)
        with self.assertRaises(ValueError):
            probe.verify_candidate(self.verify('candidate', bytes(dynamic)))


if __name__ == '__main__':
    unittest.main()
