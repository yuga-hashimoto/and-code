import os
from pathlib import Path
import secrets
import string
import struct
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / 'scripts/run_play_proot_loader32_16k_research.sh'
CHECKER = ROOT / 'scripts/check_play_loader32_x86.py'
TIMEOUT_HELPER = ROOT / 'scripts/run_with_timeout.py'
PACKAGE = 'com.yugahashimoto.andcode.play'
SENTINEL = 'andcode-loader32-ok'
APP_DIR = f'/data/user/0/{PACKAGE}'
RELATIVE = 'cache/loader32-16k-proof.A1b2C3'
APK_PATH = 'package:/data/app/test==/base.apk'
NATIVE_DIR = '/data/app/test==/lib/x86_64'

FAKE_ADB = r'''#!/bin/sh
printf '%s\n' "$*" >> "$FAKE_CALLS"
if [ -n "${FAKE_SLEEP_MATCH:-}" ]; then
  case "$*" in
    *"$FAKE_SLEEP_MATCH"*) sleep "${FAKE_SLEEP_SECONDS:-30}" ;;
  esac
fi
if [ "$1" = get-serialno ]; then
  printf '%s\n' "${FAKE_SERIAL:-emulator-5554}"
  exit 0
fi
# Every call after serial discovery must be explicitly pinned to the original
# serial. Record bare invocations as fallbacks instead of silently succeeding;
# a would-be mutation is attributed to the connected physical device.
if [ "$1" != -s ] || [ -z "${2:-}" ]; then
  printf '%s\n' "$*" >> "$FAKE_FALLBACK"
  case "$*" in
    "install "*|*"run-as"*|*"rm -r"*|*"uninstall"*)
      printf '%s %s\n' "${FAKE_CONNECTED_SERIAL:-physical-device}" "$*" \
        >> "$FAKE_DEFAULT_MUTATIONS" ;;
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
  *KernelPageSize*)
    if [ -n "${FAKE_SMAPS_LINE+x}" ]; then
      printf '%s\n' "$FAKE_SMAPS_LINE"
    else
      printf '%s kB\n' "${FAKE_PAGE-16}"
    fi ;;
  *"getprop ro.kernel.qemu"*) printf '%s\n' "${FAKE_QEMU-1}" ;;
  *"getprop ro.product.cpu.abilist32"*) printf '%s\n' "${FAKE_ABILIST32-x86}" ;;
  *"getprop ro.product.cpu.abilist"*) printf '%s\n' "${FAKE_ABILIST-x86_64,x86}" ;;
  *"getprop ro.product.cpu.abi"*) printf '%s\n' "${FAKE_ABI:-x86_64}" ;;
  *"uname -m"*) printf '%s\n' "${FAKE_UNAME:-x86_64}" ;;
  "install "*)
    case "$*" in
      *" -r "*) printf 'unexpected install -r: %s\n' "$*" >&2; exit 66 ;;
    esac
    : > "$FAKE_INSTALLED_FILE"
    printf 'Success\n'
    if [ "${FAKE_DISAPPEAR_AFTER:-}" = install ]; then : > "$FAKE_DISAPPEARED_FILE"; fi ;;
  *"uninstall"*)
    printf 'unexpected uninstall: %s\n' "$*" >&2
    exit 67 ;;
  *"shell pm list packages "*)
    if [ "${FAKE_PM_QUERY_FAIL:-0}" = 1 ]; then
      echo 'error: device offline' >&2
      exit 1
    fi
    if [ "${FAKE_PREINSTALLED:-0}" = 1 ] || [ -f "$FAKE_INSTALLED_FILE" ]; then
      printf 'package:com.yugahashimoto.andcode.play\n'
    else
      printf 'package:com.yugahashimoto.andcode.play.unrelated\n'
    fi ;;
  *"shell pm path com.yugahashimoto.andcode.play"*)
    if [ "${FAKE_PREINSTALLED:-0}" = 1 ] || [ -f "$FAKE_INSTALLED_FILE" ]; then
      printf '%s\n' "$FAKE_PM_PATH"
    else
      exit 1
    fi ;;
  *"run-as com.yugahashimoto.andcode.play pwd"*)
    printf '%s\n' "${FAKE_APPDIR:-/data/user/0/com.yugahashimoto.andcode.play}" ;;
  *"mktemp -d"*)
    printf '%s\n' "${FAKE_RELATIVE:-cache/loader32-16k-proof.A1b2C3}"
    if [ "${FAKE_DISAPPEAR_AFTER:-}" = mktemp ]; then : > "$FAKE_DISAPPEARED_FILE"; fi ;;
  *"shell run-as com.yugahashimoto.andcode.play cp "*)
    case "$*" in
      *" cp $FAKE_GUEST_PATH $FAKE_PREREQ_PATH")
        printf '%s\n' "$*" >> "$FAKE_STAGING"
        : > "$FAKE_STAGED" ;;
      *) printf 'unexpected copy: %s\n' "$*" >&2; exit 97 ;;
    esac ;;
  *"shell run-as com.yugahashimoto.andcode.play test -f "*)
    case "$*" in
      *" $FAKE_PREREQ_PATH") [ -f "$FAKE_STAGED" ] ;;
      *) exit 0 ;;
    esac ;;
  *"exec-out run-as com.yugahashimoto.andcode.play cat "*) cat "$FAKE_SHIPPED" ;;
  *"shell run-as com.yugahashimoto.andcode.play $FAKE_GUEST_PATH"*)
    if [ "${FAKE_SLEEP_DIRECT_GUEST:-0}" = 1 ]; then sleep "${FAKE_SLEEP_SECONDS:-30}"; fi
    printf '%s\n' "${FAKE_PREREQ_OUTPUT:-andcode-loader32-ok}"
    exit "${FAKE_PREREQ_RC:-0}" ;;
  *--kill-on-exit*)
    if [ ! -f "$FAKE_STAGED" ]; then
      printf '%s\n' 'loader invoked before root/probe32 staging' >&2
      exit 98
    fi
    if [ "${FAKE_SLEEP_LOADER:-0}" = 1 ]; then sleep "${FAKE_SLEEP_SECONDS:-30}"; fi
    case "$*" in
      *"PROOT_LOADER_32=${FAKE_CANDIDATE_LOADER}"*)
        printf '%s\n' "${FAKE_CANDIDATE_OUTPUT:-andcode-loader32-ok}"
        exit "${FAKE_CANDIDATE_RC:-0}" ;;
      *"PROOT_LOADER_32=${FAKE_ORIGINAL_LOADER}"*)
        printf '%s\n' "${FAKE_ORIGINAL_OUTPUT:-andcode-loader32-ok}"
        exit "${FAKE_ORIGINAL_RC:-0}" ;;
      *) echo "unexpected loader: $*" >&2; exit 99 ;;
    esac ;;
  *"logcat -d"*)
    if [ "${FAKE_SLEEP_CLEANUP_LOG:-0}" = 1 ]; then sleep "${FAKE_SLEEP_SECONDS:-30}"; fi
    printf '%s\n' 'fake-logcat' ;;
  *"shell run-as com.yugahashimoto.andcode.play rm -r "*)
    if [ "${FAKE_SLEEP_CLEANUP_RM:-0}" = 1 ]; then sleep "${FAKE_SLEEP_SECONDS:-30}"; fi ;;
  *) : ;;
esac
'''


