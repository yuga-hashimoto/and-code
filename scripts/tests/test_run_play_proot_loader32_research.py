import os
from pathlib import Path
import secrets
import string
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/run_play_proot_loader32_research.sh'
PACKAGE = 'com.yugahashimoto.andcode.play'
SENTINEL = 'andcode-loader32-ok'
APP_DIR = f'/data/user/0/{PACKAGE}'
RELATIVE = 'cache/loader32-proof.A1b2C3'
APK_PATH = 'package:/data/app/test==/base.apk'
NATIVE_DIR = '/data/app/test==/lib/x86_64'

FAKE_ADB = r'''#!/bin/sh
printf '%s\n' "$*" >> "$FAKE_CALLS"
if [ "$1" = get-serialno ]; then
  printf '%s\n' "${FAKE_SERIAL:-emulator-5554}"
  exit 0
fi
# Every call after serial discovery must be explicitly pinned to the original
# serial. Record bare invocations as fallbacks instead of silently succeeding.
if [ "$1" != -s ] || [ -z "${2:-}" ]; then
  printf '%s\n' "$*" >> "$FAKE_FALLBACK"
  case "$*" in
    "install -r "*|*"run-as"*|*"rm -r"*) printf '%s\n' "$*" >> "$FAKE_DEFAULT_MUTATIONS" ;;
  esac
  exit 64
fi
if [ "$2" != "$FAKE_SERIAL" ]; then
  printf '%s\n' "$*" >> "$FAKE_WRONG_SERIAL"
  exit 65
fi
shift 2
if [ -f "$FAKE_DISAPPEARED_FILE" ] || [ "${FAKE_DISAPPEARED:-0}" = 1 ]; then
  echo 'error: device offline' >&2
  exit 1
fi
case "$*" in
  *KernelPageSize*) printf '%s\n' "${FAKE_PAGE-4}" ;;
  *"getprop ro.product.cpu.abilist32"*) printf '%s\n' "${FAKE_ABI-x86}" ;;
  "install -r "*)
    printf 'Success\n'
    if [ "${FAKE_DISAPPEAR_AFTER:-}" = install ]; then : > "$FAKE_DISAPPEARED_FILE"; fi ;;
  *"run-as com.yugahashimoto.andcode.play pwd"*)
    printf '%s\n' "${FAKE_APPDIR:-/data/user/0/com.yugahashimoto.andcode.play}" ;;
  *"mktemp -d"*)
    printf '%s\n' "${FAKE_RELATIVE:-cache/loader32-proof.A1b2C3}"
    if [ "${FAKE_DISAPPEAR_AFTER:-}" = mktemp ]; then : > "$FAKE_DISAPPEARED_FILE"; fi ;;
  *"pm path"*) printf '%s\n' "$FAKE_PM_PATH" ;;
  *--kill-on-exit*)
    case "$*" in
      *"PROOT_LOADER_32=${FAKE_CANDIDATE_LOADER}"*)
        printf '%s\n' "${FAKE_CANDIDATE_OUTPUT:-andcode-loader32-ok}" ;;
      *"PROOT_LOADER_32=${FAKE_ORIGINAL_LOADER}"*)
        printf '%s\n' "${FAKE_ORIGINAL_OUTPUT:-andcode-loader32-ok}" ;;
      *) echo "unexpected loader: $*" >&2; exit 99 ;;
    esac ;;
  *"logcat -d"*) printf '%s\n' 'fake-logcat' ;;
  *) : ;;
esac
'''


def read(path):
    return path.read_text(errors='replace') if path.exists() else ''


def derived_native_dir(apk_path):
    path = apk_path[len('package:'):] if apk_path.startswith('package:') else apk_path
    if path.endswith('/base.apk'):
        path = path[:-len('/base.apk')]
    return path + '/lib/x86_64'


