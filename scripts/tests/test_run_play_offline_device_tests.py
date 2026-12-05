import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/run_play_offline_device_tests.sh'
APP_PACKAGE = 'com.yugahashimoto.andcode.play'
TEST_PACKAGE = APP_PACKAGE + '.test'

FAKE_ADB = r'''#!/bin/sh
raw_serial="$FAKE_SERIAL"
serial="$(printf '%s' "$raw_serial" | tr -d '\r')"
printf '%s\n' "$*" >> "$FAKE_CALLS"

# Record whether the wrapper handshake already exists at every adb call. This
# lets the test prove preflight commands see no marker and the first mutation
# sees one.
if [ -n "${FAKE_MARKER_LOG:-}" ]; then
  if [ -n "${FAKE_STARTED_FILE:-}" ] && [ -f "$FAKE_STARTED_FILE" ]; then
    marker_state=present
  else
    marker_state=absent
  fi
  printf '%s\t%s\n' "$marker_state" "$*" >> "$FAKE_MARKER_LOG"
fi

if [ "$1" = devices ]; then
  if [ "${FAKE_DISCOVERY_FAILS:-0}" = 1 ]; then
    printf '%s\n' 'error: adb server did not start' >&2
    exit 1
  fi
  printf 'List of devices attached\n'
  # Model the regression state: the pinned emulator disconnected and another
  # emulator appeared. A runner that rediscovers will see this device.
  if [ -f "$FAKE_DISCONNECTED_FILE" ]; then
    if [ -n "${FAKE_REDISCOVERY_EMULATOR:-}" ]; then
      printf '%s\tdevice\n' "$FAKE_REDISCOVERY_EMULATOR"
    fi
    exit 0
  fi
  printf '%s\tdevice\n' "$raw_serial"
  if [ -n "${FAKE_EXTRA_EMULATOR:-}" ]; then
    printf '%s\tdevice\n' "$FAKE_EXTRA_EMULATOR"
  fi
  if [ -n "${FAKE_OTHER_SERIAL:-}" ]; then
    printf '%s\tdevice\n' "$FAKE_OTHER_SERIAL"
  fi
  exit 0
fi

# Every post-discovery call must be pinned to the validated emulator serial.
# A bare call is modelled as going to the other attached device so the
# regression test can prove that device was never mutated.
if [ "$1" != -s ] || [ -z "${2:-}" ]; then
  printf '%s\n' "$*" >> "$FAKE_FALLBACK"
  case "$*" in
    install\ *)
      printf 'replaced\n' >> "$FAKE_OTHER_APP_STATE" ;;
    *"logcat -c"*)
      printf 'cleared\n' >> "$FAKE_OTHER_LOGCAT_STATE" ;;
    *"svc wifi"*|*"svc data"*|*"airplane-mode"*)
      printf 'changed\n' >> "$FAKE_OTHER_NETWORK_STATE" ;;
  esac
  case "$*" in
    install\ *|*"uninstall"*|*"pm clear"*|*"logcat -c"*|*"svc wifi"*|*"svc data"*|*"airplane-mode"*)
      printf '%s %s\n' "$FAKE_OTHER_SERIAL" "$*" >> "$FAKE_OTHER_MUTATIONS" ;;
  esac
  exit 64
fi
if [ "$2" != "$serial" ]; then
  printf '%s\n' "$*" >> "$FAKE_WRONG_SERIAL"
  exit 65
fi
shift 2

if [ -f "$FAKE_DISCONNECTED_FILE" ]; then
  printf 'error: device %s not found\n' "$serial" >&2
  exit 1
fi

case "$*" in
  "shell getprop ro.kernel.qemu")
    printf '%s\n' "$FAKE_QEMU" ;;
  "shell pm list packages "*)
    package="${5:-}"
    if [ "$package" = "$FAKE_PREINSTALLED_PACKAGE" ]; then
      printf 'package:%s\n' "$package"
    else
      printf 'package:%s.unrelated\n' "$package"
    fi ;;
  "shell pm path "*) exit 1 ;;
  "shell getconf PAGE_SIZE")
    printf '%s\n' "$FAKE_PAGE_SIZE" ;;
  *"getprop ro.product.cpu.abilist32"*)
    printf '32-bit ABI list: %s\n' "$FAKE_ABILIST32" ;;
  "install "*)
    case "$*" in
      *androidTest*) package="$FAKE_TEST_PACKAGE" ;;
      *) package="$FAKE_APP_PACKAGE" ;;
    esac
    printf 'Success\n'
    printf '%s\n' "$package" >> "$FAKE_INSTALLED_PACKAGES" ;;
  "logcat -c")
    printf 'cleared\n' >> "$FAKE_EMULATOR_LOGCAT" ;;
  "shell cmd -l")
    if [ "$FAKE_SERVICE_LIST_FAIL" -eq 1 ]; then
      echo 'error: device offline' >&2
      exit 1
    fi
    printf 'Currently running services:\r\n  connectivity\r\n'
    if [ "$FAKE_HAS_PHONE" -eq 1 ]; then printf '  phone\r\n'; fi ;;
  "shell dumpsys connectivity")
    printf 'Active default network: %s\n' "$FAKE_NETWORK" ;;
  "shell am instrument "*)
    printf '%s\n' "$FAKE_REPORT" ;;
  "logcat -d")
    printf 'synthetic logcat\n' ;;
  "shell cmd connectivity airplane-mode enable"|"shell svc wifi disable"|"shell svc data disable")
    printf '%s\n' "$*" >> "$FAKE_EMULATOR_NETWORK" ;;
  "exec-out run-as "*)
    : ;;
  *) : ;;
esac

if [ -n "${FAKE_DISCONNECT_AFTER:-}" ]; then
  case "$*" in
    *"$FAKE_DISCONNECT_AFTER"*) : > "$FAKE_DISCONNECTED_FILE" ;;
  esac
fi
exit 0
'''


