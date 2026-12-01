import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / 'scripts/run_play_proot_loader32_arm_research.sh'
PACKAGE = 'com.yugahashimoto.andcode.play'
SENTINEL = 'andcode-loader32-arm-ok'
APP_DIR = f'/data/user/0/{PACKAGE}'
RELATIVE = 'cache/loader32-arm-proof.A1b2C3'
APK_PATH = 'package:/data/app/test==/base.apk'
NATIVE_DIR = '/data/app/test==/lib/arm64'

FAKE_ADB = '''#!/bin/sh
printf '%s\\n' "$*" >> "$FAKE_CALLS"
if [ "$1" = get-serialno ]; then
  printf '%s\\n' "${FAKE_SERIAL:-emulator-5554}"
  exit 0
fi
# Every call after serial discovery must be explicitly pinned. Refuse bare
# invocations so a regression cannot silently reach the default device.
if [ "$1" != -s ] || [ -z "$2" ]; then
  echo "adb invocation is not pinned to a serial: $*" >&2
  exit 64
fi
shift 2
case "$*" in
  *"KernelPageSize"*) printf '%s\\n' "${FAKE_PAGE:-4}" ;;
  *"getprop ro.product.cpu.abi") printf '%s\\n' "${FAKE_ABI:-arm64-v8a}" ;;
  *"getprop ro.product.cpu.abilist32") printf '%s\\n' "${FAKE_ABILIST32-armeabi-v7a,armeabi}" ;;
  *"uname -m") printf '%s\\n' "${FAKE_UNAME:-aarch64}" ;;
  *"pm path"*) printf '%s\\n' "${FAKE_PM_PATH:-package:/data/app/test==/base.apk}" ;;
  *"run-as com.yugahashimoto.andcode.play pwd"*) printf '%s\\n' "${FAKE_APPDIR:-/data/user/0/com.yugahashimoto.andcode.play}" ;;
  *"mktemp -d"*) printf '%s\\n' "${FAKE_RELATIVE:-cache/loader32-arm-proof.A1b2C3}" ;;
  *"run-as com.yugahashimoto.andcode.play ls"*) printf '%s\\n' "${FAKE_LIBDIRS:-arm64}" ;;
  *"run-as com.yugahashimoto.andcode.play test -f"*)
    for directory in ${FAKE_TEST_F_DIRS:-arm64}; do
      case "$*" in *"/lib/$directory/"*) exit 0 ;; esac
    done
    exit 1 ;;
  *"exec-out run-as com.yugahashimoto.andcode.play cat"*) cat "$FAKE_SHIPPED" ;;
  *--kill-on-exit*)
    case "$*" in
      *"PROOT_LOADER_32=${FAKE_CANDIDATE_LOADER}"*)
        printf '%s\\n' "${FAKE_CANDIDATE_OUTPUT:-andcode-loader32-arm-ok}"
        exit "${FAKE_CANDIDATE_RC:-0}" ;;
      *"PROOT_LOADER_32=${FAKE_ORIGINAL_LOADER}"*)
        printf '%s\\n' "${FAKE_ORIGINAL_OUTPUT:-andcode-loader32-arm-ok}"
        exit "${FAKE_ORIGINAL_RC:-0}" ;;
      *) echo "unexpected loader: $*" >&2; exit 99 ;;
    esac ;;
  *) : ;;
esac
'''


def arm_elf(entry=0x10000, alignment=16384, machine=40, kind=2, sentinel=b''):
    data = bytearray(256)
    data[:16] = b'\x7fELF\x01\x01\x01' + bytes(9)
    struct.pack_into('<HH', data, 16, kind, machine)
    struct.pack_into('<I', data, 24, entry)
    struct.pack_into('<I', data, 28, 52)
    struct.pack_into('<H', data, 40, 52)
    struct.pack_into('<HH', data, 42, 32, 1)
    struct.pack_into('<IIIIIIII', data, 52, 1, 0, entry, entry, len(data), len(data), 5, alignment)
    if sentinel:
        data[128:128 + len(sentinel)] = sentinel
    return bytes(data)


