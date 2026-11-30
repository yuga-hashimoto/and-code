import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/run_play_proot_loader32_research.sh'


class LoaderResearchSafetyTest(unittest.TestCase):
    def run_probe(self, serial, page, abi):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text('''#!/bin/sh
case "$*" in
  get-serialno) echo "$FAKE_SERIAL" ;;
  *"KernelPageSize"*) echo "$FAKE_PAGE" ;;
  *"getprop ro.product.cpu.abilist32"*) echo "$FAKE_ABI" ;;
  *) echo "$*" >> "$FAKE_MUTATIONS" ;;
esac
''')
            adb.chmod(0o755)
            mutations = temporary / 'mutations'
            env = os.environ.copy()
            env.update(PATH=str(temporary) + os.pathsep + env['PATH'], FAKE_SERIAL=serial,
                       FAKE_PAGE=page, FAKE_ABI=abi, FAKE_MUTATIONS=str(mutations))
            result = subprocess.run(['bash', str(SCRIPT)], cwd=ROOT, env=env, capture_output=True, text=True)
            return result.returncode, mutations.read_text() if mutations.exists() else ''

    def test_compares_both_loaders_and_cleans_only_the_generated_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            temporary = Path(directory)
            adb = temporary / 'adb'
            adb.write_text('''#!/bin/sh
printf '%s\\n' "$*" >> "$FAKE_CALLS"
case "$*" in
  get-serialno) echo emulator-5554 ;;
  *KernelPageSize*) echo 4 ;;
  *ro.product.cpu.abilist32*) echo x86 ;;
  *"run-as com.yugahashimoto.andcode.play pwd"*) echo /data/user/0/com.yugahashimoto.andcode.play ;;
  *"mktemp -d"*) echo cache/loader32-proof.A1b2C3 ;;
  *"pm path"*) echo package:/data/app/test==/base.apk ;;
  *"--kill-on-exit"*)
    case "$*" in *"/system/bin/sh"*) echo andcode-loader32-ok ;; *) exit 127 ;; esac ;;
esac
''')
            adb.chmod(0o755)
            candidate, guest, calls = temporary / 'candidate', temporary / 'guest', temporary / 'calls'
            candidate.write_bytes(b'candidate')
            guest.write_bytes(b'guest')
            env = os.environ.copy()
            env.update(PATH=str(temporary) + os.pathsep + env['PATH'], RUNNER_TEMP=str(temporary),
                       PLAY_LOADER32_CANDIDATE=str(candidate), PLAY_LOADER32_GUEST=str(guest), FAKE_CALLS=str(calls))
            result = subprocess.run(['bash', str(SCRIPT)], cwd=ROOT, env=env, capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            commands = calls.read_text()
            self.assertEqual(2, commands.count('--kill-on-exit'))
            self.assertIn('PROOT_LOADER_32=/data/app/test==/lib/x86_64/libopencode_android_proot_loader32.so', commands)
            self.assertIn('PROOT_LOADER_32=/data/user/0/com.yugahashimoto.andcode.play/cache/loader32-proof.A1b2C3/loader32', commands)
            self.assertIn('rm -r /data/user/0/com.yugahashimoto.andcode.play/cache/loader32-proof.A1b2C3', commands)

    def test_refuses_physical_device_before_install(self):
        code, mutations = self.run_probe('physical-device', '4', 'x86')
        self.assertNotEqual(0, code)
        self.assertEqual('', mutations)

    def test_refuses_wrong_page_size_or_missing_32_bit_abi(self):
        for page, abi in (('16', 'x86'), ('4', '')):
            with self.subTest(page=page, abi=abi):
                code, mutations = self.run_probe('emulator-5554', page, abi)
                self.assertNotEqual(0, code)
                self.assertEqual('', mutations)


if __name__ == '__main__':
    unittest.main()