def x86_elf(entry=0x10000, alignment=16384, machine=3, kind=2, sentinel=b''):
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


def read(path):
    return path.read_text(errors='replace') if path.exists() else ''


def derived_native_dir(apk_path):
    path = apk_path[len('package:'):] if apk_path.startswith('package:') else apk_path
    if path.endswith('/base.apk'):
        path = path[:-len('/base.apk')]
    return path + '/lib/x86_64'


class Loader16kResearchSafetyTest(unittest.TestCase):
    def run_probe(self, serial='emulator-5554', page='16', abi='x86_64',
                  abilist='x86_64,x86', abilist32='x86', uname_m='x86_64',
                  disappear_after=None, disappeared=False,
                  relative=RELATIVE, appdir=APP_DIR, apk_path=APK_PATH,
                  native_dir=None, candidate=None, guest=None, shipped=None,
                  **overrides):
        if native_dir is None:
            native_dir = derived_native_dir(apk_path)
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
                candidate if candidate is not None
                else x86_elf(entry=0xa0000000, alignment=16384))
            guest_path.write_bytes(
                guest if guest is not None
                else x86_elf(entry=0x10000, alignment=16384,
                             sentinel=SENTINEL.encode() + b'\n'))
            shipped_path.write_bytes(
                shipped if shipped is not None
                else x86_elf(entry=0xa0000000, alignment=4096))
            apk.write_bytes(b'apk')
            calls = temporary / 'calls'
            fallback = temporary / 'fallback'
            wrong_serial = temporary / 'wrong-serial'
            default_mutations = temporary / 'default-mutations'
            disappeared_file = temporary / 'disappeared'
            installed_file = temporary / 'installed'
            staging = temporary / 'staging'
            staged = temporary / 'staged'
            env = os.environ.copy()
            env.update(
                PATH=str(temporary) + os.pathsep + env['PATH'],
                RUNNER_TEMP=str(temporary),
                FAKE_SERIAL=serial,
                FAKE_PAGE=page,
                FAKE_ABI=abi,
                FAKE_ABILIST=abilist,
                FAKE_ABILIST32=abilist32,
                FAKE_UNAME=uname_m,
                FAKE_CALLS=str(calls),
                FAKE_FALLBACK=str(fallback),
                FAKE_WRONG_SERIAL=str(wrong_serial),
                FAKE_DEFAULT_MUTATIONS=str(default_mutations),
                FAKE_DISAPPEARED_FILE=str(disappeared_file),
                FAKE_INSTALLED_FILE=str(installed_file),
                FAKE_PM_PATH=apk_path,
                FAKE_APPDIR=appdir,
                FAKE_RELATIVE=relative,
                FAKE_SHIPPED=str(shipped_path),
                FAKE_GUEST_PATH=f'{appdir}/{relative}/guest32',
                FAKE_PREREQ_PATH=f'{appdir}/{relative}/root/probe32',
                FAKE_STAGING=str(staging),
                FAKE_STAGED=str(staged),
                FAKE_CANDIDATE_LOADER=f'{appdir}/{relative}/loader32',
                FAKE_ORIGINAL_LOADER=f'{native_dir}/libopencode_android_proot_loader32.so',
                PLAY_LOADER32_16K_CANDIDATE=str(candidate_path),
                PLAY_LOADER32_16K_GUEST=str(guest_path),
                PLAY_LOADER32_16K_APK=str(apk),
            )
            if disappear_after is not None:
                env['FAKE_DISAPPEAR_AFTER'] = disappear_after
            if disappeared:
                env['FAKE_DISAPPEARED'] = '1'
            env.update(overrides)
            result = subprocess.run(['bash', str(RUNNER)], cwd=ROOT, env=env,
                                    capture_output=True, text=True)
            diagnostics = {
                path.name: path.read_text(errors='replace')
                for path in temporary.glob('loader32-16k-*.txt')
            }
            if staging.exists():
                diagnostics['staging'] = read(staging)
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

    def assert_refused_before_install(self, **overrides):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
            self.run_probe(**overrides)
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertNotIn(' install ', calls)
        self.assertNotIn('uninstall', calls)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('logcat', calls)
        self.assertNotIn('rm -r', calls)
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_compares_both_loaders_and_cleans_only_the_generated_directory(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, result.stdout.count(SENTINEL), result.stdout)
        self.assertEqual(2, calls.count('--kill-on-exit'))
        self.assertIn(
            f'PROOT_LOADER_32={NATIVE_DIR}/libopencode_android_proot_loader32.so', calls)
        self.assertIn(
            f'PROOT_LOADER_32={APP_DIR}/{RELATIVE}/loader32', calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assertNotIn(f'rm -r {NATIVE_DIR}', calls)
        self.assertIn(
            f'exec-out run-as {PACKAGE} cat '
            f'{NATIVE_DIR}/libopencode_android_proot_loader32.so', calls)
        self.assertIn('logcat -d', calls)
        self.assertIn(f'serial=emulator-5554', diagnostics['loader32-16k-research.txt'])
        self.assertIn('kernel_page_size=16384', diagnostics['loader32-16k-research.txt'])
        self.assertIn('abilist32=x86', diagnostics['loader32-16k-research.txt'])
        self.assertEqual(SENTINEL, diagnostics['loader32-16k-prereq.txt'].strip())
        self.assertEqual(SENTINEL, diagnostics['loader32-16k-shipped.txt'].strip())
        self.assertEqual(SENTINEL, diagnostics['loader32-16k-candidate.txt'].strip())
        self.assertEqual('fake-logcat\n', diagnostics['loader32-16k-research-logcat.txt'])
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_stages_verified_guest_under_root_before_either_loader(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        invocations = calls.splitlines()
        guest = f'{APP_DIR}/{RELATIVE}/guest32'
        staged = f'{APP_DIR}/{RELATIVE}/root/probe32'
        copy_command = f'shell run-as {PACKAGE} cp {guest} {staged}'
        self.assertEqual(copy_command, diagnostics.get('staging', '').strip())
        copies = [index for index, line in enumerate(invocations)
                  if f' {copy_command}' in line]
        self.assertEqual(1, len(copies), calls)
        chmods = [index for index, line in enumerate(invocations)
                  if f' shell run-as {PACKAGE} chmod 700 ' in line]
        self.assertEqual(1, len(chmods), calls)
        self.assertIn(guest, invocations[chmods[0]])
        self.assertIn(staged, invocations[chmods[0]])
        self.assertNotIn(f' cat > "{staged}"', calls)
        loaders = [index for index, line in enumerate(invocations)
                   if '--kill-on-exit' in line]
        self.assertEqual(2, len(loaders), calls)
        self.assertLess(copies[0], loaders[0])
        self.assertLess(chmods[0], loaders[0])
        for index in loaders:
            self.assertIn(f' -r {APP_DIR}/{RELATIVE}/root ', invocations[index])
            self.assertTrue(invocations[index].endswith(' / /probe32'), invocations[index])
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_pins_every_post_discovery_adb_call_to_the_original_serial(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_pinned(calls)
        invocations = calls.splitlines()
        self.assertTrue(any(' install ' in line for line in invocations), calls)
        self.assertTrue(any(' logcat -d' in line for line in invocations), calls)
        self.assertTrue(
            any(f' rm -r {APP_DIR}/{RELATIVE}' in line for line in invocations), calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_physical_device_with_only_discovery(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe(
            serial='physical-device')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('A disposable Android emulator is required', result.stderr)
        self.assertEqual('get-serialno', calls.strip())
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_requires_strict_emulator_nnnn_serial_before_any_mutation(self):
        for serial in (
            'physical-device',
            'emulator',
            'emulator-',
            'emulator-555',
            'emulator-55555',
            'emulator-5554x',
            'xemulator-5554',
            'EMULATOR-5554',
            ' emulator-5554',
            'emulator-5554\nphysical-device',
        ):
            with self.subTest(serial=serial):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(serial=serial)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('serial must match emulator-NNNN', result.stderr)
                self.assertEqual('get-serialno', calls.strip())
                self.assertEqual({}, diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_serial_discovery_timeout_fails_nonzero_without_contacting_a_device(self):
        started = time.monotonic()
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
            self.run_probe(
                FAKE_SLEEP_MATCH='get-serialno', FAKE_SLEEP_SECONDS='30',
                PLAY_LOADER32_16K_ADB_TIMEOUT_SECONDS='1')
        self.assertLess(time.monotonic() - started, 8)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to discover an Android emulator serial', result.stderr)
        self.assertEqual('get-serialno', calls.strip())
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_requires_pinned_ro_kernel_qemu_emulator_identity(self):
        for name, overrides in (
            ('identity 0', {'FAKE_QEMU': '0'}),
            ('empty identity', {'FAKE_QEMU': ''}),
        ):
            with self.subTest(name):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('is not an Android emulator', result.stderr)
                self.assertIn('ro.kernel.qemu=', result.stderr)
                self.assert_pinned(calls)
                self.assertIn(
                    '-s emulator-5554 shell getprop ro.kernel.qemu', calls)
                self.assertNotIn(' install ', calls)
                self.assertNotIn('--kill-on-exit', calls)
                self.assertNotIn('logcat', calls)
                self.assertNotIn('rm -r', calls)
                self.assertEqual({}, diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_preexisting_package_without_reinstall_or_uninstall(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
            self.run_probe(FAKE_PREINSTALLED='1')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('already installed', result.stderr)
        self.assertIn('existing app data is preserved', result.stderr)
        self.assert_pinned(calls)
        self.assertIn(f'-s emulator-5554 shell pm list packages {PACKAGE}', calls)
        self.assertNotIn(' install ', calls)
        self.assertNotIn('uninstall', calls)
        self.assertNotIn('rm -r', calls)
        self.assertNotIn('logcat', calls)
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_installs_fresh_without_replace_and_never_uninstalls(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        installs = [line for line in calls.splitlines() if ' install ' in line]
        self.assertEqual(1, len(installs), calls)
        self.assertNotIn(' -r ', installs[0])
        self.assertTrue(installs[0].endswith('/app.apk'), installs[0])
        self.assertNotIn('uninstall', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_connected_physical_device_is_never_used_after_emulator_disconnect(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            disappear_after='mktemp', FAKE_CONNECTED_SERIAL='physical-device')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(calls)
        self.assertIn(' install ', calls)
        self.assertIn(' logcat -d', calls)
        self.assertIn(f' rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assert_not_loader_attempts(calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_direct_guest_execution_timeout_fails_nonzero_and_still_cleans_up(self):
        started = time.monotonic()
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
            self.run_probe(
                FAKE_SLEEP_DIRECT_GUEST='1', FAKE_SLEEP_SECONDS='30',
                PLAY_LOADER32_16K_EXEC_TIMEOUT_SECONDS='1')
        self.assertLess(time.monotonic() - started, 8)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('32-bit x86 execution prerequisite failed', result.stderr)
        self.assertIn('status 124', result.stderr)
        self.assert_not_loader_attempts(calls)
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assertIn('logcat -d', calls)
        self.assertIn('loader32-16k-prereq.txt', diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_proot_execution_timeout_fails_nonzero_and_still_cleans_up(self):
        started = time.monotonic()
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
            self.run_probe(
                FAKE_SLEEP_LOADER='1', FAKE_SLEEP_SECONDS='30',
                PLAY_LOADER32_16K_EXEC_TIMEOUT_SECONDS='1')
        self.assertLess(time.monotonic() - started, 10)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('loader/guest run failed with status 124', result.stderr)
        self.assertIn('loader comparison failed', result.stderr)
        self.assertEqual(2, calls.count('--kill-on-exit'))
        self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assertIn('logcat -d', calls)
        self.assertIn('loader32-16k-shipped.txt', diagnostics)
        self.assertIn('loader32-16k-candidate.txt', diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_cleanup_adb_timeouts_are_bounded_and_keep_the_pinned_serial(self):
        started = time.monotonic()
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            FAKE_SLEEP_CLEANUP_LOG='1', FAKE_SLEEP_CLEANUP_RM='1',
            FAKE_SLEEP_SECONDS='30',
            PLAY_LOADER32_16K_ADB_TIMEOUT_SECONDS='1')
        self.assertLess(time.monotonic() - started, 10)
        # The comparison completed, but a timed-out cleanup must not report
        # success. Both bounded calls stay pinned and are visible as warnings.
        self.assertIn('loader comparison passed', result.stdout)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('unable to capture logcat', result.stderr)
        self.assertIn('unable to remove', result.stderr)
        self.assertIn('Cleanup timed out', result.stderr)
        self.assert_pinned(calls)
        self.assertIn(' logcat -d', calls)
        self.assertIn(f' rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_wrong_page_size_abi_or_absent_32_bit_support(self):
        for name, overrides in (
            ('4 KB page', {'page': '4'}),
            ('raw 16384 kB value', {'page': '16384'}),
            ('unknown page', {'page': ''}),
            ('arm64 primary ABI', {'abi': 'arm64-v8a'}),
            ('x86 primary ABI', {'abi': 'x86'}),
            ('arm64 kernel', {'uname_m': 'aarch64'}),
            ('empty abilist32', {'abilist32': ''}),
            ('arm32 abilist32', {'abilist32': 'armeabi-v7a'}),
            ('missing x86_64 in abilist', {'abilist': 'x86'}),
        ):
            with self.subTest(name):
                self.assert_refused_before_install(**overrides)

    def test_rejects_malformed_or_unexpected_kernel_page_size_units(self):
        cases = (
            ('megabytes', {'FAKE_SMAPS_LINE': '16 MB'}),
            ('uppercase unit', {'FAKE_SMAPS_LINE': '16 KB'}),
            ('missing unit', {'FAKE_SMAPS_LINE': '16'}),
            ('non numeric value', {'FAKE_SMAPS_LINE': 'sixteen kB'}),
            ('zero value', {'FAKE_SMAPS_LINE': '0 kB'}),
            ('leading zero value', {'FAKE_SMAPS_LINE': '016 kB'}),
            ('extra token', {'FAKE_SMAPS_LINE': '16 kB extra'}),
            ('empty line', {'FAKE_SMAPS_LINE': ''}),
        )
        for name, overrides in cases:
            with self.subTest(name):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('Unexpected kernel page size', result.stderr)
                self.assertNotIn(' install ', calls)
                self.assertNotIn('--kill-on-exit', calls)
                self.assertNotIn('rm -r', calls)
                self.assertEqual({}, diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_absent_32_bit_support_fails_clearly_before_install(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe(
            abilist32='')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('32-bit x86 (IA32) support is unavailable', result.stderr)
        self.assertNotIn(' install ', calls)
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('rm -r', calls)
        self.assertEqual({}, diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_emulator_disappearing_after_discovery_never_installs_or_falls_back(self):
        result, calls, fallback, wrong_serial, default_mutations, diagnostics = self.run_probe(
            disappeared=True)
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(calls)
        self.assertNotIn(' install ', calls)
        self.assertNotIn('logcat', calls)
        self.assertNotIn('rm -r', calls)
        self.assertNotIn('loader32-16k-research-logcat.txt', diagnostics)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_emulator_disappearing_during_run_keeps_cleanup_pinned(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            disappear_after='mktemp')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(calls)
        self.assertIn(' install ', calls)
        self.assertIn(' logcat -d', calls)
        self.assertIn(f' rm -r {APP_DIR}/{RELATIVE}', calls)
        self.assert_not_loader_attempts(calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_prerequisite_failure_stops_both_loader_runs_but_cleans_up(self):
        for name, overrides in (
            ('execve failed', {'FAKE_PREREQ_RC': '1',
                               'FAKE_PREREQ_OUTPUT': 'not executable: 32-bit ELF file'}),
            ('wrong sentinel', {'FAKE_PREREQ_OUTPUT': 'andcode-loader32-ok-extra'}),
        ):
            with self.subTest(name):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('32-bit x86 execution prerequisite failed', result.stderr)
                self.assert_not_loader_attempts(calls)
                self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
                self.assertIn('logcat -d', calls)
                self.assertIn('loader32-16k-prereq.txt', diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_each_loader_sentinel_failure_is_reported_and_both_are_attempted(self):
        for name, overrides in (
            ('shipped partial sentinel', {'FAKE_ORIGINAL_OUTPUT': 'prefix-' + SENTINEL}),
            ('shipped failure', {'FAKE_ORIGINAL_RC': '1',
                                 'FAKE_ORIGINAL_OUTPUT': 'loader failed'}),
            ('candidate partial sentinel', {'FAKE_CANDIDATE_OUTPUT': SENTINEL + '-extra'}),
            ('candidate failure', {'FAKE_CANDIDATE_RC': '1',
                                   'FAKE_CANDIDATE_OUTPUT': 'guest failed'}),
        ):
            with self.subTest(name):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(**overrides)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('x86_64 16 KB 32-bit PRoot loader comparison failed',
                              result.stderr)
                self.assertEqual(2, calls.count('--kill-on-exit'))
                self.assertIn(f'rm -r {APP_DIR}/{RELATIVE}', calls)
                self.assertIn('loader32-16k-shipped.txt', diagnostics)
                self.assertIn('loader32-16k-candidate.txt', diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_misaligned_or_wrong_architecture_inputs_before_adb(self):
        cases = (
            ('candidate 4 KB', {'candidate': x86_elf(entry=0xa0000000, alignment=4096)}),
            ('candidate ARM32', {'candidate': x86_elf(entry=0xa0000000, machine=40)}),
            ('candidate non-static', {'candidate': x86_elf(entry=0xa0000000, kind=3)}),
            ('guest 4 KB', {'guest': x86_elf(entry=0x10000, alignment=4096,
                                             sentinel=SENTINEL.encode() + b'\n')}),
            ('guest ARM32', {'guest': x86_elf(entry=0x10000, machine=40,
                                              sentinel=SENTINEL.encode() + b'\n')}),
            ('guest without sentinel', {'guest': x86_elf(entry=0x10000)}),
        )
        for name, inputs in cases:
            with self.subTest(name):
                result, calls, fallback, wrong_serial, default_mutations, diagnostics = \
                    self.run_probe(**inputs)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual('', calls)
                self.assertEqual({}, diagnostics)
                self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_unexpected_temporary_directory_without_cleanup_mutation(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            relative='cache/unexpected')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unexpected temporary directory', result.stderr)
        self.assert_not_loader_attempts(calls)
        self.assertNotIn('rm -r', calls)
        self.assert_no_fallback(fallback, wrong_serial, default_mutations)

    def test_refuses_unexpected_app_directory_without_cleanup_mutation(self):
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            appdir='/data/local/tmp/com.yugahashimoto.andcode.play')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unexpected app directory', result.stderr)
        self.assert_not_loader_attempts(calls)
        self.assertNotIn('rm -r', calls)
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

    def assert_untrusted_apk_path_rejected(self, apk_path):
        pm_output = f'package:{apk_path}'
        native_dir = derived_native_dir(pm_output)
        result, calls, fallback, wrong_serial, default_mutations, _ = self.run_probe(
            apk_path=pm_output, native_dir=native_dir)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unexpected installed APK path', result.stderr)
        invocations = calls.splitlines()
        pm_invocations = [(index, line) for index, line in enumerate(invocations)
                          if ' shell pm list packages ' in line or ' shell pm path ' in line]
        # One pre-install existence probe and one post-install APK path query.
        self.assertEqual(2, len(pm_invocations), calls)
        later = invocations[pm_invocations[1][0] + 1:]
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
        self.assert_not_loader_attempts(calls)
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

    def assert_not_loader_attempts(self, calls):
        self.assertNotIn('--kill-on-exit', calls)
        self.assertNotIn('PROOT_LOADER_32=', calls)


class RunWithTimeoutTest(unittest.TestCase):
    def test_preserves_child_status_and_kills_the_process_group_on_timeout(self):
        result = subprocess.run(
            ['python3', str(TIMEOUT_HELPER), '2', 'sh', '-c', 'exit 7'],
            cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(7, result.returncode, result.stderr)

        started = time.monotonic()
        result = subprocess.run(
            ['python3', str(TIMEOUT_HELPER), '1', 'sh', '-c', 'sleep 30'],
            cwd=ROOT, capture_output=True, text=True)
        self.assertLess(time.monotonic() - started, 8)
        self.assertEqual(124, result.returncode, result.stderr)
        self.assertIn('timed out after 1 second(s)', result.stderr)


class Loader32X86CheckerTest(unittest.TestCase):
    def run_checker(self, *args):
        return subprocess.run(['python3', str(CHECKER), *map(str, args)],
                              cwd=ROOT, capture_output=True, text=True)

    def test_accepts_valid_candidate_guest_and_4k_shipped_loader(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            candidate = temporary / 'candidate'
            guest = temporary / 'guest'
            shipped = temporary / 'shipped'
            candidate.write_bytes(x86_elf(entry=0xa0000000, alignment=16384))
            guest.write_bytes(x86_elf(entry=0x10000, alignment=16384,
                                      sentinel=SENTINEL.encode() + b'\n'))
            shipped.write_bytes(x86_elf(entry=0xa0000000, alignment=4096))
            result = self.run_checker('--candidate', candidate, '--guest', guest,
                                      '--shipped', shipped)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn('PASS shipped loader', result.stdout)
            self.assertIn('PASS candidate loader', result.stdout)
            self.assertIn('PASS guest fixture', result.stdout)

    def test_rejects_misaligned_candidate_and_missing_guest_sentinel(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            candidate = temporary / 'candidate'
            guest = temporary / 'guest'
            candidate.write_bytes(x86_elf(entry=0xa0000000, alignment=4096))
            guest.write_bytes(x86_elf(entry=0x10000, alignment=16384))
            result = self.run_checker('--candidate', candidate)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('not 16 KB aligned', result.stderr)
            result = self.run_checker('--guest', guest)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('exactly one sentinel', result.stderr)


if __name__ == '__main__':
    unittest.main()