class LoaderArmResearchTest(unittest.TestCase):
    def run_probe(self, candidate=None, guest=None, shipped=None, native_dir=NATIVE_DIR,
                  app_dir=APP_DIR, relative=RELATIVE, **overrides):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            candidate_path = temporary / 'candidate'
            guest_path = temporary / 'guest'
            shipped_path = temporary / 'shipped'
            apk = temporary / 'app.apk'
            candidate_path.write_bytes(
                candidate if candidate is not None else arm_elf(entry=0x20000000, alignment=16384))
            guest_path.write_bytes(
                guest if guest is not None else arm_elf(entry=0x10000, alignment=16384,
                                                       sentinel=SENTINEL.encode() + b'\n'))
            shipped_path.write_bytes(
                shipped if shipped is not None else arm_elf(entry=0x20000000, alignment=4096))
            apk.write_bytes(b'apk')
            calls = temporary / 'calls'
            env = os.environ.copy()
            env.update(
                PATH=str(temporary) + os.pathsep + env['PATH'],
                RUNNER_TEMP=str(temporary),
                FAKE_CALLS=str(calls),
                FAKE_SHIPPED=str(shipped_path),
                FAKE_CANDIDATE_LOADER=f'{app_dir}/{relative}/loader32',
                FAKE_ORIGINAL_LOADER=f'{native_dir}/libopencode_android_proot_loader32.so',
                PLAY_LOADER32_ARM_CANDIDATE=str(candidate_path),
                PLAY_LOADER32_ARM_GUEST=str(guest_path),
                PLAY_LOADER32_ARM_APK=str(apk),
                FAKE_APPDIR=app_dir,
                FAKE_RELATIVE=relative,
                FAKE_PM_PATH=APK_PATH,
                FAKE_LIBDIRS='arm64',
                FAKE_TEST_F_DIRS='arm64',
            )
            env.update(overrides)
            result = subprocess.run(['bash', str(RUNNER)], cwd=ROOT, env=env,
                                    capture_output=True, text=True)
            diagnostics = {
                path.name: path.read_text(errors='replace')
                for path in temporary.glob('loader32-arm-*.txt')
            }
            return result, calls.read_text() if calls.exists() else '', diagnostics

    def assert_refused_before_install(self, **overrides):
        result, calls, _ = self.run_probe(**overrides)
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertNotIn(' install -r ', calls)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('logcat', calls)
        self.assertNotIn('rm -r', calls)

    def test_compares_both_loaders_with_lib_arm64_and_cleans_generated_directory(self):
        result, calls, diagnostics = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, result.stdout.count(SENTINEL))
        self.assertEqual(2, calls.count('--kill-on-exit'))
        self.assertIn(f'PROOT_LOADER_32={NATIVE_DIR}/libopencode_android_proot_loader32.so', calls)
        self.assertIn(f'PROOT_LOADER_32={APP_DIR}/{RELATIVE}/loader32', calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assertNotIn(f'rm -r {NATIVE_DIR}', calls)
        self.assertIn(f'exec-out run-as {PACKAGE} cat {NATIVE_DIR}/libopencode_android_proot_loader32.so', calls)
        self.assertIn('logcat -d', calls)
        self.assertIn('native_dir=' + NATIVE_DIR, diagnostics['loader32-arm-research.txt'])
        self.assertIn('loader32-arm-research-logcat.txt', diagnostics)
        self.assertEqual(SENTINEL, diagnostics['loader32-arm-original.txt'].strip())
        self.assertEqual(SENTINEL, diagnostics['loader32-arm-candidate.txt'].strip())

    def test_derives_lib_arm64_v8a_directory(self):
        native_dir = '/data/app/test==/lib/arm64-v8a'
        result, calls, _ = self.run_probe(
            native_dir=native_dir,
            FAKE_LIBDIRS='arm64-v8a',
            FAKE_TEST_F_DIRS='arm64-v8a',
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(f'PROOT_LOADER_32={native_dir}/libopencode_android_proot_loader32.so', calls)

    def test_accepts_android_randomized_apk_path_characters(self):
        apk_path = '/data/app/~~AbC_12==/com.yugahashimoto.andcode.play-XyZ_9==/base.apk'
        native_dir = '/data/app/~~AbC_12==/com.yugahashimoto.andcode.play-XyZ_9==/lib/arm64'
        lib_root = '/data/app/~~AbC_12==/com.yugahashimoto.andcode.play-XyZ_9==/lib'
        result, calls, diagnostics = self.run_probe(
            native_dir=native_dir,
            FAKE_PM_PATH=f'package:{apk_path}',
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(f'native_dir={native_dir}', diagnostics['loader32-arm-research.txt'])
        self.assertIn(f'run-as {PACKAGE} ls {lib_root}', calls)

    def test_pins_every_post_selection_adb_call_to_validated_serial(self):
        result, calls, _ = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        invocations = calls.splitlines()
        self.assertEqual('get-serialno', invocations[0])
        post_selection = invocations[1:]
        self.assertTrue(post_selection, calls)
        for invocation in post_selection:
            self.assertTrue(invocation.startswith('-s emulator-5554 '), invocation)
        # Cleanup is part of the contract: both logcat capture and temp removal
        # must target the originally validated emulator.
        self.assertTrue(any(' logcat -d' in line for line in post_selection), calls)
        self.assertTrue(
            any(f' rm -r {APP_DIR}/{RELATIVE}' in line for line in post_selection), calls)

    def test_refuses_physical_device(self):
        self.assert_refused_before_install(FAKE_SERIAL='physical-device')

    def test_physical_device_refusal_does_not_capture_logcat_or_mutate_device(self):
        result, calls, diagnostics = self.run_probe(FAKE_SERIAL='physical-device')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('A disposable Android emulator is required', result.stderr)
        self.assertEqual('get-serialno', calls.strip())
        self.assertNotIn('loader32-arm-research-logcat.txt', diagnostics)

    def test_refuses_wrong_page_size(self):
        self.assert_refused_before_install(FAKE_PAGE='16')

    def test_refuses_non_arm64_or_missing_aarch32(self):
        for name, overrides in (
            ('x86_64 abi', {'FAKE_ABI': 'x86_64'}),
            ('x86_64 kernel', {'FAKE_UNAME': 'x86_64'}),
            ('empty abilist32', {'FAKE_ABILIST32': ''}),
            ('no armeabi-v7a', {'FAKE_ABILIST32': 'arm64-v8a'}),
        ):
            with self.subTest(name):
                self.assert_refused_before_install(**overrides)

    def test_refuses_misaligned_or_wrong_architecture_inputs(self):
        cases = (
            ('candidate 4 KB', {'candidate': arm_elf(entry=0x20000000, alignment=4096)}),
            ('candidate x86', {'candidate': arm_elf(entry=0x20000000, machine=3)}),
            ('guest 4 KB', {'guest': arm_elf(entry=0x10000, alignment=4096,
                                             sentinel=SENTINEL.encode() + b'\n')}),
            ('guest x86', {'guest': arm_elf(entry=0x10000, machine=3,
                                            sentinel=SENTINEL.encode() + b'\n')}),
            ('guest without sentinel', {'guest': arm_elf(entry=0x10000)}),
        )
        for name, inputs in cases:
            with self.subTest(name):
                self.assert_refused_before_install(**inputs)

    def test_refuses_non_arm32_shipped_loader_before_execution(self):
        result, calls, _ = self.run_probe(
            shipped=arm_elf(entry=0x20000000, machine=3))
        self.assertNotEqual(0, result.returncode)
        self.assertIn('shipped loader', result.stderr)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)

    def test_reports_each_loader_failure_and_still_cleans_up(self):
        for name, overrides in (
            ('partial sentinel', {'FAKE_ORIGINAL_OUTPUT': 'prefix-' + SENTINEL}),
            ('guest failure', {'FAKE_CANDIDATE_RC': '1', 'FAKE_CANDIDATE_OUTPUT': 'guest failed'}),
        ):
            with self.subTest(name):
                result, calls, diagnostics = self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(2, calls.count('--kill-on-exit'))
                self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
                self.assertIn('ARM32 PRoot loader comparison failed', result.stderr)
                self.assertIn('loader32-arm-original.txt', diagnostics)
                self.assertIn('loader32-arm-candidate.txt', diagnostics)

    def test_refuses_ambiguous_native_library_directories(self):
        result, calls, _ = self.run_probe(
            FAKE_LIBDIRS='arm64\nx86_64', FAKE_TEST_F_DIRS='arm64 x86_64')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Multiple native library directories', result.stderr)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)

    def test_refuses_unexpected_temporary_directory_without_cleanup_mutation(self):
        result, calls, _ = self.run_probe(FAKE_RELATIVE='cache/unexpected')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unexpected temporary directory', result.stderr)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('rm -r', calls)

    def test_refuses_unexpected_apk_path_and_library_names(self):
        for name, overrides in (
            ('apk path', {'FAKE_PM_PATH': 'package:/data/local/tmp/base.apk'}),
            ('library name', {'FAKE_LIBDIRS': '../arm64'}),
        ):
            with self.subTest(name):
                result, calls, _ = self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn('--kill-on-exit', calls)

    def test_refuses_unsafe_apk_paths_before_shell_use(self):
        unsafe_paths = (
            '/data/app/../../base.apk',
            '/data/app/x/../base.apk',
            '/data/app/x/./base.apk',
            '/data/app/x/base.apk/../base.apk',
            '/data/app/x;id/base.apk',
            '/data/app/x&&id/base.apk',
            '/data/app/x||id/base.apk',
            '/data/app/x|id/base.apk',
            '/data/app/x>y/base.apk',
            '/data/app/x<y/base.apk',
            '/data/app/x$(id)/base.apk',
            '/data/app/x`id`/base.apk',
            '/data/app/x y/base.apk',
            '/data/app/x\ty/base.apk',
            '/data/app/x\\y/base.apk',
            '/data/app/x*y/base.apk',
            '/data/app/x?y/base.apk',
            '/data/app/x[y]/base.apk',
            '/data/app//base.apk',
            '/data/user/0/com.yugahashimoto.andcode.play/base.apk',
        )
        for apk_path in unsafe_paths:
            with self.subTest(apk_path=apk_path):
                result, calls, _ = self.run_probe(FAKE_PM_PATH=f'package:{apk_path}')
                self.assertNotEqual(0, result.returncode)
                self.assertIn('Unexpected installed APK path', result.stderr)
                self.assertNotIn(apk_path, calls)
                self.assertNotIn(f'run-as {PACKAGE} ls', calls)
                self.assertNotIn(' test -f ', calls)
                self.assertNotIn('--kill-on-exit', calls)


if __name__ == '__main__':
    unittest.main()