class LoaderResearchSafetyTest(unittest.TestCase):
    def run_probe(self, serial='emulator-5554', page='4', abi='x86',
                  disappear_after=None, disappeared=False,
                  relative=RELATIVE, appdir=APP_DIR, apk_path=APK_PATH,
                  native_dir=None):
        if native_dir is None:
            native_dir = derived_native_dir(apk_path)
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            candidate = temporary / 'candidate'
            guest = temporary / 'guest'
            candidate.write_bytes(b'candidate')
            guest.write_bytes(b'guest')
            calls = temporary / 'calls'
            fallback = temporary / 'fallback'
            wrong_serial = temporary / 'wrong-serial'
            default_mutations = temporary / 'default-mutations'
            disappeared_file = temporary / 'disappeared'
            env = os.environ.copy()
            env.update(
                PATH=str(temporary) + os.pathsep + env['PATH'],
                RUNNER_TEMP=str(temporary),
                FAKE_SERIAL=serial,
                FAKE_PAGE=page,
                FAKE_ABI=abi,
                FAKE_CALLS=str(calls),
                FAKE_FALLBACK=str(fallback),
                FAKE_WRONG_SERIAL=str(wrong_serial),
                FAKE_DEFAULT_MUTATIONS=str(default_mutations),
                FAKE_DISAPPEARED_FILE=str(disappeared_file),
                FAKE_PM_PATH=apk_path,
                FAKE_APPDIR=appdir,
                FAKE_RELATIVE=relative,
                FAKE_CANDIDATE_LOADER=f'{appdir}/{relative}/loader32',
                FAKE_ORIGINAL_LOADER=f'{native_dir}/libopencode_android_proot_loader32.so',
                PLAY_LOADER32_CANDIDATE=str(candidate),
                PLAY_LOADER32_GUEST=str(guest),
            )
            if disappear_after is not None:
                env['FAKE_DISAPPEAR_AFTER'] = disappear_after
            if disappeared:
                env['FAKE_DISAPPEARED'] = '1'
            result = subprocess.run(['bash', str(SCRIPT)], cwd=ROOT, env=env,
                                    capture_output=True, text=True)
            diagnostics = {
                path.name: path.read_text(errors='replace')
                for path in temporary.glob('loader32-*.txt')
            }
            return (result, read(calls), read(fallback), read(wrong_serial),
                    read(default_mutations), diagnostics)

    def assert_pinned(self, calls, serial='emulator-5554'):
        invocations = calls.splitlines()
        self.assertTrue(invocations, calls)
        self.assertEqual('get-serialno', invocations[0])
        self.assertEqual(1, invocations.count('get-serialno'))
        for invocation in invocations[1:]:
            self.assertTrue(invocation.startswith(f'-s {serial} '), invocation)

    def assert_no_fallback(self, fallback, wrong_serial, default_mutations):
        self.assertEqual('', fallback)
        self.assertEqual('', wrong_serial)
        self.assertEqual('', default_mutations)

    def assert_untrusted_apk_path_rejected(self, apk_path):
        pm_output = f'package:{apk_path}'
        native_dir = derived_native_dir(pm_output)
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            apk_path=pm_output, native_dir=native_dir)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unexpected installed APK path', result.stderr)
        invocations = calls.splitlines()
        pm_invocations = [line for line in invocations if ' shell pm path ' in line]
        self.assertEqual(1, len(pm_invocations), calls)
        later = invocations[invocations.index(pm_invocations[0]) + 1:]
        # The rejected value must not reach any later adb shell invocation. Only
        # the pinned diagnostic capture and the generated-directory cleanup may run.
        for invocation in later:
            self.assertNotIn(apk_path, invocation)
            self.assertNotIn(native_dir, invocation)
            self.assertTrue(
                ' logcat -d' in invocation or
                invocation.endswith(
                    f' shell run-as {PACKAGE} rm -r {APP_DIR}/{RELATIVE}'),
                invocation)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('LD_LIBRARY_PATH=', calls)
        self.assertNotIn('PROOT_LOADER=', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_compares_both_loaders_and_cleans_only_the_generated_directory(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(SENTINEL, result.stdout)
        self.assertEqual(2, calls.count('--kill-on-exit'))
        self.assertIn(
            f'PROOT_LOADER_32={NATIVE_DIR}/libopencode_android_proot_loader32.so', calls)
        self.assertIn(
            f'PROOT_LOADER_32={APP_DIR}/{RELATIVE}/loader32', calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assertNotIn(f'rm -r {NATIVE_DIR}', calls)
        self.assertIn('logcat -d', calls)
        self.assertEqual('fake-logcat\n', diagnostics['loader32-research-logcat.txt'])
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_pins_every_post_discovery_adb_call_to_the_original_serial(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_pinned(calls)
        invocations = calls.splitlines()
        self.assertTrue(any(' install -r ' in line for line in invocations), calls)
        self.assertTrue(any(' logcat -d' in line for line in invocations), calls)
        self.assertTrue(
            any(f' rm -r {APP_DIR}/{RELATIVE}' in line for line in invocations), calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_emulator_disappearing_after_discovery_never_installs_or_falls_back(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe(
            disappeared=True)
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(calls)
        self.assertNotIn('install -r', calls)
        self.assertNotIn('logcat', calls)
        self.assertNotIn('rm -r', calls)
        self.assertNotIn('loader32-research-logcat.txt', diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_emulator_disappearing_during_run_keeps_install_and_cleanup_pinned(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            disappear_after='mktemp')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(calls)
        self.assertIn(' install -r ', calls)
        self.assertIn(' logcat -d', calls)
        self.assertIn(f' rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_physical_device_with_only_discovery(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe(
            serial='physical-device')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('A disposable Android emulator is required', result.stderr)
        self.assertEqual('get-serialno', calls.strip())
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_wrong_page_size_or_missing_32_bit_abi(self):
        for page, abi in (('16', 'x86'), ('4', ''), ('4', 'arm64-v8a')):
            with self.subTest(page=page, abi=abi):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(page=page, abi=abi)
                self.assertNotEqual(0, result.returncode)
                self.assert_pinned(calls)
                self.assertNotIn('install -r', calls)
                self.assertNotIn('logcat', calls)
                self.assertNotIn('rm -r', calls)
                self.assertNotIn('loader32-research-logcat.txt', diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_accepts_valid_randomized_android_apk_path(self):
        alphabet = string.ascii_letters + string.digits + '_~=-'
        app_component = '~~_' + ''.join(
            secrets.choice(alphabet) for _ in range(12)) + '=='
        package_component = f'{PACKAGE}-' + ''.join(
            secrets.choice(alphabet) for _ in range(12)) + '=='
        apk_path = f'package:/data/app/{app_component}/{package_component}/base.apk'
        native_dir = derived_native_dir(apk_path)
        for character in '~=_-':
            self.assertIn(character, apk_path)

        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            apk_path=apk_path, native_dir=native_dir)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_pinned(calls)
        self.assertEqual(2, calls.count('--kill-on-exit'))
        self.assertIn(f'LD_LIBRARY_PATH={native_dir}', calls)
        self.assertIn(
            f'PROOT_LOADER={native_dir}/libopencode_android_proot_loader.so', calls)
        self.assertIn(
            f'PROOT_LOADER_32={native_dir}/libopencode_android_proot_loader32.so', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_apk_path_traversal_and_whitespace_before_shell_use(self):
        unsafe_paths = (
            '/data/app/../../base.apk',
            '/data/app/x/../base.apk',
            '/data/app/x/./base.apk',
            '/data/app/x/base.apk/../base.apk',
            '/data/app//base.apk',
            '/data/app/x y/base.apk',
            '/data/app/x\ty/base.apk',
            '/data/app/x\n y/base.apk',
            '/data/user/0/com.yugahashimoto.andcode.play/base.apk',
            '/data/local/tmp/base.apk',
        )
        for apk_path in unsafe_paths:
            with self.subTest(apk_path=apk_path):
                self.assert_untrusted_apk_path_rejected(apk_path)

    def test_refuses_apk_path_shell_metacharacters_before_shell_use(self):
        unsafe_paths = (
            '/data/app/x;id/base.apk',
            '/data/app/x&&id/base.apk',
            '/data/app/x||id/base.apk',
            '/data/app/x|id/base.apk',
            '/data/app/x>y/base.apk',
            '/data/app/x<y/base.apk',
            '/data/app/x$(id)/base.apk',
            '/data/app/x`id`/base.apk',
            '/data/app/x\\y/base.apk',
            '/data/app/x*y/base.apk',
            '/data/app/x?y/base.apk',
            '/data/app/x[y]/base.apk',
            '/data/app/x\'y/base.apk',
            '/data/app/x"y/base.apk',
            '/data/app/x:y/base.apk',
        )
        for apk_path in unsafe_paths:
            with self.subTest(apk_path=apk_path):
                self.assert_untrusted_apk_path_rejected(apk_path)


if __name__ == '__main__':
    unittest.main()
