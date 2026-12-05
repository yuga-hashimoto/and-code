import importlib.util
import io
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import unittest
import gzip
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
spec = importlib.util.spec_from_file_location('guest_elf', ROOT / 'scripts/check_play_guest_elf_alignment.py')
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)


def elf64(alignment):
    data = bytearray(120)
    data[:16] = b'\x7fELF\x02\x01\x01' + bytes(9)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<HH', data, 54, 56, 1)
    struct.pack_into('<I', data, 64, 1)
    struct.pack_into('<Q', data, 112, alignment)
    return bytes(data)


def qemu_elf(dependencies=(), alignment=16384):
    data = bytearray(1024)
    data[:16] = b'\x7fELF\x02\x01\x01' + bytes(9)
    struct.pack_into('<H', data, 18, 62)
    struct.pack_into('<Q', data, 32, 64)
    struct.pack_into('<HH', data, 54, 56, 2)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 4, 0, 0x10000, 0, len(data), len(data), alignment)
    dynamic_size = (3 + len(dependencies)) * 16
    struct.pack_into('<IIQQQQQQ', data, 120, 2, 4, 256, 0x10100, 0, dynamic_size, dynamic_size, 8)
    strings = bytearray(b'\0')
    offsets = []
    for dependency in dependencies:
        offsets.append(len(strings))
        strings.extend(dependency.encode('ascii') + b'\0')
    data[384:384 + len(strings)] = strings
    entries = [(5, 0x10180), (10, len(strings))] + [(1, offset) for offset in offsets] + [(0, 0)]
    for index, (tag, value) in enumerate(entries):
        struct.pack_into('<qQ', data, 256 + 16 * index, tag, value)
    return bytes(data)


def part(entries):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode='w') as archive:
        for name, payload in entries.items():
            item = tarfile.TarInfo(name)
            item.size = len(payload)
            archive.addfile(item, io.BytesIO(payload))
    return gzip.compress(out.getvalue(), mtime=0)


class GuestElfAuditTest(unittest.TestCase):
    def test_misaligned_offset_and_virtual_address_is_rejected(self):
        data = bytearray(elf64(16384))
        struct.pack_into('<Q', data, 72, 4096)
        report = checker.Report()
        report.record('base', 'bad', bytes(data))
        self.assertEqual(1, report.counts['base']['unaligned'])

    def test_scans_concatenated_alpine_package_streams(self):
        apk = part({'.SIGN.RSA.test': b'sig'}) + part({'.PKGINFO': b'info'}) + part({
            'usr/bin/aligned': elf64(16384), 'usr/bin/legacy': elf64(4096), 'etc/text': b'not ELF',
        })
        report = checker.Report()
        checker.scan_apk(apk, 'example.apk', report)
        self.assertEqual(1, report.counts['packages']['aligned'])
        self.assertEqual(1, report.counts['packages']['unaligned'])
        self.assertTrue(any('legacy' in item for item in report.examples))

    def test_emulated_x86_accepts_only_expected_64_bit_guest(self):
        data = bytearray(elf64(4096))
        struct.pack_into('<H', data, 18, 62)
        report = checker.Report(emulated_x86=True)
        report.record('base', 'x86_64', bytes(data))
        self.assertEqual(1, report.counts['base']['emulated'])

        wrong_cpu = bytearray(data)
        struct.pack_into('<H', wrong_cpu, 18, 183)
        with self.assertRaises(ValueError):
            report.record('base', 'arm64', bytes(wrong_cpu))
        wrong_class = bytearray(data)
        wrong_class[4] = 1
        with self.assertRaises(ValueError):
            report.record('base', '32bit', bytes(wrong_class))

    def test_emulated_x86_rejects_non_little_endian_and_truncated_elf(self):
        report = checker.Report(emulated_x86=True)
        data = bytearray(elf64(4096))
        struct.pack_into('<H', data, 18, 62)
        data[5] = 2
        with self.assertRaises(ValueError):
            report.record('base', 'wrong-endian', bytes(data))
        with self.assertRaises(ValueError):
            report.record('base', 'truncated', b'\x7fELF\x02\x01')

    def test_qemu_packaging_checks_dependencies_alignment_and_exact_artifact_contents(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            jni = root / 'x86_64'
            jni.mkdir()
            binaries = {
                'libandqemu.so': qemu_elf(['libandq00.so']),
                'libandq00.so': qemu_elf(),
            }
            for name, data in binaries.items():
                (jni / name).write_bytes(data)
            apk, aab = root / 'app.apk', root / 'app.aab'
            for artifact, prefix in ((apk, 'lib/x86_64/'), (aab, 'base/lib/x86_64/')):
                with zipfile.ZipFile(artifact, 'w') as archive:
                    for name, data in binaries.items():
                        archive.writestr(prefix + name, data)
            checker.verify_emulated_qemu(jni, apk, aab)

            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr('lib/x86_64/libandqemu.so', binaries['libandqemu.so'])
            with self.assertRaises(ValueError):
                checker.verify_emulated_qemu(jni, apk, aab)

            with zipfile.ZipFile(apk, 'w') as archive:
                for name, data in binaries.items():
                    archive.writestr('lib/x86_64/' + name, data[:-1] + bytes([data[-1] ^ 1]))
            with self.assertRaises(ValueError):
                checker.verify_emulated_qemu(jni, apk, aab)

            (jni / 'libandq00.so').unlink()
            with self.assertRaises(ValueError):
                checker.verify_emulated_qemu(jni, apk, aab)

    def test_qemu_packaging_rejects_unaligned_or_wrong_architecture(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            jni = root / 'x86_64'
            jni.mkdir()
            apk, aab = root / 'app.apk', root / 'app.aab'
            unaligned = qemu_elf(alignment=4096)
            wrong_cpu = bytearray(qemu_elf())
            struct.pack_into('<H', wrong_cpu, 18, 183)
            for data in (unaligned, bytes(wrong_cpu)):
                (jni / 'libandqemu.so').write_bytes(data)
                for artifact, prefix in ((apk, 'lib/x86_64/'), (aab, 'base/lib/x86_64/')):
                    with zipfile.ZipFile(artifact, 'w') as archive:
                        archive.writestr(prefix + 'libandqemu.so', data)
                with self.assertRaises(ValueError):
                    checker.verify_emulated_qemu(jni, apk, aab)

    def test_emulation_requires_all_artifact_proofs(self):
        result = subprocess.run(
            [sys.executable, str(Path(spec.origin)), '--runtime', '.', '--cache', '.', '--output',
             'unused.json', '--emulated-x86-qemu-jni', '.'],
            capture_output=True, text=True,
        )
        self.assertNotEqual(0, result.returncode)
        self.assertIn('requires the generated QEMU JNI directory, APK and AAB', result.stderr)

    def test_rejects_corrupt_package_stream(self):
        with self.assertRaises(ValueError):
            checker.scan_apk(b'not a gzip stream', 'bad.apk', checker.Report())


if __name__ == '__main__':
    unittest.main()