def read(path):
    return path.read_text(errors='replace') if path.is_file() else ''


class RunResult:
    def __init__(self, completed, files, marker_exists):
        self.returncode = completed.returncode
        self.stdout = completed.stdout
        self.stderr = completed.stderr
        self.calls = files['calls']
        self.fallback = files['fallback']
        self.wrong_serial = files['wrong_serial']
        self.other_mutations = files['other_mutations']
        self.other_app_state = files['other_app_state']
        self.other_logcat_state = files['other_logcat_state']
        self.other_network_state = files['other_network_state']
        self.installed_packages = files['installed_packages']
        self.emulator_logcat = files['emulator_logcat']
        self.emulator_network = files['emulator_network']
        self.disconnected = files['disconnected']
        self.marker = files['marker']
        self.marker_exists = marker_exists
        self.marker_log = files['marker_log']


class OfflineDeviceRunnerTest(unittest.TestCase):
    def run_script(self, report='OK (13 tests)', serial='emulator-5554',
                   network='none', qemu='1', page_size='16384',
                   preinstalled=None, disconnect_after=None,
                   discovery_fails=False, extra_emulator=None,
                   other_serial='physical-device', android_serial=None,
                   started_file=False, rediscovery_emulator=None,
                   disconnected_before_start=False,
                   marker_is_directory=False, has_phone=True, service_list_fail=False):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text(FAKE_ADB)
            adb.chmod(0o755)
            sleep = temporary / 'sleep'
            sleep.write_text('#!/bin/sh\nexit 0\n')
            sleep.chmod(0o755)

            paths = {
                'calls': temporary / 'calls',
                'fallback': temporary / 'fallback',
                'wrong_serial': temporary / 'wrong-serial',
                'other_mutations': temporary / 'other-mutations',
                'other_app_state': temporary / 'other-app-state',
                'other_logcat_state': temporary / 'other-logcat-state',
                'other_network_state': temporary / 'other-network-state',
                'installed_packages': temporary / 'installed-packages',
                'emulator_logcat': temporary / 'emulator-logcat',
                'emulator_network': temporary / 'emulator-network',
                'disconnected': temporary / 'disconnected',
                'marker': temporary / 'offline-started',
                'marker_log': temporary / 'marker-log',
            }
            # The other device already has the app under test installed. A bare
            # install must never replace it.
            paths['other_app_state'].write_text(APP_PACKAGE + '\n')

            env = os.environ.copy()
            # The host must not leak a selected serial or handshake into either
            # the discovery tests or the explicit-serial tests.
            for name in ('ANDROID_SERIAL', 'ADB_SERIAL',
                         'PLAY_OFFLINE_STARTED_FILE', 'FAKE_STARTED_FILE'):
                env.pop(name, None)
            env.update({
                'PATH': str(temporary) + os.pathsep + env['PATH'],
                'RUNNER_TEMP': str(temporary),
                'FAKE_SERIAL': serial,
                'FAKE_EXTRA_EMULATOR': extra_emulator or '',
                'FAKE_OTHER_SERIAL': other_serial,
                'FAKE_REPORT': report,
                'FAKE_NETWORK': network,
                'FAKE_HAS_PHONE': str(int(has_phone)),
                'FAKE_SERVICE_LIST_FAIL': str(int(service_list_fail)),
                'FAKE_QEMU': qemu,
                'FAKE_PAGE_SIZE': page_size,
                'FAKE_ABILIST32': 'x86',
                'FAKE_APP_PACKAGE': APP_PACKAGE,
                'FAKE_TEST_PACKAGE': TEST_PACKAGE,
                'FAKE_PREINSTALLED_PACKAGE': preinstalled or '',
                'FAKE_DISCOVERY_FAILS': '1' if discovery_fails else '0',
                'FAKE_REDISCOVERY_EMULATOR': rediscovery_emulator or '',
                'FAKE_CALLS': str(paths['calls']),
                'FAKE_FALLBACK': str(paths['fallback']),
                'FAKE_WRONG_SERIAL': str(paths['wrong_serial']),
                'FAKE_OTHER_MUTATIONS': str(paths['other_mutations']),
                'FAKE_OTHER_APP_STATE': str(paths['other_app_state']),
                'FAKE_OTHER_LOGCAT_STATE': str(paths['other_logcat_state']),
                'FAKE_OTHER_NETWORK_STATE': str(paths['other_network_state']),
                'FAKE_INSTALLED_PACKAGES': str(paths['installed_packages']),
                'FAKE_EMULATOR_LOGCAT': str(paths['emulator_logcat']),
                'FAKE_EMULATOR_NETWORK': str(paths['emulator_network']),
                'FAKE_DISCONNECTED_FILE': str(paths['disconnected']),
                'FAKE_MARKER_LOG': str(paths['marker_log']),
            })
            if android_serial is not None:
                env['ANDROID_SERIAL'] = android_serial
            if started_file:
                if marker_is_directory:
                    paths['marker'].mkdir()
                env['PLAY_OFFLINE_STARTED_FILE'] = str(paths['marker'])
                env['FAKE_STARTED_FILE'] = str(paths['marker'])
            if disconnect_after is not None:
                env['FAKE_DISCONNECT_AFTER'] = disconnect_after
            if disconnected_before_start:
                paths['disconnected'].write_text('')

            completed = subprocess.run(['bash', str(SCRIPT)], cwd=ROOT,
                                       env=env, text=True, capture_output=True)
            marker_exists = started_file and paths['marker'].is_file()
            return RunResult(completed,
                             {name: read(path) for name, path in paths.items()},
                             marker_exists)

    def assert_pinned(self, result, serial='emulator-5554', discovery=True):
        invocations = result.calls.splitlines()
        self.assertTrue(invocations, 'adb was never called')
        if discovery:
            self.assertEqual('devices', invocations[0], result.calls)
            self.assertEqual(1, invocations.count('devices'), result.calls)
            invocations = invocations[1:]
        else:
            self.assertNotIn('devices', invocations, result.calls)
        for invocation in invocations:
            self.assertTrue(invocation.startswith(f'-s {serial} '), invocation)

    def assert_no_other_device_mutation(self, result):
        self.assertEqual('', result.fallback, result.calls)
        self.assertEqual('', result.wrong_serial, result.calls)
        self.assertEqual('', result.other_mutations, result.calls)
        self.assertEqual(APP_PACKAGE + '\n', result.other_app_state)
        self.assertEqual('', result.other_logcat_state)
        self.assertEqual('', result.other_network_state)

    def test_succeeds_only_when_all_thirteen_instrumented_tests_pass(self):
        for report in ('OK (13 tests)', 'OK (13 tests)\r', 'OK (11 tests)', 'OK (12 tests)', 'OK (14 tests)', 'FAILURES!!!', 'OK (1 test)'):
            with self.subTest(report=report):
                result = self.run_script(report=report)
                if report.rstrip('\r') == 'OK (13 tests)':
                    self.assertEqual(0, result.returncode, result.stderr)
                else:
                    self.assertNotEqual(0, result.returncode)

    def test_multi_device_run_pins_every_mutation_to_the_emulator(self):
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)
        self.assertEqual([APP_PACKAGE, TEST_PACKAGE],
                         result.installed_packages.splitlines())
        self.assertEqual('cleared\n', result.emulator_logcat)
        for command in ('shell cmd connectivity airplane-mode enable',
                        'shell svc wifi disable',
                        'shell svc data disable'):
            self.assertIn(command, result.emulator_network)
        self.assertIn('shell am instrument', result.calls)
        self.assertNotIn('uninstall', result.calls)
        self.assertNotIn('pm clear', result.calls)

    def test_explicit_serial_is_authoritative_and_never_rediscovers(self):
        result = self.run_script(android_serial='emulator-5554',
                                 started_file=True)
        self.assertEqual(0, result.returncode, result.stderr)
        # The parent wrapper's ANDROID_SERIAL is used directly. There is no
        # second discovery step that could select a different emulator.
        self.assert_pinned(result, discovery=False)
        self.assert_no_other_device_mutation(result)
        self.assertIn('-s emulator-5554 shell getprop ro.kernel.qemu',
                      result.calls)
        self.assertIn('-s emulator-5554 install ', result.calls)
        self.assertTrue(result.marker_exists)

    def test_explicit_disconnected_serial_fails_closed_without_rediscovery(self):
        result = self.run_script(
            android_serial='emulator-5554',
            other_serial='emulator-5556',
            rediscovery_emulator='emulator-5556',
            disconnected_before_start=True,
            started_file=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to read ro.kernel.qemu from emulator-5554',
                      result.stderr)
        self.assert_pinned(result, discovery=False)
        self.assert_no_other_device_mutation(result)
        self.assertFalse(result.marker_exists)
        self.assertNotIn(' install ', result.calls)
        self.assertNotIn('logcat -c', result.calls)
        self.assertNotIn('airplane-mode', result.calls)

    def test_disconnect_then_other_emulator_appears_never_drifts(self):
        # The wrapper-selected emulator disconnects during preflight and 5556
        # appears. The runner must not consult adb devices again, select 5556,
        # or mutate it; the stale 5554 serial must fail closed.
        result = self.run_script(
            android_serial='emulator-5554',
            other_serial='emulator-5556',
            rediscovery_emulator='emulator-5556',
            disconnect_after='qemu',
            started_file=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to query whether', result.stderr)
        self.assert_pinned(result, discovery=False)
        self.assert_no_other_device_mutation(result)
        self.assertFalse(result.marker_exists)
        self.assertNotIn(' install ', result.calls)
        self.assertNotIn('logcat -c', result.calls)
        self.assertNotIn('airplane-mode', result.calls)

    def test_started_marker_is_created_after_preflight_before_first_mutation(self):
        result = self.run_script(started_file=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(result.marker_exists)

        entries = [line.split('\t', 1)
                   for line in result.marker_log.splitlines() if line]
        self.assertTrue(entries)
        preflight = [
            state for state, invocation in entries
            if ('shell getprop ro.kernel.qemu' in invocation
                or ' shell pm list packages ' in invocation
                or invocation.endswith(' shell getconf PAGE_SIZE')
                or 'getprop ro.product.cpu.abilist32' in invocation)
        ]
        self.assertTrue(preflight)
        self.assertEqual({'absent'}, set(preflight))

        first_present = next(
            (index for index, (state, _) in enumerate(entries)
             if state == 'present'), None)
        self.assertIsNotNone(first_present, result.marker_log)
        # The handshake appears immediately before the first fresh install,
        # never during the read-only preflight.
        self.assertIn(' install --no-streaming app/build/outputs/apk/play/debug/'
                      'app-play-debug.apk', entries[first_present][1])
        self.assertNotIn('shell getprop', entries[first_present][1])
        mutations = [
            state for state, invocation in entries[first_present:]
            if (' install ' in invocation or 'logcat -c' in invocation
                or 'airplane-mode' in invocation or 'svc wifi' in invocation
                or 'svc data' in invocation)
        ]
        self.assertTrue(mutations)
        self.assertEqual({'present'}, set(mutations))

    def test_started_marker_is_absent_when_preflight_rejects(self):
        cases = {
            'invalid discovery serial': dict(serial='emulator-555'),
            'no emulator': dict(serial='physical-device'),
            'multiple emulators': dict(extra_emulator='emulator-5556'),
            'discovery failure': dict(discovery_fails=True),
            'non-emulator identity': dict(qemu='0'),
            'preexisting app': dict(preinstalled=APP_PACKAGE),
            'invalid explicit serial': dict(android_serial='physical-device'),
            'explicit serial disconnected': dict(
                android_serial='emulator-5554',
                other_serial='emulator-5556',
                rediscovery_emulator='emulator-5556',
                disconnected_before_start=True),
        }
        for name, arguments in cases.items():
            with self.subTest(case=name):
                result = self.run_script(started_file=True, **arguments)
                self.assertNotEqual(0, result.returncode)
                self.assertFalse(result.marker_exists, name)
                self.assertNotIn(' install ', result.calls)
                self.assertNotIn('logcat -c', result.calls)
                self.assertNotIn('airplane-mode', result.calls)
                for line in result.marker_log.splitlines():
                    self.assertTrue(line.startswith('absent\t'), line)
                self.assert_no_other_device_mutation(result)

    def test_unwritable_started_marker_aborts_before_first_mutation(self):
        result = self.run_script(started_file=True, marker_is_directory=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to create the offline-start marker', result.stderr)
        self.assertFalse(result.marker_exists)
        self.assertNotIn(' install ', result.calls)
        self.assertNotIn('logcat -c', result.calls)
        self.assertNotIn('airplane-mode', result.calls)
        self.assert_no_other_device_mutation(result)

    def test_accepts_crlf_in_device_list(self):
        result = self.run_script(serial='emulator-5554\r')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)

    def test_refuses_when_no_emulator_is_attached(self):
        result = self.run_script(serial='physical-device')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('A disposable Android emulator is required', result.stderr)
        self.assertEqual('devices', result.calls.strip())
        self.assert_no_other_device_mutation(result)

    def test_requires_strict_emulator_nnnn_serial(self):
        for serial in ('emulator-', 'emulator-555', 'emulator-55555',
                       'emulator-5554x'):
            with self.subTest(serial=serial):
                result = self.run_script(serial=serial)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('serial must match emulator-NNNN', result.stderr)
                self.assertEqual('devices', result.calls.strip())
                self.assert_no_other_device_mutation(result)

    def test_refuses_multiple_emulators(self):
        result = self.run_script(extra_emulator='emulator-5556')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Exactly one disposable Android emulator is required', result.stderr)
        self.assertEqual('devices', result.calls.strip())
        self.assert_no_other_device_mutation(result)

    def test_refuses_non_emulator_identity_before_install(self):
        for qemu in ('0', ''):
            with self.subTest(qemu=qemu):
                result = self.run_script(qemu=qemu)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('is not an Android emulator', result.stderr)
                self.assertIn('ro.kernel.qemu=', result.stderr)
                self.assert_pinned(result)
                self.assertIn('-s emulator-5554 shell getprop ro.kernel.qemu',
                              result.calls)
                self.assertNotIn(' install ', result.calls)
                self.assertNotIn('uninstall', result.calls)
                self.assertNotIn('logcat', result.calls)
                self.assertNotIn('airplane-mode', result.calls)
                self.assert_no_other_device_mutation(result)

    def test_refuses_preexisting_packages_without_replacing_or_uninstalling(self):
        for package in (APP_PACKAGE, TEST_PACKAGE):
            with self.subTest(package=package):
                result = self.run_script(preinstalled=package)
                self.assertNotEqual(0, result.returncode)
                self.assertIn('already installed', result.stderr)
                self.assertIn('existing app data is preserved', result.stderr)
                self.assert_pinned(result)
                self.assertIn(f'shell pm list packages {package}', result.calls)
                self.assertNotIn(' install ', result.calls)
                self.assertNotIn('uninstall', result.calls)
                self.assertNotIn('pm clear', result.calls)
                self.assertNotIn('logcat', result.calls)
                self.assertNotIn('airplane-mode', result.calls)
                self.assert_no_other_device_mutation(result)

    def test_discovery_failure_fails_without_contacting_any_device(self):
        result = self.run_script(discovery_fails=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to list Android devices', result.stderr)
        self.assertEqual('devices', result.calls.strip())
        self.assert_no_other_device_mutation(result)

    def test_disconnect_before_install_fails_and_never_touches_other_device(self):
        result = self.run_script(disconnect_after='abilist32')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)
        self.assertIn(' install --no-streaming app/build/outputs/apk/play/debug/app-play-debug.apk',
                      result.calls)
        self.assertNotIn('app-play-debug-androidTest.apk', result.calls)
        self.assertNotIn(' logcat -c', result.calls)
        self.assertNotIn('airplane-mode', result.calls)
        self.assertNotIn(' svc wifi', result.calls)
        self.assertNotIn(' svc data', result.calls)
        self.assertNotIn('am instrument', result.calls)
        self.assertEqual('', result.emulator_logcat)
        self.assertEqual('', result.emulator_network)

    def test_disconnect_before_logcat_clear_fails_and_never_touches_other_device(self):
        result = self.run_script(disconnect_after='androidTest')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)
        self.assertIn(' install --no-streaming app/build/outputs/apk/play/debug/app-play-debug.apk',
                      result.calls)
        self.assertIn('app-play-debug-androidTest.apk', result.calls)
        self.assertIn(' logcat -c', result.calls)
        self.assertNotIn('airplane-mode', result.calls)
        self.assertNotIn(' svc wifi', result.calls)
        self.assertNotIn(' svc data', result.calls)
        self.assertNotIn('am instrument', result.calls)
        self.assertEqual('', result.emulator_logcat)
        self.assertEqual('', result.emulator_network)

    def test_disconnect_before_network_changes_fails_and_never_touches_other_device(self):
        result = self.run_script(disconnect_after='logcat -c')
        self.assertNotEqual(0, result.returncode)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)
        self.assertEqual('cleared\n', result.emulator_logcat)
        self.assertIn('airplane-mode enable', result.calls)
        self.assertNotIn(' svc wifi', result.calls)
        self.assertNotIn(' svc data', result.calls)
        self.assertNotIn('am instrument', result.calls)
        self.assertEqual('', result.emulator_network)

    def test_no_phone_service_still_requires_stable_offline_state(self):
        offline = self.run_script(has_phone=False)
        self.assertEqual(0, offline.returncode, offline.stderr)
        self.assertNotIn('svc data', offline.calls)
        self.assertEqual(10, offline.calls.count('shell dumpsys connectivity'))
        online = self.run_script(has_phone=False, network='123')
        self.assertNotEqual(0, online.returncode)
        self.assertIn('No stable offline state', online.stderr)
        self.assertNotIn('am instrument', online.calls)
        self.assertNotIn('svc data', online.calls)

    def test_error_listing_services_is_not_treated_as_missing_phone(self):
        result = self.run_script(service_list_fail=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Unable to enumerate Android connectivity services', result.stderr)
        self.assertNotIn('am instrument', result.calls)

    def test_fails_when_network_never_disconnects(self):
        result = self.run_script(network='100')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('No stable offline state', result.stderr)
        self.assert_pinned(result)
        self.assert_no_other_device_mutation(result)
        self.assertNotIn('am instrument', result.calls)


if __name__ == '__main__':
    unittest.main()
